package io.github.chelin1974.spanhome.homekit;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.MulticastSocket;
import java.net.NetworkInterface;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Supplier;
import javax.jmdns.JmDNS;
import javax.jmdns.ServiceInfo;
import javax.jmdns.impl.JmDNSImpl;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Notices when the bridge has stopped being discoverable over mDNS.
 *
 * <p>This exists because of a specific, observed failure. HomeKit discovery and resolution
 * are mDNS multicast to {@code 224.0.0.251:5353}, and when the host loses its route to that
 * group — a network change, an interface going down, a VPN taking the default route, macOS
 * denying local-network access — JmDNS logs a flurry of
 * {@code NoRouteToHostException: No route to host}, tries to recover, and eventually gives
 * up with {@code Could not recover we are Down!}. From that moment the bridge is invisible
 * to HomeKit and every paired accessory reads "No Response", while the process carries on
 * serving HTTP and reporting itself perfectly healthy. JmDNS does not come back on its own.
 *
 * <p>Three independent signals are watched, because none alone is enough:
 *
 * <ol>
 *   <li><b>JmDNS's own verdict.</b> {@link JmDNS#setDelegate} registers for
 *       {@code cannotRecoverFromIOError}, which is exactly the callback behind that
 *       "we are Down!" log line. Definitive, so it is acted on immediately.
 *   <li><b>Whether multicast still works at all.</b> A periodic send of a real mDNS query
 *       to the group. This catches the broken network before JmDNS has finished giving up,
 *       and it catches the case where JmDNS's recovery thread dies without ever reaching
 *       its delegate.
 *   <li><b>Whether the bridge still answers.</b> The same probe then asks, by name, for
 *       the service this bridge advertises, and waits for the reply. Being able to send is
 *       not the same as being discoverable: JmDNS closes itself, without calling its
 *       delegate, if answering a query ever throws (its {@code Responder} catches
 *       {@code Throwable} and calls {@code close()}), and a host whose interface bounced
 *       can lose its membership of the mDNS group, so queries stop arriving while sends
 *       carry on working. Either way Apple Home gets no answer and every accessory reads
 *       "No Response", while a send-only probe passes forever. Only asking catches it.
 * </ol>
 *
 * <p>Transient blips happen (a DHCP renew will do it), so the probe has to fail
 * {@link #PROBE_FAILURES_BEFORE_DEAD} times in a row before it counts.
 *
 * <p>Recovery is deliberately not attempted in process. Rebuilding a JmDNS instance and
 * re-advertising underneath a running HAP server is a great deal of moving machinery for a
 * fault whose honest answer is "restart me": instead this reports the failure, the health
 * endpoint turns DOWN, and whatever supervises the process — a Kubernetes liveness probe,
 * {@code Restart=on-failure} under systemd — restarts it cleanly.
 *
 * <p>The state machine here opens no sockets of its own until asked, and the probe is an
 * interface, which keeps it testable without a network. The only JmDNS reference it holds is
 * the instance {@link #createJmDns} made, to learn the name the bridge advertises under.
 */
public final class MdnsWatchdog {

  private static final Logger log = LoggerFactory.getLogger(MdnsWatchdog.class);

  /** The service type HomeKit bridges advertise; the probes ask for it by name. */
  public static final String HAP_SERVICE_TYPE = "_hap._tcp.local.";

  private static final String MDNS_GROUP = "224.0.0.251";
  private static final int MDNS_PORT = 5353;

  /** How often to send the probe. Cheap, but there is no reason to be busy about it. */
  public static final Duration DEFAULT_PROBE_INTERVAL = Duration.ofSeconds(60);

  /**
   * Consecutive probe failures before the advertisement is declared dead.
   *
   * <p>One failure is not news: an interface renewing a DHCP lease will produce it, and
   * restarting over that would be worse than ignoring it. Three in a row, at the default
   * interval, means multicast has been unusable for a couple of minutes.
   */
  public static final int PROBE_FAILURES_BEFORE_DEAD = 3;

  /**
   * How long to wait for the bridge's own responder to answer.
   *
   * <p>JmDNS replies within about 120 ms: RFC 6762 has a responder wait 20-120 ms before a
   * shared answer. Two seconds is generous enough that a busy JVM never fails it by accident.
   */
  public static final Duration ANSWER_TIMEOUT = Duration.ofSeconds(2);

  private static final int QTYPE_PTR = 12;
  private static final int QTYPE_SRV = 33;

  /** How the watchdog tests that the bridge is still discoverable. Swapped out in tests. */
  public interface Probe {
    void send() throws IOException;
  }

  private final Probe probe;
  private final Consumer<String> onDead;
  private final int failuresBeforeDead;

  private final AtomicReference<String> deadReason = new AtomicReference<>();
  private final AtomicInteger consecutiveProbeFailures = new AtomicInteger();

  /** The responder {@link #createJmDns} made, whose advertised name the probe asks for. */
  private final AtomicReference<JmDNS> responder = new AtomicReference<>();

  /**
   * The name the bridge was last seen advertising, kept after it disappears.
   *
   * <p>When JmDNS closes itself it unregisters every service, so asking it what it advertises
   * would come back empty and the probe would have nothing to ask for. Remembering the name
   * lets the probe go on asking and fail, which is the point.
   */
  private final AtomicReference<String> advertisedName = new AtomicReference<>();

  private volatile ScheduledFuture<?> scheduled;

  /** Watches the interface the bridge advertises on. */
  public MdnsWatchdog(final InetAddress address, final Consumer<String> onDead) {
    final Probe send = multicastProbe(address);
    final Probe answer = answerProbe(address, this::advertisedName, ANSWER_TIMEOUT);
    this.probe =
        () -> {
          send.send();
          answer.send();
        };
    this.onDead = onDead == null ? reason -> {} : onDead;
    this.failuresBeforeDead = PROBE_FAILURES_BEFORE_DEAD;
  }

  MdnsWatchdog(final Probe probe, final Consumer<String> onDead, final int failuresBeforeDead) {
    this.probe = probe;
    this.onDead = onDead == null ? reason -> {} : onDead;
    this.failuresBeforeDead = Math.max(1, failuresBeforeDead);
  }

  /**
   * Creates the JmDNS instance the bridge will advertise through, with this watchdog
   * already listening to it.
   *
   * <p>The bridge has to own this instance rather than let HAP-Java create its own: a
   * delegate can only be installed on an instance you hold. Pass the result to
   * {@code new HomekitServer(jmdns, port)}, which advertises through it.
   */
  public JmDNS createJmDns(final InetAddress address) throws IOException {
    final var hostLabel = shortenedHostLabel(address.getHostName(), address.getHostAddress());
    hostLabel.ifPresent(
        label ->
            log.info(
                "this machine's name \"{}\" is too long for an mDNS host name; advertising as"
                    + " {}.local. instead",
                address.getHostName(),
                label));
    final JmDNS jmdns = JmDNS.create(address, hostLabel.orElse(null));
    attachTo(jmdns);
    responder.set(jmdns);
    return jmdns;
  }

  /**
   * A host label for JmDNS when the one it would make for itself is too long, else empty.
   *
   * <p>JmDNS names the host after the machine: the reverse-DNS name with every dot turned into a
   * dash, plus {@code .local.}. A DNS label holds at most 63 bytes, and JmDNS does not check. A
   * cloud VM's name easily runs past that - a GitHub runner's
   * {@code runnervmee2he.1jbrb3qi2g2ujigidzf4jgcjbf.phxx.internal.cloudapp.net} becomes a
   * 67-byte label - and then JmDNS announces, reports itself healthy, and never answers a
   * single query, because every answer carries the host name. Apple Home cannot find the
   * bridge, and the answer probe would rightly restart it forever. Cut to 63 bytes, the same
   * machine answers normally.
   *
   * <p>Empty whenever JmDNS's own name fits, so an ordinary host is named exactly as before.
   */
  static Optional<String> shortenedHostLabel(final String hostName, final String hostAddress) {
    var name = hostName == null ? "" : hostName;
    if (name.contains("in-addr.arpa") || name.equals(hostAddress)) {
      name = hostAddress == null ? "" : hostAddress;
    }
    final var local = name.indexOf(".local");
    if (local > 0) {
      name = name.substring(0, local);
    }
    final var label = name.replaceAll("[:%.]", "-");
    if (label.getBytes(StandardCharsets.UTF_8).length <= 63) {
      return Optional.empty();
    }

    var cut = label.substring(0, 63);
    while (cut.getBytes(StandardCharsets.UTF_8).length > 63) {
      cut = cut.substring(0, cut.length() - 1);
    }
    return Optional.of(cut.replaceAll("-+$", ""));
  }

  /**
   * The HomeKit service name the bridge advertises, such as {@code "Home Bridge"}, or empty
   * before HAP-Java has registered it.
   *
   * <p>Read from JmDNS rather than the configuration, because JmDNS renames a service whose
   * name is taken on the network ("Home Bridge (2)"), and the probe has to ask for the name
   * actually in use.
   */
  Optional<String> advertisedName() {
    if (responder.get() instanceof final JmDNSImpl impl) {
      for (final ServiceInfo info : impl.getServices().values()) {
        if (HAP_SERVICE_TYPE.equalsIgnoreCase(info.getType())) {
          advertisedName.set(info.getName());
          break;
        }
      }
    }
    return Optional.ofNullable(advertisedName.get());
  }

  /** Registers for JmDNS's "I have given up" callback. */
  public void attachTo(final JmDNS jmdns) {
    jmdns.setDelegate(
        (dns, services) ->
            markDead(
                "JmDNS gave up recovering its mDNS responder on "
                    + safeHostName(dns)
                    + ". HomeKit can no longer discover or resolve this bridge."));
  }

  /** Starts the periodic multicast probe. */
  public void schedule(final ScheduledExecutorService scheduler, final Duration interval) {
    final var millis = Math.max(1_000, interval.toMillis());
    scheduled =
        scheduler.scheduleWithFixedDelay(
            this::runProbe, millis, millis, TimeUnit.MILLISECONDS);
  }

  public void stop() {
    final ScheduledFuture<?> task = scheduled;
    if (task != null) {
      task.cancel(false);
    }
  }

  /** Why the bridge is no longer discoverable, or empty while it still is. */
  public Optional<String> deadReason() {
    return Optional.ofNullable(deadReason.get());
  }

  public boolean isHealthy() {
    return deadReason.get() == null;
  }

  /** Visible for tests; the scheduler calls this. */
  void runProbe() {
    if (!isHealthy()) {
      // Already declared dead. JmDNS does not recover, so there is nothing left to learn
      // and no reason to keep putting packets on the network.
      return;
    }

    try {
      probe.send();
      final var failures = consecutiveProbeFailures.getAndSet(0);
      if (failures > 0) {
        log.info("mDNS multicast is working again after {} failed probe(s)", failures);
      }
    } catch (IOException | RuntimeException e) {
      final var failures = consecutiveProbeFailures.incrementAndGet();
      final String reason = describe(e);

      if (failures >= failuresBeforeDead) {
        markDead(
            "the mDNS probe on "
                + MDNS_GROUP
                + " failed "
                + failures
                + " times in a row ("
                + reason
                + "). HomeKit cannot discover or resolve this bridge.");
      } else {
        log.warn(
            "mDNS multicast probe failed ({} of {} before the advertisement is declared"
                + " dead): {}",
            failures,
            failuresBeforeDead,
            reason);
      }
    }
  }

  /** First caller wins; the reason is logged once and the listener runs once. */
  private void markDead(final String reason) {
    if (!deadReason.compareAndSet(null, reason)) {
      return;
    }

    log.error("HomeKit advertisement is dead: {}", reason);
    log.error(
        "The bridge is still serving, but nothing in Apple Home can reach it. It needs a"
            + " restart; a supervised deployment will do that on its own.");

    try {
      onDead.accept(reason);
    } catch (RuntimeException e) {
      log.warn("the advertisement-failure listener itself failed: {}", describe(e));
    }
  }

  /**
   * Sends a real mDNS PTR query for {@code _hap._tcp.local.} from the bridge's own address.
   *
   * <p>A well-formed query rather than a scratch packet, so this is indistinguishable from
   * any other Bonjour client on the network and cannot confuse another responder. The reply
   * is not read: the only thing being tested is whether the host can still put a packet on
   * the multicast group, which is precisely what fails when JmDNS starts throwing
   * NoRouteToHostException.
   */
  static Probe multicastProbe(final InetAddress address) {
    final byte[] query = ptrQuery(HAP_SERVICE_TYPE);

    return () -> {
      final InetAddress group = InetAddress.getByName(MDNS_GROUP);
      // Bound to the same address JmDNS uses, so the kernel's route lookup for the group
      // is the same one JmDNS gets - otherwise the probe could pass while JmDNS fails.
      try (var socket = new DatagramSocket(new InetSocketAddress(address, 0))) {
        socket.send(new DatagramPacket(query, query.length, group, MDNS_PORT));
      }
    };
  }

  /**
   * Asks the bridge's own responder for its service by name, and fails unless it answers.
   *
   * <p>An SRV query for {@code <name>._hap._tcp.local.}, sent to the group like any other
   * Bonjour query, so it reaches JmDNS by the same path an iPhone's or a Home hub's does. It
   * goes out from an ephemeral port: RFC 6762 section 6.7 has a responder answer a query from
   * a port other than 5353 directly to that port, so the reply comes back to this socket. Only
   * the owner of a name answers an SRV query for it, so a reply means this bridge's
   * responder, not some other device, is alive and hearing queries.
   *
   * <p>The query leaves by the bridge's own interface, set explicitly as JmDNS sets it on its
   * socket. Binding to the address is not enough: macOS sends multicast by the default
   * interface whatever the source address, so on a Mac whose default route is a VPN the
   * query would go out the tunnel, never reach JmDNS, and declare a healthy bridge dead.
   *
   * <p>Before HAP-Java has registered the service there is no name to ask for, and the probe
   * passes: the multicast send has already been tested, and there is nothing to discover yet.
   */
  static Probe answerProbe(
      final InetAddress address, final Supplier<Optional<String>> name, final Duration timeout) {
    return () -> {
      final var instance = name.get();
      if (instance.isEmpty() || instance.get().getBytes(StandardCharsets.UTF_8).length > 63) {
        // Nothing advertised yet, or a name too long for one DNS label, which could only be
        // asked for truncated - and a truncated name is never answered.
        return;
      }

      final var id = ThreadLocalRandom.current().nextInt(1, 0x10000);
      final byte[] query = srvQuery(instance.get(), HAP_SERVICE_TYPE, id);
      final var group = InetAddress.getByName(MDNS_GROUP);
      final var deadline = System.nanoTime() + timeout.toNanos();

      try (var socket = new MulticastSocket(new InetSocketAddress(address, 0))) {
        final var nic = NetworkInterface.getByInetAddress(address);
        if (nic != null) {
          socket.setNetworkInterface(nic);
        }
        socket.setTimeToLive(255);
        socket.send(new DatagramPacket(query, query.length, group, MDNS_PORT));

        final var buffer = new byte[9000];
        final var reply = new DatagramPacket(buffer, buffer.length);
        while (true) {
          final var remainingMillis = (deadline - System.nanoTime()) / 1_000_000;
          if (remainingMillis <= 0) {
            break;
          }
          socket.setSoTimeout((int) remainingMillis);
          try {
            socket.receive(reply);
          } catch (SocketTimeoutException e) {
            break;
          }
          if (isAnswerTo(buffer, reply.getLength(), id)) {
            return;
          }
        }
      }

      throw new IOException(
          "nothing answered an mDNS query for \""
              + instance.get()
              + "\" within "
              + timeout.toMillis()
              + " ms, so the bridge's own responder has stopped answering");
    };
  }

  /**
   * Whether a packet is an answer to the query with this ID: a response (QR set), no error,
   * the same ID, and at least one answer record.
   */
  static boolean isAnswerTo(final byte[] packet, final int length, final int id) {
    if (length < 12) {
      return false;
    }
    final var packetId = ((packet[0] & 0xff) << 8) | (packet[1] & 0xff);
    final var isResponse = (packet[2] & 0x80) != 0;
    final var responseCode = packet[3] & 0x0f;
    final var answers = ((packet[6] & 0xff) << 8) | (packet[7] & 0xff);
    return packetId == id && isResponse && responseCode == 0 && answers > 0;
  }

  /** A DNS query packet: one question, PTR, asking for a unicast reply. */
  static byte[] ptrQuery(final String name) {
    return query(0, null, name, QTYPE_PTR);
  }

  /**
   * A DNS query packet for one service instance's SRV record, asking for a unicast reply.
   *
   * <p>The instance name is a single label however it is spelled: it may contain spaces or
   * dots, and is sent as UTF-8, as DNS-SD has it.
   */
  static byte[] srvQuery(final String instance, final String serviceType, final int id) {
    return query(id, instance, serviceType, QTYPE_SRV);
  }

  private static byte[] query(
      final int id, final String instance, final String name, final int type) {
    final var out = new ByteArrayOutputStream();

    // Header: the ID, no flags, one question, no answer/authority/additional records.
    out.write((id >> 8) & 0xff);
    out.write(id & 0xff);
    out.write(new byte[] {0, 0, 0, 1, 0, 0, 0, 0, 0, 0}, 0, 10);

    if (instance != null) {
      final var bytes = instance.getBytes(StandardCharsets.UTF_8);
      if (bytes.length > 63) {
        throw new IllegalArgumentException("a DNS label is at most 63 bytes: " + instance);
      }
      out.write(bytes.length);
      out.write(bytes, 0, bytes.length);
    }
    for (final var label : name.split("\\.")) {
      if (label.isEmpty()) {
        continue;
      }
      final var bytes = label.getBytes(StandardCharsets.US_ASCII);
      out.write(bytes.length);
      out.write(bytes, 0, bytes.length);
    }
    out.write(0); // end of name

    out.write(0);
    out.write(type); // QTYPE

    // QCLASS = IN, with the top bit set: the mDNS "unicast response" flag. Responders
    // answer this socket directly instead of multicasting a reply at the whole network,
    // so a probe every minute costs the LAN almost nothing.
    out.write(0x80);
    out.write(0x01);

    return out.toByteArray();
  }

  private static String safeHostName(final JmDNS dns) {
    try {
      return dns == null ? "this host" : dns.getHostName();
    } catch (RuntimeException e) {
      return "this host";
    }
  }

  /**
   * A usable description of a failure. Several of the exceptions thrown here carry a null
   * message, and "cannot send mDNS multicast: null" tells nobody anything.
   */
  private static String describe(final Throwable error) {
    for (var current = error; current != null; current = current.getCause()) {
      if (current.getMessage() != null && !current.getMessage().isBlank()) {
        return error.getClass().getSimpleName() + ": " + current.getMessage();
      }
    }
    return error.getClass().getSimpleName();
  }
}
