package io.github.chelin1974.spanhome.web;

import io.github.chelin1974.spanhome.homekit.CircuitOutlet;
import io.github.chelin1974.spanhome.span.HomieTree;
import io.github.chelin1974.spanhome.span.HomieTree.Device;
import io.github.chelin1974.spanhome.span.SpanReadings;
import io.github.chelin1974.spanhome.span.SpanReadings.Relay;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.BooleanSupplier;

/**
 * What the dashboard and the metrics exporter read: every panel's circuits, totals and battery,
 * straight from the live {@link HomieTree}s, plus switching through the same {@link CircuitOutlet}s
 * HomeKit uses, so both paths obey the same switchable and read-only rules.
 */
public final class DashboardModel {

  /**
   * One panel as the bridge set it up.
   *
   * @param label the panel's short name from the config ("Main")
   * @param outlets circuit ID to its HomeKit outlet; hidden circuits have none
   * @param hidden IDs of circuits listed in {@code hiddenCircuits}
   * @param connected whether the MQTT connection to the panel is up
   */
  public record PanelSource(
      String label, HomieTree tree, Map<String, CircuitOutlet> outlets, Set<String> hidden, BooleanSupplier connected) {}

  public enum RelayResult {
    OK,
    NOT_FOUND,
    LOCKED,
    FAILED
  }

  /** Which room a circuit is in, from the config; null for none. */
  @FunctionalInterface
  public interface Rooms {
    String roomOf(String panelLabel, String circuitName, String circuitId);
  }

  private final List<PanelSource> panels;
  private final Rooms rooms;

  public DashboardModel(final List<PanelSource> panels) {
    this(panels, (panel, name, id) -> null);
  }

  public DashboardModel(final List<PanelSource> panels, final Rooms rooms) {
    this.panels = List.copyOf(panels);
    this.rooms = rooms;
  }

  public List<PanelSource> panels() {
    return panels;
  }

  /** Every panel, circuit and battery reading, shaped for the page. */
  public Map<String, Object> state(final boolean switchingEnabled) {
    final var panelViews = new ArrayList<Object>();
    var house = 0D;
    for (final var panel : panels) {
      final var tree = panel.tree();
      final var draw = SpanReadings.panelConsumptionWatts(tree);
      house += draw;

      final var circuits = new ArrayList<Object>();
      final var all = SpanReadings.circuits(tree);
      for (final var circuit : all) {
        final var outlet = panel.outlets().get(circuit.id());
        final var c = new LinkedHashMap<String, Object>();
        if (outlet != null && outlet.isCombined()) {
          // One entry for the whole combined circuit, under its first leg.
          if (!circuit.id().equals(outlet.circuitId())) {
            continue;
          }
          final List<Device> legs = all.stream().filter(d -> outlet.legs().contains(d.id())).toList();
          var room = rooms.roomOf(panel.label(), outlet.displayName(), circuit.id());
          for (var i = 0; room == null && i < legs.size(); i++) {
            room = rooms.roomOf(panel.label(), SpanReadings.name(tree, legs.get(i)), legs.get(i).id());
          }
          c.put("id", circuit.id());
          c.put("name", outlet.displayName());
          c.put("spaces", legs.stream().flatMap(d -> spaces(SpanReadings.spaces(tree, d.id())).stream()).sorted().toList());
          c.put("watts", round1(outlet.watts()));
          c.put("on", outlet.relayClosed());
          c.put("hidden", false);
          c.put("room", room);
          c.put("locked", legs.stream().anyMatch(d -> !SpanReadings.relayControllable(tree, d)));
          c.put("switchable", outlet.isSwitchable());
          c.put("legs", outlet.legs());
          circuits.add(c);
          continue;
        }
        c.put("id", circuit.id());
        c.put("name", outlet != null ? outlet.displayName() : SpanReadings.name(tree, circuit));
        c.put("spaces", spaces(SpanReadings.spaces(tree, circuit.id())));
        c.put("watts", round1(SpanReadings.consumptionWatts(tree, circuit.id())));
        c.put("on", SpanReadings.relay(tree, circuit.id()) == Relay.CLOSED);
        c.put("hidden", panel.hidden().contains(circuit.id()));
        c.put("room", rooms.roomOf(panel.label(), SpanReadings.name(tree, circuit), circuit.id()));
        c.put("locked", !SpanReadings.relayControllable(tree, circuit));
        c.put("switchable", outlet != null && outlet.isSwitchable());
        circuits.add(c);
      }

      final var p = new LinkedHashMap<String, Object>();
      p.put("label", panel.label());
      p.put("serial", tree.rootId());
      p.put("model", tree.value(tree.rootId(), "info", "model").orElse(null));
      p.put("firmware", tree.value(tree.rootId(), "info", "firmware-version").orElse(null));
      p.put("connected", panel.connected().getAsBoolean());
      p.put("volts", round1(SpanReadings.panelVoltage(tree)));
      p.put("watts", round1(draw));
      p.put("circuits", circuits);
      p.put("battery", battery(tree).orElse(null));
      panelViews.add(p);
    }

    final var state = new LinkedHashMap<String, Object>();
    state.put("time", System.currentTimeMillis());
    state.put("houseWatts", round1(house));
    state.put("switching", switchingEnabled);
    state.put("panels", panelViews);
    return state;
  }

  private static Optional<Map<String, Object>> battery(final HomieTree tree) {
    return SpanReadings.battery(tree).map(bess -> {
      final var b = new LinkedHashMap<String, Object>();
      b.put("percent", SpanReadings.stateOfCharge(tree, bess.id()).orElse(null));
      b.put("flow", SpanReadings.batteryFlow(tree).name().toLowerCase());
      b.put("grid", SpanReadings.grid(tree).name().toLowerCase());
      b.put("backupMinutes", SpanReadings.backupMinutesRemaining(tree).orElse(null));
      return b;
    });
  }

  /**
   * The circuit IDs behind a dashboard circuit: its legs when combined, itself otherwise.
   * Empty for an ID no panel has, so nothing unknown reaches a Prometheus query.
   */
  public Optional<List<String>> legsOf(final String circuitId) {
    for (final var panel : panels) {
      final var outlet = panel.outlets().get(circuitId);
      if (outlet != null) {
        return Optional.of(outlet.legs());
      }
      for (final var circuit : SpanReadings.circuits(panel.tree())) {
        if (circuit.id().equals(circuitId)) {
          return Optional.of(List.of(circuitId));
        }
      }
    }
    return Optional.empty();
  }

  /** Switches a circuit through its HomeKit outlet, so Home and the page stay in step. */
  public RelayResult setRelay(final String circuitId, final boolean on) {
    for (final var panel : panels) {
      final var outlet = panel.outlets().get(circuitId);
      if (outlet == null) {
        continue;
      }
      if (!outlet.isSwitchable()) {
        return RelayResult.LOCKED;
      }
      try {
        outlet.setPowerState(on);
        return RelayResult.OK;
      } catch (Exception e) {
        return RelayResult.FAILED;
      }
    }
    return RelayResult.NOT_FOUND;
  }

  static List<Integer> spaces(final String raw) {
    return Arrays.stream(raw.split(","))
        .map(String::trim)
        .filter(s -> s.matches("\\d+"))
        .map(Integer::valueOf)
        .toList();
  }

  static double round1(final double value) {
    return Math.round(value * 10) / 10.0;
  }
}
