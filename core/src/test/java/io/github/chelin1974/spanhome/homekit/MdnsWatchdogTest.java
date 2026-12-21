package io.github.chelin1974.spanhome.homekit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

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
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.jmdns.ServiceInfo;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

class MdnsWatchdogTest {

  /** A probe whose outcome the test controls, so no network is involved. */
  private static final class StubProbe implements MdnsWatchdog.Probe {
    boolean fail;
    int sends;

    @Override
    public void send() throws IOException {
      sends++;
      if (fail) {
        throw new IOException("No route to host");
      }
    }
  }

  @Nested
  @DisplayName("the multicast probe")
  class Probing {

    @Test
    @DisplayName("tolerates a blip rather than restarting over a DHCP renew")
    void oneFailureIsNotFatal() {
      final var probe = new StubProbe();
      final var deaths = new ArrayList<String>();
      final var watchdog = new MdnsWatchdog(probe, deaths::add, 3);

      probe.fail = true;
      watchdog.runProbe();

      assertTrue(watchdog.isHealthy());
      assertEquals(0, deaths.size());
    }

    @Test
    @DisplayName("declares the advertisement dead after enough consecutive failures")
    void repeatedFailuresAreFatal() {
      final var probe = new StubProbe();
      final var deaths = new ArrayList<String>();
      final var watchdog = new MdnsWatchdog(probe, deaths::add, 3);

      probe.fail = true;
      watchdog.runProbe();
      watchdog.runProbe();
      watchdog.runProbe();

      assertFalse(watchdog.isHealthy());
      assertTrue(watchdog.deadReason().isPresent());
      final var reason = watchdog.deadReason().orElseThrow();
      assertTrue(reason.contains("224.0.0.251"), reason);
      assertTrue(reason.contains("No route to host"), reason);
      assertEquals(1, deaths.size());
    }

    @Test
    @DisplayName("a success resets the run, so intermittent failures never add up")
    void successResetsTheCount() {
      final var probe = new StubProbe();
      final var watchdog = new MdnsWatchdog(probe, reason -> {
      }, 3);

      probe.fail = true;
      watchdog.runProbe();
      watchdog.runProbe();
      probe.fail = false;
      watchdog.runProbe();
      probe.fail = true;
      watchdog.runProbe();
      watchdog.runProbe();

      assertTrue(
          watchdog.isHealthy(),
          "two failures either side of a success must not count as four");
    }

    @Test
    @DisplayName("stops probing once dead, since JmDNS does not come back")
    void stopsProbingOnceDead() {
      final var probe = new StubProbe();
      final var watchdog = new MdnsWatchdog(probe, reason -> {
      }, 1);

      probe.fail = true;
      watchdog.runProbe();
      final var sendsWhenDeclaredDead = probe.sends;
      watchdog.runProbe();
      watchdog.runProbe();

      assertEquals(sendsWhenDeclaredDead, probe.sends);
    }

    @Test
    @DisplayName("a probe that throws unchecked is still a probe failure")
    void runtimeExceptionsCount() {
      final var watchdog =
          new MdnsWatchdog(
              () -> {
                throw new IllegalStateException("socket closed");
              },
              reason -> {
              },
              1);

      watchdog.runProbe();

      assertFalse(watchdog.isHealthy());
      assertTrue(watchdog.deadReason().orElseThrow().contains("socket closed"));
    }
  }

  @Nested
  @DisplayName("notifying the listener")
  class Notifying {

    @Test
    @DisplayName("fires once, however many times the failure is reported")
    void firesOnce() {
      final var probe = new StubProbe();
      final var deaths = new ArrayList<String>();
      final var watchdog = new MdnsWatchdog(probe, deaths::add, 1);

      probe.fail = true;
      watchdog.runProbe();
      watchdog.runProbe();
      watchdog.runProbe();

      assertEquals(1, deaths.size());
    }

    @Test
    @DisplayName("a listener that throws does not stop the failure being recorded")
    void listenerFailureIsContained() {
      final var probe = new StubProbe();
      final var called = new AtomicBoolean();
      final var watchdog =
          new MdnsWatchdog(
              probe,
              reason -> {
                called.set(true);
                throw new IllegalStateException("listener blew up");
              },
              1);

      probe.fail = true;
      watchdog.runProbe();

      assertTrue(called.get());
      assertFalse(watchdog.isHealthy());
    }
  }

  @Nested
  @DisplayName("the query packet")
  class QueryPacket {

    @Test
    @DisplayName("is a well-formed single-question PTR query")
    void isWellFormed() {
      final var query = MdnsWatchdog.ptrQuery("_hap._tcp.local.");

      // Header: id 0, flags 0, exactly one question, no records.
      for (var i = 0; i <= 4; i++) {
        assertEquals(0, query[i], "header byte " + i + " should be zero");
      }
      assertEquals(1, query[5], "QDCOUNT should be 1");
      for (var i = 6; i < 12; i++) {
        assertEquals(0, query[i], "record counts must be zero at byte " + i);
      }

      // Name: length-prefixed labels, terminated by a zero byte.
      final var name = new String(query, 12, query.length - 12, StandardCharsets.US_ASCII);
      assertTrue(name.contains("_hap"), name);
      assertTrue(name.contains("_tcp"), name);
      assertTrue(name.contains("local"), name);
      assertEquals(4, query[12], "first label \"_hap\" is four bytes");

      // Trailer: QTYPE = PTR (12), QCLASS = IN with the unicast-response bit set.
      assertEquals(0, query[query.length - 4]);
      assertEquals(12, query[query.length - 3], "QTYPE should be PTR");
      assertEquals((byte) 0x80, query[query.length - 2], "unicast-response bit");
      assertEquals((byte) 0x01, query[query.length - 1], "QCLASS should be IN");
    }

    @Test
    @DisplayName("ignores the trailing dot rather than emitting an empty label")
    void toleratesTheTrailingDot() {
      org.junit.jupiter.api.Assertions.assertArrayEquals(
          MdnsWatchdog.ptrQuery("_hap._tcp.local"),
          MdnsWatchdog.ptrQuery("_hap._tcp.local."));
    }
  }

  @Nested
  @DisplayName("the answer probe")
  class Answering {

    @Test
    @DisplayName("asks for one service instance's SRV record, by name, with its own ID")
    void srvQueryIsWellFormed() {
      final var query = MdnsWatchdog.srvQuery("Home Bridge (2)", "_hap._tcp.local.", 0xBEEF);

      assertEquals((byte) 0xBE, query[0], "ID, high byte");
      assertEquals((byte) 0xEF, query[1], "ID, low byte");
      assertEquals(0, query[2], "a query, not a response");
      assertEquals(1, query[5], "QDCOUNT should be 1");

      // The instance name is one label, spaces and all, ahead of the service type's labels.
      assertEquals(15, query[12], "\"Home Bridge (2)\" is one 15-byte label");
      assertEquals("Home Bridge (2)", new String(query, 13, 15, StandardCharsets.UTF_8));
      assertEquals(4, query[28], "then \"_hap\"");

      assertEquals(33, query[query.length - 3], "QTYPE should be SRV");
      assertEquals((byte) 0x80, query[query.length - 2], "unicast-response bit");
      assertEquals((byte) 0x01, query[query.length - 1], "QCLASS should be IN");
    }

    @Test
    @DisplayName("keeps a dot inside an instance name as part of that one label")
    void dotsInTheInstanceNameStayInTheLabel() {
      final var query = MdnsWatchdog.srvQuery("Mr. Bridge", "_hap._tcp.local.", 1);

      assertEquals(10, query[12], "\"Mr. Bridge\" is one 10-byte label");
    }

    @Test
    @DisplayName("refuses a name too long for one DNS label rather than truncating it")
    void refusesOverlongNames() {
      assertThrows(
          IllegalArgumentException.class,
          () -> MdnsWatchdog.srvQuery("x".repeat(64), "_hap._tcp.local.", 1));
    }

    @Test
    @DisplayName("accepts only a response to its own ID that carries an answer")
    void recognisesAnAnswer() {
      final var answer = header(0x1234, 0x84, 0x00, 1);
      assertTrue(MdnsWatchdog.isAnswerTo(answer, answer.length, 0x1234));

      assertFalse(MdnsWatchdog.isAnswerTo(answer, answer.length, 0x1235), "someone else's ID");
      final var query = header(0x1234, 0x00, 0x00, 1);
      assertFalse(MdnsWatchdog.isAnswerTo(query, query.length, 0x1234), "a query, not a reply");
      final var empty = header(0x1234, 0x84, 0x00, 0);
      assertFalse(MdnsWatchdog.isAnswerTo(empty, empty.length, 0x1234), "no answer records");
      final var error = header(0x1234, 0x84, 0x03, 1);
      assertFalse(MdnsWatchdog.isAnswerTo(error, error.length, 0x1234), "NXDOMAIN");
      assertFalse(MdnsWatchdog.isAnswerTo(answer, 11, 0x1234), "shorter than a header");
    }

    @Test
    @DisplayName("leaves an ordinary host name to JmDNS, and cuts one too long for a DNS label")
    void hostLabels() {
      assertEquals(
          Optional.empty(), MdnsWatchdog.shortenedHostLabel("Charlies-Mac-mini.local", "10.0.0.2"));
      assertEquals(Optional.empty(), MdnsWatchdog.shortenedHostLabel("10.0.0.2", "10.0.0.2"));
      assertEquals(
          Optional.empty(),
          MdnsWatchdog.shortenedHostLabel("2.0.0.10.in-addr.arpa", "10.0.0.2"));

      // A GitHub runner's name, on which JmDNS 3.5.6 answered nothing at all.
      final var label =
          MdnsWatchdog.shortenedHostLabel(
                  "runnervmee2he.1jbrb3qi2g2ujigidzf4jgcjbf.phxx.internal.cloudapp.net",
                  "10.1.0.240")
              .orElseThrow();
      assertTrue(label.length() <= 63, label);
      assertTrue(label.startsWith("runnervmee2he-1jbrb3qi2g2ujigidzf4jgcjbf-phxx-"), label);
      assertFalse(label.endsWith("-"), label);
      assertFalse(label.contains("."), label);
    }

    @Test
    @DisplayName("passes without touching the network while nothing is advertised yet")
    void nothingToAskForYet() throws IOException {
      // 192.0.2.1 is TEST-NET-1: binding to it would throw, so passing proves no socket opened.
      MdnsWatchdog.answerProbe(
              InetAddress.getByName("192.0.2.1"), Optional::empty, Duration.ofMillis(10))
          .send();
    }

    /**
     * The real thing: a JmDNS responder, a service registered on it the way HAP-Java does,
     * and the probe asking for it over the network. Skipped where this machine cannot loop
     * multicast back to itself, which some containers and CI sandboxes cannot.
     */
    @Test
    @DisplayName("is answered by a live JmDNS, and not once that JmDNS has closed itself")
    void againstARealResponder() throws Exception {
      final var address = lanAddressWithMulticast();
      assumeTrue(address.isPresent(), "no LAN address that loops multicast back to itself");

      final var watchdog = new MdnsWatchdog(address.get(), reason -> {});
      final var jmdns = watchdog.createJmDns(address.get());
      try {
        jmdns.registerService(
            ServiceInfo.create(MdnsWatchdog.HAP_SERVICE_TYPE, "Watchdog Test", 51999, "test"));
        assertEquals(Optional.of("Watchdog Test"), watchdog.advertisedName());

        final var probe =
            MdnsWatchdog.answerProbe(
                address.get(), watchdog::advertisedName, MdnsWatchdog.ANSWER_TIMEOUT);
        // JmDNS only answers once it has probed for and announced the name, a few seconds.
        final var impl = (javax.jmdns.impl.JmDNSImpl) jmdns;
        assertTrue(
            answersWithin(probe, Duration.ofSeconds(15)),
            () ->
                "a live responder answers; it did not, on "
                    + address.get()
                    + " ("
                    + interfaceName(address.get())
                    + "), with JmDNS announced="
                    + impl.isAnnounced()
                    + " probing="
                    + impl.isProbing()
                    + " closed="
                    + impl.isClosed()
                    + "; usable addresses here: "
                    + usableAddressesQuietly());

        final var stranger =
            MdnsWatchdog.answerProbe(
                address.get(), () -> Optional.of("Nobody Here"), Duration.ofMillis(500));
        assertThrows(IOException.class, stranger::send, "nobody owns that name");
      } finally {
        jmdns.close();
      }

      // Closing unregisters the service; the watchdog must still know what to ask for.
      assertEquals(Optional.of("Watchdog Test"), watchdog.advertisedName());
      final var afterClose =
          MdnsWatchdog.answerProbe(
              address.get(), watchdog::advertisedName, Duration.ofMillis(1500));
      final var failure = assertThrows(IOException.class, afterClose::send);
      assertTrue(failure.getMessage().contains("Watchdog Test"), failure.getMessage());
    }

    /**
     * JmDNS 3.5.6, left to name itself on a machine with a long name, announces and then
     * answers nothing. Seen on a GitHub runner; reproduced here on any machine by giving the
     * address that runner's name.
     */
    @Test
    @DisplayName("is answered on a machine whose name is too long for a DNS label")
    void answersOnAMachineWithALongName() throws Exception {
      final var address = lanAddressWithMulticast();
      assumeTrue(address.isPresent(), "no LAN address that loops multicast back to itself");
      final var longNamed =
          InetAddress.getByAddress(
              "runnervmee2he.1jbrb3qi2g2ujigidzf4jgcjbf.phxx.internal.cloudapp.net",
              address.get().getAddress());

      final var watchdog = new MdnsWatchdog(longNamed, reason -> {});
      final var jmdns = watchdog.createJmDns(longNamed);
      try {
        jmdns.registerService(
            ServiceInfo.create(MdnsWatchdog.HAP_SERVICE_TYPE, "Long Name Test", 51998, "test"));
        assertTrue(jmdns.getHostName().length() <= 63 + ".local.".length(), jmdns.getHostName());

        final var probe =
            MdnsWatchdog.answerProbe(
                longNamed, watchdog::advertisedName, MdnsWatchdog.ANSWER_TIMEOUT);
        assertTrue(
            answersWithin(probe, Duration.ofSeconds(15)),
            "JmDNS answers with host name " + jmdns.getHostName());
      } finally {
        jmdns.close();
      }
    }

    private static boolean answersWithin(final MdnsWatchdog.Probe probe, final Duration limit)
        throws InterruptedException {
      final var deadline = System.nanoTime() + limit.toNanos();
      while (System.nanoTime() < deadline) {
        try {
          probe.send();
          return true;
        } catch (IOException e) {
          Thread.sleep(250);
        }
      }
      return false;
    }

    /** An IPv4 address on which a multicast sent from this host comes back to it. */
    private static Optional<InetAddress> lanAddressWithMulticast() throws IOException {
      for (final var address : usableAddresses()) {
        try (var listener = new MulticastSocket(0)) {
          final var group = InetAddress.getByName("224.0.0.251");
          final var nic = NetworkInterface.getByInetAddress(address);
          listener.joinGroup(new InetSocketAddress(group, 0), nic);
          listener.setSoTimeout(1000);
          // Sent the way the probe sends: from the address, by its interface.
          try (var sender = new MulticastSocket(new InetSocketAddress(address, 0))) {
            sender.setNetworkInterface(nic);
            sender.send(new DatagramPacket(new byte[] {1}, 1, group, listener.getLocalPort()));
          }
          listener.receive(new DatagramPacket(new byte[16], 16));
          return Optional.of(address);
        } catch (SocketTimeoutException e) {
          // Multicast does not loop back on this interface; try the next.
        } catch (IOException | RuntimeException e) {
          // Not usable; try the next.
        }
      }
      return Optional.empty();
    }

    /** Every IPv4 address on an up, non-loopback, multicast-capable interface. */
    private static List<InetAddress> usableAddresses() throws IOException {
      final var addresses = new ArrayList<InetAddress>();
      for (final var nic : java.util.Collections.list(NetworkInterface.getNetworkInterfaces())) {
        if (nic.isUp() && !nic.isLoopback() && nic.supportsMulticast()) {
          nic.inetAddresses()
              .filter(java.net.Inet4Address.class::isInstance)
              .forEach(addresses::add);
        }
      }
      return addresses;
    }

    private static String usableAddressesQuietly() {
      try {
        return usableAddresses().toString();
      } catch (IOException e) {
        return "unknown (" + e.getMessage() + ")";
      }
    }

    private static String interfaceName(final InetAddress address) {
      try {
        final var nic = NetworkInterface.getByInetAddress(address);
        return nic == null ? "no interface" : nic.getName();
      } catch (IOException e) {
        return "unknown interface";
      }
    }

    private static byte[] header(
        final int id, final int flagsHigh, final int responseCode, final int answers) {
      return new byte[] {
        (byte) (id >> 8), (byte) id, (byte) flagsHigh, (byte) responseCode,
        0, 0, 0, (byte) answers, 0, 0, 0, 0
      };
    }
  }
}
