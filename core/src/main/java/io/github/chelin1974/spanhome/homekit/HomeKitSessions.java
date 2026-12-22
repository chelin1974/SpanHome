package io.github.chelin1974.spanhome.homekit;

import java.time.Duration;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.concurrent.atomic.DoubleAdder;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.LongSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * What the bridge's HomeKit connections are doing: who is connected, whether they finished
 * pair-verify, what they asked for and how it went.
 *
 * <p>This exists because of an observed failure the mDNS watchdog cannot see. The bridge was
 * discoverable, its port accepted connections and two home hubs held sockets open, yet every
 * accessory in the Home app read "not responding" until the bridge restarted. HAP-Java logs
 * nothing useful about its sessions below TRACE (and every frame at INFO from Netty), so there
 * was no way to tell afterwards whether hubs were failing pair-verify, never asking, or asking
 * and getting errors. Every connection now leaves a record:
 *
 * <ul>
 *   <li>a log line when a hub connects, when it completes pair-verify, and when it leaves, with
 *       how long it stayed and how many requests it made. A connection that closes without
 *       verifying is logged at WARN: that is a controller this bridge did not recognise, or a
 *       handshake that broke;
 *   <li>counters and a latency histogram per kind of request, and the number of connections
 *       open right now, for {@link io.github.chelin1974.spanhome.metrics.OtlpMetrics} to export.
 * </ul>
 *
 * <p>Requests themselves are not logged: hubs poll and subscribe constantly, and the counters
 * carry that. Request failures are logged, by the request handler that sees the exception.
 *
 * <p>Thread-safe. Netty calls in from several threads; the exporter reads from its own.
 */
public final class HomeKitSessions {

  private static final Logger log = LoggerFactory.getLogger(HomeKitSessions.class);

  /**
   * Upper bounds, in seconds, of the request latency buckets. A local HomeKit request should
   * take milliseconds; seconds means something is blocking.
   */
  public static final List<Double> DURATION_BOUNDS =
      List.of(0.005, 0.01, 0.025, 0.05, 0.1, 0.25, 0.5, 1.0, 2.5, 5.0, 10.0);

  /** The kinds of request HAP defines, so metrics stay low-cardinality whatever the URI. */
  public enum Route {
    PAIR_SETUP("pair-setup"),
    PAIR_VERIFY("pair-verify"),
    ACCESSORIES("accessories"),
    CHARACTERISTICS_READ("characteristics.read"),
    CHARACTERISTICS_WRITE("characteristics.write"),
    PAIRINGS("pairings"),
    IDENTIFY("identify"),
    OTHER("other");

    private final String label;

    Route(final String label) {
      this.label = label;
    }

    public String label() {
      return label;
    }

    /** The route of a request, from its method and URI (query string ignored). */
    public static Route of(final String method, final String uri) {
      final var query = uri.indexOf('?');
      final var path = query < 0 ? uri : uri.substring(0, query);
      return switch (path) {
        case "/pair-setup" -> PAIR_SETUP;
        case "/pair-verify" -> PAIR_VERIFY;
        case "/accessories" -> ACCESSORIES;
        case "/characteristics" -> "PUT".equals(method) ? CHARACTERISTICS_WRITE : CHARACTERISTICS_READ;
        case "/pairings" -> PAIRINGS;
        case "/identify" -> IDENTIFY;
        default -> OTHER;
      };
    }
  }

  /** How a request ended. {@code FAILED} means the handler threw rather than answering. */
  public enum Outcome {
    OK("ok"),
    CLIENT_ERROR("client_error"),
    SERVER_ERROR("server_error"),
    FAILED("failed");

    private final String label;

    Outcome(final String label) {
      this.label = label;
    }

    public String label() {
      return label;
    }

    public static Outcome ofStatus(final int status) {
      return status >= 500 ? SERVER_ERROR : status >= 400 ? CLIENT_ERROR : OK;
    }
  }

  /** A request counter's key. */
  public record RequestKey(Route route, Outcome outcome) {}

  /** A cumulative latency histogram: {@code bucketCounts} has one more entry than {@code bounds}. */
  public record Histogram(List<Double> bounds, List<Long> bucketCounts, long count, double sum) {}

  /** Everything the exporter needs, read at one moment. */
  public record Snapshot(
      int verifiedConnections,
      int unverifiedConnections,
      long closedVerified,
      long closedUnverified,
      Map<RequestKey, Long> requests,
      Map<Route, Histogram> durations,
      long eventsSent,
      long eventsDropped) {}

  private final LongSupplier nanoClock;
  private final AtomicInteger verified = new AtomicInteger();
  private final AtomicInteger unverified = new AtomicInteger();
  private final LongAdder closedVerified = new LongAdder();
  private final LongAdder closedUnverified = new LongAdder();
  private final Map<RequestKey, LongAdder> requests = new ConcurrentHashMap<>();
  private final Map<Route, DurationHistogram> durations = new EnumMap<>(Route.class);
  private final LongAdder eventsSent = new LongAdder();
  private final LongAdder eventsDropped = new LongAdder();

  public HomeKitSessions() {
    this(System::nanoTime);
  }

  HomeKitSessions(final LongSupplier nanoClock) {
    this.nanoClock = nanoClock;
    // Filled up front so reads need no lock: EnumMap is not thread-safe to grow.
    for (final var route : Route.values()) {
      durations.put(route, new DurationHistogram());
    }
  }

  /** A hub has connected. Call {@link Session#closed()} when it goes. */
  public Session opened(final String remote) {
    unverified.incrementAndGet();
    log.atInfo()
        .addKeyValue("client.address", remote)
        .log("HomeKit connection opened from {}", remote);
    return new Session(remote, nanoClock.getAsLong());
  }

  /** An event notification was handed to a hub, or dropped because its connection had gone. */
  public void event(final boolean delivered) {
    (delivered ? eventsSent : eventsDropped).increment();
  }

  public Snapshot snapshot() {
    final var requestCounts = new java.util.LinkedHashMap<RequestKey, Long>();
    requests.forEach((key, count) -> requestCounts.put(key, count.sum()));
    final var histograms = new EnumMap<Route, Histogram>(Route.class);
    durations.forEach((route, histogram) -> {
      final var snapshot = histogram.snapshot();
      if (snapshot.count() > 0) {
        histograms.put(route, snapshot);
      }
    });
    return new Snapshot(
        verified.get(),
        unverified.get(),
        closedVerified.sum(),
        closedUnverified.sum(),
        Map.copyOf(requestCounts),
        Map.copyOf(histograms),
        eventsSent.sum(),
        eventsDropped.sum());
  }

  /** One hub's connection. Not thread-safe on its own: Netty calls each from one thread. */
  public final class Session {

    private final String remote;
    private final long openedNanos;
    private boolean isVerified;
    private boolean isClosed;
    private long requestCount;

    private Session(final String remote, final long openedNanos) {
      this.remote = remote;
      this.openedNanos = openedNanos;
    }

    public boolean verified() {
      return isVerified;
    }

    /** Pair-verify finished: from here on the connection is encrypted and trusted. */
    public void verify() {
      if (isVerified || isClosed) {
        return;
      }
      isVerified = true;
      unverified.decrementAndGet();
      verified.incrementAndGet();
      log.atInfo()
          .addKeyValue("client.address", remote)
          .log("HomeKit controller at {} completed pair-verify", remote);
    }

    /** One request answered, or failed, after {@code nanos}. */
    public void request(final Route route, final Outcome outcome, final long nanos) {
      requestCount++;
      requests.computeIfAbsent(new RequestKey(route, outcome), _ -> new LongAdder()).increment();
      durations.get(route).record(nanos / 1e9);
    }

    /** The connection has closed. Safe to call twice. */
    public void closed() {
      if (isClosed) {
        return;
      }
      isClosed = true;
      final var lasted = Duration.ofNanos(nanoClock.getAsLong() - openedNanos);
      if (isVerified) {
        verified.decrementAndGet();
        closedVerified.increment();
        log.atInfo()
            .addKeyValue("client.address", remote)
            .addKeyValue("homekit.session.duration_s", lasted.toSeconds())
            .addKeyValue("homekit.session.requests", requestCount)
            .log("HomeKit connection from {} closed after {} with {} requests",
                remote, readable(lasted), requestCount);
      } else {
        unverified.decrementAndGet();
        closedUnverified.increment();
        log.atWarn()
            .addKeyValue("client.address", remote)
            .addKeyValue("homekit.session.duration_s", lasted.toSeconds())
            .addKeyValue("homekit.session.requests", requestCount)
            .log("HomeKit connection from {} closed after {} without completing pair-verify"
                    + " ({} requests). An unpaired controller, or a handshake that failed.",
                remote, readable(lasted), requestCount);
      }
    }
  }

  private static String readable(final Duration duration) {
    if (duration.toHours() > 0) {
      return duration.toHours() + "h" + duration.toMinutesPart() + "m";
    }
    if (duration.toMinutes() > 0) {
      return duration.toMinutes() + "m" + duration.toSecondsPart() + "s";
    }
    return duration.toMillis() + "ms";
  }

  /** Fixed buckets, lock-free. Counts are kept per bucket, which is how OTLP wants them. */
  private static final class DurationHistogram {

    private final double[] bounds = DURATION_BOUNDS.stream().mapToDouble(Double::doubleValue).toArray();
    private final AtomicLongArray buckets = new AtomicLongArray(bounds.length + 1);
    private final DoubleAdder sum = new DoubleAdder();

    void record(final double seconds) {
      var index = Arrays.binarySearch(bounds, seconds);
      // An exact hit belongs to that bucket (bounds are inclusive upper limits); a miss
      // returns -(insertion point) - 1, and the insertion point is the right bucket.
      if (index < 0) {
        index = -index - 1;
      }
      buckets.incrementAndGet(index);
      sum.add(seconds);
    }

    Histogram snapshot() {
      final var counts = new Long[buckets.length()];
      var count = 0L;
      for (var i = 0; i < counts.length; i++) {
        counts[i] = buckets.get(i);
        count += counts[i];
      }
      return new Histogram(DURATION_BOUNDS, List.of(counts), count, sum.sum());
    }
  }
}
