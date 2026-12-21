package io.github.chelin1974.spanhome.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.chelin1974.spanhome.SpanHomeBridge;
import io.github.chelin1974.spanhome.SpanHomeConfig;
import java.nio.file.Files;
import java.util.ArrayList;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.availability.AvailabilityChangeEvent;
import org.springframework.boot.availability.LivenessState;

class BridgeLifecycleTest {

  @Test
  @DisplayName("a dead advertisement marks liveness BROKEN and then exits, so any supervisor restarts it")
  void deadAdvertisementExits() throws Exception {
    final var dir = Files.createTempDirectory("span-lifecycle-test");
    final var file = dir.resolve("span-home.config.json");
    Files.writeString(file, "{ \"panels\": [{ \"serial\": \"nj-0000-00000\" }] }");
    final var bridge = new SpanHomeBridge(SpanHomeConfig.load(file));

    final var events = new ArrayList<Object>();
    final var status = new BridgeStatus();
    final var lifecycle = new BridgeLifecycle(bridge, status, events::add);
    final var exits = new ArrayList<Integer>();
    lifecycle.exit = exits::add;

    lifecycle.advertisementDead("JmDNS gave up");

    assertEquals(1, events.size());
    final var event = (AvailabilityChangeEvent<?>) events.get(0);
    assertEquals(LivenessState.BROKEN, event.getState());
    assertFalse(status.discoverable());
    assertTrue(status.advertisementFailure().orElseThrow().contains("JmDNS gave up"));
    assertEquals(java.util.List.of(70), exits);
  }
}
