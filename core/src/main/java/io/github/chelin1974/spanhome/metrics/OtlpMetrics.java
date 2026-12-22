package io.github.chelin1974.spanhome.metrics;

import io.github.chelin1974.spanhome.homekit.HomeKitSessions;
import io.github.chelin1974.spanhome.homekit.HomeKitSessions.Histogram;
import io.github.chelin1974.spanhome.span.HomieTree;
import io.github.chelin1974.spanhome.span.HomieTree.Device;
import io.github.chelin1974.spanhome.span.SpanReadings;
import io.github.chelin1974.spanhome.span.SpanReadings.BatteryFlow;
import io.github.chelin1974.spanhome.span.SpanReadings.Grid;
import io.github.chelin1974.spanhome.span.SpanReadings.Relay;
import io.github.chelin1974.spanhome.web.DashboardModel;
import io.github.chelin1974.spanhome.web.DashboardModel.PanelSource;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Turns the panels' live readings into an OTLP metrics request (the JSON encoding of
 * {@code ExportMetricsServiceRequest}).
 *
 * <p>Pure: no network, no clock of its own, so the exact payload is easy to test. Metric names
 * follow OpenTelemetry's dotted style; Prometheus' OTLP receiver turns {@code span.circuit.power}
 * with unit {@code W} into {@code span_circuit_power_watts}, and attribute {@code circuit.id}
 * into label {@code circuit_id}. The two on/off gauges carry no unit: Prometheus would turn the
 * dimensionless unit {@code 1} into a misleading {@code _ratio} suffix. Energy goes out in
 * joules, the base unit: Prometheus does not translate {@code Wh} and would put it in the name raw.
 *
 * <table>
 *   <caption>Metrics</caption>
 *   <tr><th>Name</th><th>Kind</th><th>Unit</th><th>Attributes</th></tr>
 *   <tr><td>span.circuit.power</td><td>gauge</td><td>W</td><td>panel, circuit, circuit.id, circuit.spaces</td></tr>
 *   <tr><td>span.circuit.relay</td><td>gauge (1 = on)</td><td>none</td><td>same</td></tr>
 *   <tr><td>span.circuit.energy</td><td>cumulative sum</td><td>J</td><td>same</td></tr>
 *   <tr><td>span.panel.power</td><td>gauge</td><td>W</td><td>panel, panel.serial</td></tr>
 *   <tr><td>span.panel.voltage</td><td>gauge</td><td>V</td><td>panel, panel.serial</td></tr>
 *   <tr><td>span.house.power</td><td>gauge</td><td>W</td><td>none</td></tr>
 *   <tr><td>span.battery.charge</td><td>gauge</td><td>%</td><td>panel</td></tr>
 *   <tr><td>span.battery.power</td><td>gauge, + charging</td><td>W</td><td>panel</td></tr>
 *   <tr><td>span.grid.connected</td><td>gauge (1 = on grid)</td><td>none</td><td>panel</td></tr>
 *   <tr><td>span.homekit.connections</td><td>gauge</td><td>none</td><td>homekit.verified</td></tr>
 *   <tr><td>span.homekit.connections.closed</td><td>cumulative sum</td><td>none</td><td>homekit.verified</td></tr>
 *   <tr><td>span.homekit.requests</td><td>cumulative sum</td><td>none</td><td>homekit.route, homekit.outcome</td></tr>
 *   <tr><td>span.homekit.request.duration</td><td>histogram</td><td>s</td><td>homekit.route</td></tr>
 *   <tr><td>span.homekit.events</td><td>cumulative sum</td><td>none</td><td>homekit.delivered</td></tr>
 * </table>
 *
 * <p>The HomeKit series describe the bridge rather than the panels, so they go out even while
 * every panel is disconnected: that is exactly when it matters whether Apple Home still gets
 * answers.
 */
public final class OtlpMetrics {

  /** OTLP's AGGREGATION_TEMPORALITY_CUMULATIVE. */
  static final int CUMULATIVE = 2;

  /** One reading. {@code cumulative} marks a monotonic sum rather than a gauge. */
  public record Point(String name, String unit, String description, boolean cumulative, double value, Map<String, String> attributes) {}

  /** One cumulative histogram series. */
  public record HistogramPoint(String name, String unit, String description, Histogram histogram, Map<String, String> attributes) {}

  private OtlpMetrics() {}

  /** Every reading worth keeping history for, across all panels. */
  public static List<Point> collect(final DashboardModel model) {
    final var points = new ArrayList<Point>();
    var house = 0D;
    for (final var panel : model.panels()) {
      final var tree = panel.tree();
      if (!panel.connected().getAsBoolean()) {
        continue; // a stale reading is worse than a gap in the graph
      }
      final var label = panel.label();
      for (final var circuit : SpanReadings.circuits(tree)) {
        final var attrs = new LinkedHashMap<String, String>();
        attrs.put("panel", label);
        attrs.put("circuit", SpanReadings.name(tree, circuit));
        attrs.put("circuit.id", circuit.id());
        attrs.put("circuit.spaces", SpanReadings.spaces(tree, circuit.id()));
        points.add(new Point("span.circuit.power", "W", "Power the circuit is drawing", false,
            SpanReadings.consumptionWatts(tree, circuit.id()), attrs));
        points.add(new Point("span.circuit.relay", "", "Circuit relay state: 1 closed (on), 0 open (off)", false,
            SpanReadings.relay(tree, circuit.id()) == Relay.CLOSED ? 1 : 0, attrs));
        tree.number(circuit.id(), "meter", "exported-energy").ifPresent(wh ->
            points.add(new Point("span.circuit.energy", "J", "Energy the circuit has drawn", true, Math.max(0, wh) * 3600, attrs)));
      }

      final var draw = SpanReadings.panelConsumptionWatts(tree);
      house += draw;
      final var panelAttrs = Map.of("panel", label, "panel.serial", tree.rootId());
      points.add(new Point("span.panel.power", "W", "Sum of the panel's circuit draw", false, draw, panelAttrs));
      final var volts = SpanReadings.panelVoltage(tree);
      if (volts > 0) {
        points.add(new Point("span.panel.voltage", "V", "Average of the panel's two line voltages", false, volts, panelAttrs));
      }

      SpanReadings.battery(tree).ifPresent(bess -> {
        final var batteryAttrs = Map.of("panel", label);
        SpanReadings.stateOfCharge(tree, bess.id()).ifPresent(soc ->
            points.add(new Point("span.battery.charge", "%", "Backup battery state of charge", false, soc, batteryAttrs)));
        tree.number(tree.rootId(), "power-flows", "battery").ifPresent(watts ->
            points.add(new Point("span.battery.power", "W", "Battery power; positive while charging", false, watts, batteryAttrs)));
        final Grid grid = SpanReadings.grid(tree);
        if (grid != Grid.UNKNOWN) {
          points.add(new Point("span.grid.connected", "", "1 while on grid, 0 during an outage", false,
              grid == Grid.ON_GRID ? 1 : 0, batteryAttrs));
        }
      });
    }
    if (points.stream().anyMatch(p -> p.name().equals("span.panel.power"))) {
      points.add(new Point("span.house.power", "W", "Sum of every panel's circuit draw", false, house, Map.of()));
    }
    return points;
  }

  /** What the bridge's HomeKit connections have done: counts and gauges. */
  public static List<Point> homeKit(final HomeKitSessions.Snapshot snapshot) {
    final var points = new ArrayList<Point>();
    final var connections = "Open HomeKit connections, by whether the controller has completed pair-verify";
    points.add(new Point("span.homekit.connections", "", connections, false,
        snapshot.verifiedConnections(), Map.of("homekit.verified", "true")));
    points.add(new Point("span.homekit.connections", "", connections, false,
        snapshot.unverifiedConnections(), Map.of("homekit.verified", "false")));
    final var closed = "HomeKit connections closed, by whether the controller had completed pair-verify";
    points.add(new Point("span.homekit.connections.closed", "", closed, true,
        snapshot.closedVerified(), Map.of("homekit.verified", "true")));
    points.add(new Point("span.homekit.connections.closed", "", closed, true,
        snapshot.closedUnverified(), Map.of("homekit.verified", "false")));
    snapshot.requests().entrySet().stream()
        .sorted(Map.Entry.comparingByKey(java.util.Comparator
            .comparing((HomeKitSessions.RequestKey key) -> key.route())
            .thenComparing(HomeKitSessions.RequestKey::outcome)))
        .forEach(entry -> points.add(new Point("span.homekit.requests", "",
            "HomeKit requests answered, by kind and outcome", true, entry.getValue(),
            Map.of("homekit.route", entry.getKey().route().label(),
                "homekit.outcome", entry.getKey().outcome().label()))));
    final var events = "Characteristic change notifications offered to HomeKit controllers";
    points.add(new Point("span.homekit.events", "", events, true,
        snapshot.eventsSent(), Map.of("homekit.delivered", "true")));
    points.add(new Point("span.homekit.events", "", events, true,
        snapshot.eventsDropped(), Map.of("homekit.delivered", "false")));
    return points;
  }

  /** HomeKit request latency, one series per kind of request seen so far. */
  public static List<HistogramPoint> homeKitDurations(final HomeKitSessions.Snapshot snapshot) {
    return snapshot.durations().entrySet().stream()
        .sorted(Map.Entry.comparingByKey())
        .map(entry -> new HistogramPoint("span.homekit.request.duration", "s",
            "Time to answer a HomeKit request", entry.getValue(),
            Map.of("homekit.route", entry.getKey().label())))
        .toList();
  }

  /** As {@link #request(List, List, long, long, Map, String)}, with no histograms. */
  public static Map<String, Object> request(
      final List<Point> points, final long nowNanos, final long startNanos, final Map<String, String> resource, final String version) {
    return request(points, List.of(), nowNanos, startNanos, resource, version);
  }

  /**
   * The OTLP JSON request. Points with the same name become one metric with several data points.
   *
   * @param startNanos when cumulative sums and histograms started counting (the bridge's start)
   */
  public static Map<String, Object> request(
      final List<Point> points, final List<HistogramPoint> histograms, final long nowNanos, final long startNanos,
      final Map<String, String> resource, final String version) {
    final var metrics = new LinkedHashMap<String, Map<String, Object>>();
    for (final var point : points) {
      final var metric = metrics.computeIfAbsent(point.name(), name -> {
        final var m = new LinkedHashMap<String, Object>();
        m.put("name", name);
        m.put("unit", point.unit());
        m.put("description", point.description());
        final var data = new LinkedHashMap<String, Object>();
        if (point.cumulative()) {
          data.put("aggregationTemporality", CUMULATIVE);
          data.put("isMonotonic", true);
          data.put("dataPoints", new ArrayList<>());
          m.put("sum", data);
        } else {
          data.put("dataPoints", new ArrayList<>());
          m.put("gauge", data);
        }
        return m;
      });
      @SuppressWarnings("unchecked")
      final var data = (Map<String, Object>) metric.get(point.cumulative() ? "sum" : "gauge");
      @SuppressWarnings("unchecked")
      final var dataPoints = (List<Object>) data.get("dataPoints");
      final var dp = new LinkedHashMap<String, Object>();
      dp.put("attributes", attributes(point.attributes()));
      if (point.cumulative()) {
        dp.put("startTimeUnixNano", Long.toString(startNanos));
      }
      // OTLP JSON carries 64-bit integers as strings.
      dp.put("timeUnixNano", Long.toString(nowNanos));
      dp.put("asDouble", point.value());
      dataPoints.add(dp);
    }
    for (final var point : histograms) {
      final var metric = metrics.computeIfAbsent(point.name(), name -> {
        final var m = new LinkedHashMap<String, Object>();
        m.put("name", name);
        m.put("unit", point.unit());
        m.put("description", point.description());
        final var data = new LinkedHashMap<String, Object>();
        data.put("aggregationTemporality", CUMULATIVE);
        data.put("dataPoints", new ArrayList<>());
        m.put("histogram", data);
        return m;
      });
      @SuppressWarnings("unchecked")
      final var data = (Map<String, Object>) metric.get("histogram");
      @SuppressWarnings("unchecked")
      final var dataPoints = (List<Object>) data.get("dataPoints");
      final var histogram = point.histogram();
      final var dp = new LinkedHashMap<String, Object>();
      dp.put("attributes", attributes(point.attributes()));
      dp.put("startTimeUnixNano", Long.toString(startNanos));
      dp.put("timeUnixNano", Long.toString(nowNanos));
      // uint64 and fixed64 fields are strings in OTLP JSON, like the times.
      dp.put("count", Long.toString(histogram.count()));
      dp.put("sum", histogram.sum());
      dp.put("bucketCounts", histogram.bucketCounts().stream().map(String::valueOf).toList());
      dp.put("explicitBounds", histogram.bounds());
      dataPoints.add(dp);
    }

    final var scope = new LinkedHashMap<String, Object>();
    scope.put("scope", Map.of("name", "io.github.chelin1974.spanhome", "version", version));
    scope.put("metrics", new ArrayList<>(metrics.values()));

    final var resourceMetrics = new LinkedHashMap<String, Object>();
    resourceMetrics.put("resource", Map.of("attributes", attributes(resource)));
    resourceMetrics.put("scopeMetrics", List.of(scope));
    return Map.of("resourceMetrics", List.of(resourceMetrics));
  }

  private static List<Object> attributes(final Map<String, String> values) {
    final var out = new ArrayList<Object>();
    values.forEach((key, value) -> out.add(Map.of("key", key, "value", Map.of("stringValue", value))));
    return out;
  }
}
