package io.github.chelin1974.spanhome.homekit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.chelin1974.spanhome.homekit.HomeKitSessions.Outcome;
import io.github.chelin1974.spanhome.homekit.HomeKitSessions.RequestKey;
import io.github.chelin1974.spanhome.homekit.HomeKitSessions.Route;
import io.github.hapjava.server.impl.http.HomekitClientConnection;
import io.github.hapjava.server.impl.http.HttpRequest;
import io.github.hapjava.server.impl.http.HttpResponse;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * {@link TrackedHomekitHttpServer} over a real socket, with a stand-in for HAP-Java's
 * connection so no pairing is needed. The encrypted session after pair-verify is HAP-Java's
 * own {@code BinaryHandler}, used unchanged, and is not exercised here.
 */
class TrackedHomekitHttpServerTest {

  private final HomeKitSessions sessions = new HomeKitSessions();
  private final CopyOnWriteArrayList<FakeConnection> connections = new CopyOnWriteArrayList<>();
  private TrackedHomekitHttpServer server;
  private int port;

  @BeforeEach
  void start() throws Exception {
    server = new TrackedHomekitHttpServer(InetAddress.getLoopbackAddress(), 0, 2, sessions);
    port = server.start(callback -> {
      final var connection = new FakeConnection(callback);
      connections.add(connection);
      return connection;
    }).get(5, TimeUnit.SECONDS);
  }

  @AfterEach
  void stop() {
    server.stop();
  }

  @Test
  @DisplayName("a request reaches HAP-Java's connection and its answer comes back, counted")
  void answersAndCounts() throws Exception {
    try (var socket = new Socket(InetAddress.getLoopbackAddress(), port)) {
      final var status = send(socket, "GET /accessories HTTP/1.1\r\nHost: bridge\r\n\r\n");
      assertEquals("HTTP/1.1 200 OK", status);
    }
    await(() -> sessions.snapshot().closedUnverified() == 1);
    assertEquals(1L, sessions.snapshot().requests().get(new RequestKey(Route.ACCESSORIES, Outcome.OK)));
    assertEquals("/accessories", connections.getFirst().uris.getFirst());
  }

  /** The leak this class fixes: HAP-Java 2.0.7 never tells its connection the hub left. */
  @Test
  @DisplayName("a hub disconnecting closes HAP-Java's connection, dropping its subscriptions")
  void disconnectClosesTheConnection() throws Exception {
    try (var socket = new Socket(InetAddress.getLoopbackAddress(), port)) {
      send(socket, "GET /accessories HTTP/1.1\r\nHost: bridge\r\n\r\n");
    }
    assertTrue(connections.getFirst().closed.await(5, TimeUnit.SECONDS));
  }

  @Test
  @DisplayName("a request HAP-Java throws on is answered 500 and counted as failed")
  void failures() throws Exception {
    try (var socket = new Socket(InetAddress.getLoopbackAddress(), port)) {
      final var status = send(socket, "PUT /characteristics HTTP/1.1\r\nHost: bridge\r\nContent-Length: 2\r\n\r\n{}");
      assertEquals("HTTP/1.1 500 Internal Server Error", status);
    }
    await(() -> sessions.snapshot().closedUnverified() == 1);
    assertEquals(1L, sessions.snapshot().requests().get(new RequestKey(Route.CHARACTERISTICS_WRITE, Outcome.FAILED)));
  }

  @Test
  @DisplayName("events reach an open connection, and are counted as dropped once it has gone")
  void events() throws Exception {
    try (var socket = new Socket(InetAddress.getLoopbackAddress(), port)) {
      send(socket, "GET /accessories HTTP/1.1\r\nHost: bridge\r\n\r\n");
      connections.getFirst().outOfBand(new Response(200, HttpResponse.HttpVersion.EVENT_1_0));
      final var reader = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.ISO_8859_1));
      assertEquals("EVENT/1.0 200 OK", reader.readLine());
    }
    assertTrue(connections.getFirst().closed.await(5, TimeUnit.SECONDS));
    connections.getFirst().outOfBand(new Response(200, HttpResponse.HttpVersion.EVENT_1_0));
    assertEquals(1, sessions.snapshot().eventsSent());
    assertEquals(1, sessions.snapshot().eventsDropped());
  }

  @Test
  void connectionsAreCountedWhileOpen() throws Exception {
    try (var socket = new Socket(InetAddress.getLoopbackAddress(), port)) {
      send(socket, "GET /accessories HTTP/1.1\r\nHost: bridge\r\n\r\n");
      assertEquals(1, sessions.snapshot().unverifiedConnections());
    }
    await(() -> sessions.snapshot().unverifiedConnections() == 0);
  }

  /** Sends one request and returns the response's status line, skipping its headers and body. */
  private static String send(final Socket socket, final String request) throws IOException {
    socket.getOutputStream().write(request.getBytes(StandardCharsets.ISO_8859_1));
    socket.getOutputStream().flush();
    final var in = socket.getInputStream();
    final var status = readLine(in);
    var length = 0;
    for (var line = readLine(in); !line.isEmpty(); line = readLine(in)) {
      if (line.toLowerCase().startsWith("content-length:")) {
        length = Integer.parseInt(line.substring("content-length:".length()).trim());
      }
    }
    in.readNBytes(length);
    return status;
  }

  /** One CRLF-terminated line, read byte by byte so nothing past it is consumed. */
  private static String readLine(final java.io.InputStream in) throws IOException {
    final var line = new StringBuilder();
    for (int c = in.read(); c != -1 && c != '\n'; c = in.read()) {
      if (c != '\r') {
        line.append((char) c);
      }
    }
    return line.toString();
  }

  private static void await(final BooleanSupplier condition) throws InterruptedException {
    final var deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
    while (!condition.getAsBoolean()) {
      assertTrue(System.nanoTime() < deadline, "timed out waiting");
      Thread.sleep(10);
    }
  }

  private record Response(int status, HttpVersion version) implements HttpResponse {
    @Override
    public int getStatusCode() {
      return status;
    }

    @Override
    public HttpVersion getVersion() {
      return version;
    }

    @Override
    public ByteBuffer getBody() {
      return ByteBuffer.wrap("{}".getBytes(StandardCharsets.UTF_8));
    }
  }

  /** Answers GET with 200 and throws on PUT, as a broken characteristic would. */
  private static final class FakeConnection implements HomekitClientConnection {

    final Consumer<HttpResponse> callback;
    final CopyOnWriteArrayList<String> uris = new CopyOnWriteArrayList<>();
    final CountDownLatch closed = new CountDownLatch(1);

    FakeConnection(final Consumer<HttpResponse> callback) {
      this.callback = callback;
    }

    @Override
    public HttpResponse handleRequest(final HttpRequest request) {
      uris.add(request.getUri());
      return switch (request.getMethod()) {
        case PUT -> throw new IllegalStateException("characteristic is broken");
        default -> new Response(200, HttpResponse.HttpVersion.HTTP_1_1);
      };
    }

    @Override
    public byte[] decryptRequest(final byte[] ciphertext) {
      throw new UnsupportedOperationException();
    }

    @Override
    public byte[] encryptResponse(final byte[] plaintext) {
      throw new UnsupportedOperationException();
    }

    @Override
    public void close() {
      closed.countDown();
    }

    @Override
    public void outOfBand(final HttpResponse message) {
      callback.accept(message);
    }
  }
}
