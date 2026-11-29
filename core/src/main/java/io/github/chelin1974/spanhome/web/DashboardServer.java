package io.github.chelin1974.spanhome.web;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.github.chelin1974.spanhome.web.DashboardModel.RelayResult;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.function.Supplier;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The Breaker Board dashboard, served on the home network.
 *
 * <pre>
 *   GET  /                              the page
 *   GET  /api/state                     every circuit, total and battery reading, live
 *   GET  /api/history                   24 h of 15-minute averages, from Prometheus
 *   GET  /api/circuits/{id}/detail      30 days of one circuit: averages, peaks, energy
 *   POST /api/circuits/{id}/relay       {"on": true|false}, with header X-Passcode
 * </pre>
 *
 * <p>Answers only devices on the local network (private, link-local and loopback addresses),
 * even if a router forwards the port by mistake. Switching needs the household passcode from
 * {@code dashboardPasscode}; with none set, the page is view-only. Five wrong passcodes from one
 * address lock that address out for five minutes.
 */
public final class DashboardServer implements AutoCloseable {

  private static final Logger log = LoggerFactory.getLogger(DashboardServer.class);
  private static final ObjectMapper MAPPER = new ObjectMapper();
  private static final Pattern DETAIL = Pattern.compile("^/api/circuits/([A-Za-z0-9._:-]{1,128})/detail$");
  private static final Pattern RELAY = Pattern.compile("^/api/circuits/([A-Za-z0-9._:-]{1,128})/relay$");

  static final int MAX_FAILURES = 5;
  static final Duration LOCKOUT = Duration.ofMinutes(5);

  private final DashboardModel model;
  private final PrometheusHistory history;
  private final byte[] passcode;
  private final HttpServer server;
  private final ExecutorService executor;
  private final Map<String, Failures> failures = new ConcurrentHashMap<>();

  static final class Failures {
    int count;
    Instant lockedUntil = Instant.EPOCH;
  }

  /**
   * @param history null when no Prometheus is configured; the page then shows live readings only
   * @param passcode null or blank for a view-only page
   */
  /**
   * Why the bridge is unreachable from Apple Home, or null while it is reachable.
   *
   * <p>Supplied rather than queried directly so the dashboard does not need to know about
   * the bridge, and so {@code /healthz} answers with live state on every request.
   */
  private final Supplier<String> advertisementFailure;

  public DashboardServer(final int port, final DashboardModel model, final PrometheusHistory history, final String passcode)
      throws IOException {
    this(port, model, history, passcode, () -> null);
  }

  /**
   * @param advertisementFailure returns why HomeKit cannot reach the bridge, or null when
   *     it can; drives {@code /healthz}
   */
  public DashboardServer(final int port, final DashboardModel model, final PrometheusHistory history, final String passcode,
      final Supplier<String> advertisementFailure) throws IOException {
    this.advertisementFailure = advertisementFailure == null ? () -> null : advertisementFailure;
    this.model = model;
    this.history = history;
    this.passcode = passcode == null || passcode.isBlank() ? null : passcode.getBytes(StandardCharsets.UTF_8);
    this.server = HttpServer.create(new InetSocketAddress(port), 0);
    this.executor = Executors.newFixedThreadPool(4, r -> {
      final var t = new Thread(r, "span-home-web");
      t.setDaemon(true);
      return t;
    });
    server.setExecutor(executor);
    server.createContext("/", this::handle);
  }

  public void start() {
    server.start();
  }

  public int port() {
    return server.getAddress().getPort();
  }

  public boolean switchingEnabled() {
    return passcode != null;
  }

  private void handle(final HttpExchange exchange) throws IOException {
    try (exchange) {
      final var remote = exchange.getRemoteAddress().getAddress();

      // Answered before the home-network check, deliberately. This is a supervisor's
      // liveness endpoint, and a probe that got a 403 would fail forever and restart the
      // container in a loop - a worse outcome than disclosing a status word, which is all
      // this returns. Kubernetes probes arrive from the node, whose address is usually
      // RFC1918 and would pass the check anyway, but a cluster on CGNAT space (100.64/10)
      // would not, and that trap is not worth leaving in place.
      if (exchange.getRequestMethod().equals("GET")
          && exchange.getRequestURI().getPath().equals("/healthz")) {
        healthz(exchange);
        return;
      }

      if (!isLocal(remote)) {
        send(exchange, 403, Map.of("error", "This dashboard only answers devices on the home network."));
        return;
      }
      final var path = exchange.getRequestURI().getPath();
      final var method = exchange.getRequestMethod();

      if (method.equals("GET") && (path.equals("/") || path.equals("/index.html"))) {
        page(exchange);
      } else if (method.equals("GET") && path.equals("/api/state")) {
        send(exchange, 200, model.state(switchingEnabled()));
      } else if (method.equals("GET") && path.equals("/api/history")) {
        history(exchange);
      } else {
        final var relay = RELAY.matcher(path);
        final var detail = DETAIL.matcher(path);
        if (relay.matches() && method.equals("POST")) {
          relay(exchange, relay.group(1), remote);
        } else if (detail.matches() && method.equals("GET")) {
          detail(exchange, detail.group(1));
        } else {
          send(exchange, 404, Map.of("error", "Not found"));
        }
      }
    } catch (RuntimeException e) {
      log.warn("dashboard request failed: {}", e.getMessage());
    }
  }

  private void page(final HttpExchange exchange) throws IOException {
    byte[] html;
    try (var in = DashboardServer.class.getResourceAsStream("/dashboard/index.html")) {
      if (in == null) {
        send(exchange, 500, Map.of("error", "The dashboard page is missing from the jar."));
        return;
      }
      html = in.readAllBytes();
    }
    exchange.getResponseHeaders().set("Content-Type", "text/html; charset=utf-8");
    exchange.getResponseHeaders().set("Cache-Control", "no-store");
    exchange.sendResponseHeaders(200, html.length);
    try (var out = exchange.getResponseBody()) {
      out.write(html);
    }
  }

  private void history(final HttpExchange exchange) throws IOException {
    if (history == null) {
      send(exchange, 200, Map.of("available", false, "reason", "No Prometheus is configured, so there is no history to show."));
      return;
    }
    try {
      final var body = new java.util.LinkedHashMap<String, Object>(history.last24Hours(System.currentTimeMillis()));
      body.put("available", true);
      send(exchange, 200, body);
    } catch (Exception e) {
      send(exchange, 200, Map.of("available", false,
          "reason", "Prometheus at " + history.base() + " did not answer (" + e.getMessage() + ")."));
    }
  }

  private void detail(final HttpExchange exchange, final String circuitId) throws IOException {
    final var legs = model.legsOf(circuitId);
    if (legs.isEmpty()) {
      send(exchange, 404, Map.of("error", "No such circuit."));
      return;
    }
    if (history == null) {
      send(exchange, 200, Map.of("available", false, "reason", "No Prometheus is configured, so there is no history to show."));
      return;
    }
    try {
      final var body = new java.util.LinkedHashMap<String, Object>(history.circuitDetail(legs.get(), System.currentTimeMillis()));
      body.put("available", true);
      send(exchange, 200, body);
    } catch (Exception e) {
      send(exchange, 200, Map.of("available", false,
          "reason", "Prometheus at " + history.base() + " did not answer (" + e.getMessage() + ")."));
    }
  }

  private void relay(final HttpExchange exchange, final String circuitId, final InetAddress remote) throws IOException {
    if (passcode == null) {
      send(exchange, 403, Map.of("error", "Switching from the dashboard is off. Set dashboardPasscode in span-home.config.json to turn it on."));
      return;
    }
    final var who = remote.getHostAddress();
    final var f = failures.computeIfAbsent(who, k -> new Failures());
    synchronized (f) {
      if (Instant.now().isBefore(f.lockedUntil)) {
        send(exchange, 429, Map.of("error", "Too many wrong passcodes. Try again in a few minutes."));
        return;
      }
      final var given = exchange.getRequestHeaders().getFirst("X-Passcode");
      if (given == null || !MessageDigest.isEqual(passcode, given.getBytes(StandardCharsets.UTF_8))) {
        f.count++;
        if (f.count >= MAX_FAILURES) {
          f.lockedUntil = Instant.now().plus(LOCKOUT);
          f.count = 0;
          log.warn("dashboard: {} wrong passcodes from {}; locked out for {} minutes", MAX_FAILURES, who, LOCKOUT.toMinutes());
        }
        send(exchange, 401, Map.of("error", "Wrong passcode."));
        return;
      }
      f.count = 0;
    }

    JsonNode body;
    try {
      body = MAPPER.readTree(exchange.getRequestBody().readNBytes(1024));
    } catch (IOException | JacksonException e) {
      send(exchange, 400, Map.of("error", "Send {\"on\": true} or {\"on\": false}."));
      return;
    }
    if (body == null || !body.path("on").isBoolean()) {
      send(exchange, 400, Map.of("error", "Send {\"on\": true} or {\"on\": false}."));
      return;
    }
    final var on = body.get("on").asBoolean();
    final var result = model.setRelay(circuitId, on);
    switch (result) {
      case OK -> {
        log.info("dashboard: {} turned circuit {} {}", who, circuitId, on ? "on" : "off");
        send(exchange, 200, Map.of("ok", true));
      }
      case LOCKED -> send(exchange, 409, Map.of("error", "This circuit can't be switched."));
      case NOT_FOUND -> send(exchange, 404, Map.of("error", "No such circuit."));
      case FAILED -> send(exchange, 502, Map.of("error", "The panel did not take the command."));
    }
  }

  /**
   * Liveness, for a supervisor rather than a person.
   *
   * <p>503 once the mDNS responder has died. The bridge is still serving this very page at
   * that point, which is exactly the trap: without an endpoint that tells the truth, a
   * liveness probe would keep passing forever while nothing in Apple Home could reach the
   * bridge. JmDNS does not recover, so a restart is the only fix and a failing probe is
   * how the supervisor learns to perform one.
   */
  private void healthz(final HttpExchange exchange) throws IOException {
    final var failure = advertisementFailure.get();
    if (failure == null) {
      send(exchange, 200, Map.of("status", "ok", "discoverable", true));
    } else {
      send(exchange, 503, Map.of("status", "unhealthy", "discoverable", false, "error", failure));
    }
  }

  /**
   * True for a loopback, link-local, private IPv4 or IPv6 unique-local address.
   *
   * <p>Public because the Spring Boot flavour's request filter uses this same check rather
   * than reimplementing it: the two front ends must agree on what counts as the home network,
   * and a second copy of this is a second thing to get wrong.
   */
  public static boolean isLocal(final InetAddress address) {
    if (address == null) {
      return false;
    }
    if (address.isLoopbackAddress() || address.isLinkLocalAddress() || address.isSiteLocalAddress()) {
      return true;
    }
    if (address instanceof Inet6Address) {
      final byte first = address.getAddress()[0];
      return (first & 0xfe) == 0xfc; // fc00::/7
    }
    return false;
  }

  private static void send(HttpExchange exchange, int status, Object body) throws IOException {
    final var bytes = MAPPER.writeValueAsBytes(body);
    exchange.getResponseHeaders().set("Content-Type", "application/json");
    exchange.getResponseHeaders().set("Cache-Control", "no-store");
    exchange.sendResponseHeaders(status, bytes.length);
    try (var out = exchange.getResponseBody()) {
      out.write(bytes);
    }
  }

  @Override
  public void close() {
    server.stop(0);
    executor.shutdownNow();
  }
}
