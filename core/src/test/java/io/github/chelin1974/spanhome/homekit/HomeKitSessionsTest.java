package io.github.chelin1974.spanhome.homekit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.chelin1974.spanhome.homekit.HomeKitSessions.Outcome;
import io.github.chelin1974.spanhome.homekit.HomeKitSessions.RequestKey;
import io.github.chelin1974.spanhome.homekit.HomeKitSessions.Route;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** {@link HomeKitSessions}: the counts the exporter sends and Grafana alerts on. */
class HomeKitSessionsTest {

  private final AtomicLong clock = new AtomicLong();
  private final HomeKitSessions sessions = new HomeKitSessions(clock::get);

  @Test
  @DisplayName("a connection counts as unverified until pair-verify, then as verified")
  void verifiedOrNot() {
    final var session = sessions.opened("/192.168.1.236:49474");
    assertEquals(1, sessions.snapshot().unverifiedConnections());
    assertEquals(0, sessions.snapshot().verifiedConnections());

    session.verify();
    session.verify(); // twice must not count twice
    assertTrue(session.verified());
    assertEquals(0, sessions.snapshot().unverifiedConnections());
    assertEquals(1, sessions.snapshot().verifiedConnections());
  }

  /**
   * The distinction the outage needed: a hub that connects and leaves without verifying is a
   * controller the bridge did not recognise, or a broken handshake.
   */
  @Test
  @DisplayName("closing counts by whether the controller had verified, and only once")
  void closedByVerification() {
    final var verified = sessions.opened("/192.168.1.126:51679");
    verified.verify();
    verified.closed();
    verified.closed();
    sessions.opened("/192.168.1.71:49218").closed();

    final var snapshot = sessions.snapshot();
    assertEquals(1, snapshot.closedVerified());
    assertEquals(1, snapshot.closedUnverified());
    assertEquals(0, snapshot.verifiedConnections());
    assertEquals(0, snapshot.unverifiedConnections());
  }

  @Test
  @DisplayName("a closed session cannot verify afterwards and skew the gauge")
  void noVerifyAfterClose() {
    final var session = sessions.opened("/192.168.1.71:49218");
    session.closed();
    session.verify();
    assertEquals(0, sessions.snapshot().verifiedConnections());
    assertEquals(0, sessions.snapshot().unverifiedConnections());
  }

  @Test
  @DisplayName("requests count by route and outcome, with latency per route")
  void requests() {
    final var session = sessions.opened("/192.168.1.236:49474");
    session.request(Route.CHARACTERISTICS_READ, Outcome.OK, 3_000_000); // 3 ms
    session.request(Route.CHARACTERISTICS_READ, Outcome.OK, 2_000_000_000L); // 2 s
    session.request(Route.CHARACTERISTICS_WRITE, Outcome.FAILED, 1_000_000);

    final var snapshot = sessions.snapshot();
    assertEquals(2L, snapshot.requests().get(new RequestKey(Route.CHARACTERISTICS_READ, Outcome.OK)));
    assertEquals(1L, snapshot.requests().get(new RequestKey(Route.CHARACTERISTICS_WRITE, Outcome.FAILED)));

    final var reads = snapshot.durations().get(Route.CHARACTERISTICS_READ);
    assertEquals(2, reads.count());
    assertEquals(2.003, reads.sum(), 1e-9);
    assertEquals(HomeKitSessions.DURATION_BOUNDS.size() + 1, reads.bucketCounts().size());
    assertEquals(1L, reads.bucketCounts().get(0), "3 ms is in the first bucket, <= 5 ms");
    assertEquals(1L, reads.bucketCounts().get(HomeKitSessions.DURATION_BOUNDS.indexOf(2.5)), "2 s is in the <= 2.5 s bucket");
    assertFalse(snapshot.durations().containsKey(Route.ACCESSORIES), "routes never seen send no histogram");
  }

  @Test
  @DisplayName("a latency exactly on a bound falls in that bucket, and past the last in the overflow")
  void bucketEdges() {
    final var session = sessions.opened("/192.168.1.236:49474");
    session.request(Route.OTHER, Outcome.OK, 5_000_000); // exactly 5 ms
    session.request(Route.OTHER, Outcome.OK, 60_000_000_000L); // a minute

    final var counts = sessions.snapshot().durations().get(Route.OTHER).bucketCounts();
    assertEquals(1L, counts.get(0));
    assertEquals(1L, counts.getLast());
  }

  @Test
  void eventsCountDeliveredAndDropped() {
    sessions.event(true);
    sessions.event(true);
    sessions.event(false);
    assertEquals(2, sessions.snapshot().eventsSent());
    assertEquals(1, sessions.snapshot().eventsDropped());
  }

  @Test
  @DisplayName("routes come from the path, ignoring the query, and PUT /characteristics is a write")
  void routes() {
    record Case(String method, String uri, Route expected) {}
    for (final var c : List.of(
        new Case("POST", "/pair-setup", Route.PAIR_SETUP),
        new Case("POST", "/pair-verify", Route.PAIR_VERIFY),
        new Case("GET", "/accessories", Route.ACCESSORIES),
        new Case("GET", "/characteristics?id=12.10,12.11", Route.CHARACTERISTICS_READ),
        new Case("PUT", "/characteristics", Route.CHARACTERISTICS_WRITE),
        new Case("POST", "/pairings", Route.PAIRINGS),
        new Case("POST", "/identify", Route.IDENTIFY),
        new Case("GET", "/anything-else", Route.OTHER))) {
      assertEquals(c.expected(), Route.of(c.method(), c.uri()), c.method() + " " + c.uri());
    }
  }

  @Test
  void outcomesFromStatus() {
    assertEquals(Outcome.OK, Outcome.ofStatus(204));
    assertEquals(Outcome.CLIENT_ERROR, Outcome.ofStatus(470));
    assertEquals(Outcome.SERVER_ERROR, Outcome.ofStatus(503));
  }
}
