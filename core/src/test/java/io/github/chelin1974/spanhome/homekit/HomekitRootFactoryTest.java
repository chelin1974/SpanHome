package io.github.chelin1974.spanhome.homekit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.hapjava.server.HomekitAccessoryCategories;
import io.github.hapjava.server.impl.HomekitRootFactory;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import javax.jmdns.JmDNS;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The real HAP-Java bridge, on {@link TrackedHomekitHttpServer}: proves the shim builds a root
 * that starts our server and routes HAP-Java's requests through it.
 */
class HomekitRootFactoryTest {

  @TempDir Path directory;

  @Test
  void hapJavaAnswersThroughTheTrackedServer() throws Exception {
    final JmDNS jmdns;
    try {
      jmdns = JmDNS.create(InetAddress.getLoopbackAddress());
    } catch (IOException e) {
      assumeTrue(false, "no mDNS on loopback here: " + e.getMessage());
      return;
    }
    final int port;
    try (var free = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
      port = free.getLocalPort();
    }
    final var sessions = new HomeKitSessions();
    final var server = new TrackedHomekitHttpServer(InetAddress.getLoopbackAddress(), port, 1, sessions);
    final var root = HomekitRootFactory.createBridge(
        server, jmdns, FileAuthInfo.loadOrCreate(directory.resolve("state.json")),
        "Test", HomekitAccessoryCategories.BRIDGES, "Test", "Test", "test", "1.0.0", "1.0.0");
    try {
      root.start();
      final var status = statusLine(port);
      // Unpaired and unverified, HAP-Java refuses the accessory list; what matters is that it
      // was HAP-Java answering, through this server.
      assertTrue(status.startsWith("HTTP/1.1 "), status);
      final var deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
      while (sessions.snapshot().closedUnverified() == 0 && System.nanoTime() < deadline) {
        Thread.sleep(10);
      }
      assertEquals(1, sessions.snapshot().closedUnverified());
      assertEquals(1L, sessions.snapshot().requests().values().stream().mapToLong(Long::longValue).sum());
    } finally {
      root.stop();
      jmdns.close();
    }
  }

  private static String statusLine(final int port) throws Exception {
    final var deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
    while (true) {
      try (var socket = new Socket(InetAddress.getLoopbackAddress(), port)) {
        socket.getOutputStream().write(
            "GET /accessories HTTP/1.1\r\nHost: bridge\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
        final var line = new StringBuilder();
        for (int c = socket.getInputStream().read(); c != -1 && c != '\r'; c = socket.getInputStream().read()) {
          line.append((char) c);
        }
        return line.toString();
      } catch (java.net.ConnectException notYet) {
        if (System.nanoTime() > deadline) {
          throw notYet;
        }
        Thread.sleep(20);
      }
    }
  }
}
