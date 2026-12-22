package io.github.chelin1974.spanhome;

import io.github.chelin1974.spanhome.SpanHomeConfig.ConfigException;
import io.github.chelin1974.spanhome.SpanHomeConfig.PanelEntry;
import io.github.chelin1974.spanhome.homekit.AccessoryIds;
import io.github.chelin1974.spanhome.homekit.BackupBattery;
import io.github.chelin1974.spanhome.homekit.CircuitOutlet;
import io.github.chelin1974.spanhome.homekit.FileAuthInfo;
import io.github.chelin1974.spanhome.homekit.MdnsWatchdog;
import io.github.chelin1974.spanhome.homekit.HomeKitNames;
import io.github.chelin1974.spanhome.homekit.HomeKitSessions;
import io.github.chelin1974.spanhome.homekit.LayoutVersion;
import io.github.chelin1974.spanhome.homekit.NetworkAddresses;
import io.github.chelin1974.spanhome.homekit.PowerSensor;
import io.github.chelin1974.spanhome.homekit.TrackedHomekitHttpServer;
import io.github.chelin1974.spanhome.metrics.OtlpExporter;
import io.github.chelin1974.spanhome.web.DashboardModel;
import io.github.chelin1974.spanhome.web.DashboardServer;
import io.github.chelin1974.spanhome.web.PrometheusHistory;
import io.github.chelin1974.spanhome.span.HomieTree;
import io.github.chelin1974.spanhome.span.HomieTree.Device;
import io.github.chelin1974.spanhome.span.PanelCredentials;
import io.github.chelin1974.spanhome.span.SpanPanelConnection;
import io.github.chelin1974.spanhome.span.SpanReadings;
import io.github.hapjava.accessories.HomekitAccessory;
import io.github.hapjava.server.HomekitAccessoryCategories;
import io.github.hapjava.server.impl.HomekitRoot;
import io.github.hapjava.server.impl.HomekitRootFactory;
import javax.jmdns.JmDNS;
import java.io.IOException;
import java.net.InetAddress;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Set;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.concurrent.ScheduledExecutorService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Connects to every configured panel, publishes their circuits and batteries to HomeKit as one
 * bridge, and keeps them live from MQTT.
 */
public final class SpanHomeBridge implements AutoCloseable {

  private static final Logger log = LoggerFactory.getLogger(SpanHomeBridge.class);

  /** HomeKit allows 150 accessories per bridge, the bridge itself included. */
  static final int MAX_ACCESSORIES = 149;

  static final Duration DISCOVERY_TIMEOUT = Duration.ofSeconds(60);

  private final SpanHomeConfig config;
  private final List<SpanPanelConnection> connections = new ArrayList<>();
  private MdnsWatchdog mdnsWatchdog;
  private JmDNS jmdns;
  private volatile Consumer<String> advertisementFailureListener = reason -> {};

  private final ScheduledExecutorService scheduler =
      Executors.newSingleThreadScheduledExecutor(r -> {
        final Thread thread = new Thread(r, "span-home");
        thread.setDaemon(true);
        return thread;
      });
  private final CountDownLatch terminated = new CountDownLatch(1);

  private final HomeKitSessions homekitSessions = new HomeKitSessions();
  private TrackedHomekitHttpServer homekitServer;
  private HomekitRoot bridge;
  private final List<DashboardModel.PanelSource> dashboardPanels = new ArrayList<>();
  private OtlpExporter exporter;
  private DashboardServer dashboard;
  private volatile DashboardModel model;
  private boolean dashboardServedElsewhere;

  static final String VERSION = "1.0.0";

  public SpanHomeBridge(final SpanHomeConfig config) {
    this.config = config;
  }

  /** Connects to every panel, waiting for each to describe its circuits. */
  static List<SpanPanelConnection> connectAll(final SpanHomeConfig config) throws Exception {
    final PanelCredentials credentials = PanelCredentials.load(config.credentialsFile());
    final var connected = new ArrayList<SpanPanelConnection>();
    for (final var entry : config.panels) {
      final var panel =
          credentials.get(entry.serial.trim())
              .orElseThrow(() -> new ConfigException(
                  "panel " + entry.serial + " is not registered yet (" + config.credentialsFile().toAbsolutePath()
                      + (credentials.serials().isEmpty()
                      ? " has no panels"
                      : " has " + String.join(", ", credentials.serials()))
                      + "). Run: java -jar span-home.jar --register --panel " + entry.serial.trim()));
      // A host in the config overrides the one saved at registration (say, a new DHCP lease).
      panel.host = entry.host();

      final var connection = new SpanPanelConnection(panel);
      log.info("connecting to panel {} at {}:{}", panel.serial, panel.host, panel.mqttsPort);
      connection.connect();
      connected.add(connection);
    }
    for (final var connection : connected) {
      if (!connection.awaitDiscovery(DISCOVERY_TIMEOUT)) {
        log.warn(
            "panel {} did not describe every device within {}s; missing {}. Continuing with what arrived.",
            connection.serial(),
            DISCOVERY_TIMEOUT.toSeconds(),
            connection.tree().missingDescriptions());
      }
    }
    return connected;
  }

  public void start() throws Exception {
    logWrittenPaths();
    connections.addAll(connectAll(config));

    final FileAuthInfo authInfo = FileAuthInfo.loadOrCreate(config.statePath());
    final InetAddress address = NetworkAddresses.resolve(config.bindAddress);
    if (address.isLoopbackAddress()) {
      log.warn(
          "advertising HomeKit on {}, a loopback address your iPhone cannot reach. Set \"bindAddress\" to this machine's LAN IP.",
          address.getHostAddress());
    }
    // The bridge creates the JmDNS instance itself rather than letting HAP-Java do it: a
    // delegate - the callback that fires when JmDNS gives up recovering - can only be
    // installed on an instance we hold. The bridge then advertises through it, and the HomeKit
    // server binds to jmdns.getInetAddress(), which is this same address.
    mdnsWatchdog = new MdnsWatchdog(address, this::onAdvertisementDead);
    jmdns = mdnsWatchdog.createJmDns(address);
    mdnsWatchdog.schedule(scheduler, MdnsWatchdog.DEFAULT_PROBE_INTERVAL);
    homekitServer = new TrackedHomekitHttpServer(
        jmdns.getInetAddress(), config.port, Runtime.getRuntime().availableProcessors(), homekitSessions);
    bridge =
        HomekitRootFactory.createBridge(
            homekitServer,
            jmdns,
            authInfo,
            config.bridgeName,
            HomekitAccessoryCategories.BRIDGES,
            "SPAN",
            "SPAN HomeKit Bridge",
            "span-home-bridge",
            "1.0.0",
            "1.0.0");

    final AccessoryIds ids = AccessoryIds.load(config.accessoryIdsFile());
    List<HomekitAccessory> accessories = new ArrayList<>();
    final var takenNames = new ArrayList<String>();

    for (var i = 0; i < connections.size(); i++) {
      final var connection = connections.get(i);
      final var entry = config.panels.get(i);
      accessories.addAll(buildPanel(connection, entry, ids, takenNames));
    }

    if (config.showPanelPower) {
      accessories.addAll(buildPowerSensors(ids, takenNames));
    }

    if (accessories.size() > MAX_ACCESSORIES) {
      log.warn(
          "{} accessories exceed HomeKit's limit of {} per bridge; the last {} are left out. Hide some with hiddenCircuits.",
          accessories.size(), MAX_ACCESSORIES, accessories.size() - MAX_ACCESSORIES);
      accessories = accessories.subList(0, MAX_ACCESSORIES);
    }
    accessories.forEach(bridge::addAccessory);
    ids.save();
    bridge.setConfigurationIndex(LayoutVersion.resolve(config.layoutFile(), accessories));

    bridge.start();
    log.info("HomeKit bridge \"{}\" advertised at {}:{} with {} accessories",
        config.bridgeName, address.getHostAddress(), config.port, accessories.size());

    if (!authInfo.hasUser()) {
      log.info("");
      log.info("  +------------------------------------------+");
      log.info("  |  Add the bridge in the Home app using     |");
      log.info("  |  setup code:  {}                 |", authInfo.getPin());
      log.info("  +------------------------------------------+");
      log.info("");
    } else {
      log.info(
          "already paired with Apple Home, so no setup code is shown. If the bridge is not in the"
              + " Home app, stop it, delete {}, and start it again for a new code.",
          config.statePath().toAbsolutePath());
    }

    startDashboardAndMetrics(address);
  }

  /**
   * Says where every file the bridge writes is going, once, at startup.
   *
   * <p>Four files land somewhere decided by a data directory, three optional per-file
   * overrides and a default. That is enough moving parts that "where is my pairing state?"
   * should be answerable by reading the log rather than by rereading the settings - and in a
   * container, by checking these are on the mounted volume rather than the writable layer.
   */
  private void logWrittenPaths() {
    log.info("writing to {}", config.dataDirectory().toAbsolutePath());
    config.writtenPaths()
        .forEach((what, where) -> log.info("  {}: {}", what, where.toAbsolutePath()));
  }

  /** The Breaker Board page and the OTLP export. Neither can stop HomeKit from running. */
  private void startDashboardAndMetrics(final InetAddress address) {
    model = new DashboardModel(dashboardPanels, config::roomOf);

    config.otlpUri().ifPresentOrElse(
        uri -> {
          exporter = new OtlpExporter(uri, model, homekitSessions, Duration.ofSeconds(config.metricsIntervalSeconds), VERSION);
          exporter.start();
        },
        () -> log.info("metrics export is off; set \"prometheusUrl\" to record history"));

    if (dashboardServedElsewhere || config.dashboardPort <= 0) {
      return;
    }
    final var history = config.prometheusUri().map(PrometheusHistory::new).orElse(null);
    try {
      dashboard = new DashboardServer(config.dashboardPort, model, history, config.dashboardPasscode,
          () -> advertisementFailure().orElse(null));
      dashboard.start();
      log.info("Breaker Board dashboard at http://{}:{}/{}",
          address.getHostAddress(), dashboard.port(),
          dashboard.switchingEnabled() ? "" : " (view-only: set dashboardPasscode to allow switching)");
    } catch (java.io.IOException e) {
      log.warn("could not start the dashboard on port {}: {}. Set dashboardPort to a free port, or 0 to turn it off.",
          config.dashboardPort, e.getMessage());
    }
  }

  private List<HomekitAccessory> buildPanel(
      final SpanPanelConnection connection, final PanelEntry entry, final AccessoryIds ids, final List<String> takenNames) {
    final var tree = connection.tree();
    final var label = entry.label();
    final var outlets = new ConcurrentHashMap<String, CircuitOutlet>();
    final var built = new ArrayList<HomekitAccessory>();
    var switchable = 0;

    // Each unit becomes one outlet: a single circuit, or the legs of a combinedCircuits entry.
    final var units = new ArrayList<List<Device>>();
    final var combined = new LinkedHashMap<String, List<Device>>();
    for (final var circuit : SpanReadings.circuits(tree)) {
      final String name = SpanReadings.name(tree, circuit);
      if (config.isHidden(label, name, circuit.id())) {
        continue;
      }
      final var combinedName = config.combinedNameOf(label, name, circuit.id());
      if (combinedName == null) {
        units.add(List.of(circuit));
      } else {
        combined.computeIfAbsent(combinedName, k -> {
          final var legs = new ArrayList<Device>();
          units.add(legs);
          return legs;
        }).add(circuit);
      }
    }
    combined.forEach((combinedName, legs) -> {
      if (legs.size() < 2) {
        log.warn("combinedCircuits \"{}\" matched only \"{}\" on panel {}; it stays a circuit of its own.",
            combinedName, SpanReadings.name(tree, legs.get(0)), label);
      }
    });

    for (final var unit : units) {
      final var circuit = unit.get(0);
      final String name = SpanReadings.name(tree, circuit);
      final String combinedName = unit.size() > 1 ? config.combinedNameOf(label, name, circuit.id()) : null;
      final var wanted = unit.stream().allMatch(leg -> config.isSwitchable(label, SpanReadings.name(tree, leg), leg.id()));
      final var controllable = unit.stream().allMatch(leg -> SpanReadings.relayControllable(tree, leg));
      // Only worth saying when the circuit was named: under the "*" default, circuits the panel
      // will not switch are expected, and listing them on every start is noise.
      if (wanted && !controllable && config.isNamedInSwitchCircuits(label, name, circuit.id())) {
        log.info("\"{}\" is in switchCircuits, but the panel does not allow switching it; it will be read-only.", name);
      }

      String display = combinedName != null
          ? HomeKitNames.clean(combinedName, name)
          : HomeKitNames.clean(name, "Circuit " + SpanReadings.spaces(tree, circuit.id()));
      if (takenNames.stream().anyMatch(display::equalsIgnoreCase) && config.panels.size() > 1) {
        display = HomeKitNames.clean(label + " " + display, display);
      }
      display = HomeKitNames.unique(display, takenNames);
      takenNames.add(display);

      // A combined circuit keeps its first leg's accessory ID, so Home keeps that accessory's
      // room and scenes; the other legs' accessories go away.
      final List<String> legIds = unit.stream().map(Device::id).toList();
      final var outlet =
          new CircuitOutlet(
              ids.idFor(circuit.id()),
              legIds,
              display,
              tree.rootId(),
              tree,
              wanted && controllable,
              (id, closed) -> connection.set(id, "switch", "relay", closed ? "CLOSED" : "OPEN"),
              scheduler);
      legIds.forEach(id -> outlets.put(id, outlet));
      built.add(outlet);
      if (outlet.isCombined()) {
        log.info("\"{}\" combines {} (spaces {})", display,
            unit.stream().map(leg -> "\"" + SpanReadings.name(tree, leg) + "\"").collect(java.util.stream.Collectors.joining(" and ")),
            unit.stream().map(leg -> SpanReadings.spaces(tree, leg.id())).collect(java.util.stream.Collectors.joining(", ")));
      }

      // Its own accessory, so the Home app gives the reading a tile of its own next to the
      // switch. As a second service on the outlet, Home would fold it into the switch's tile.
      if (config.showWattsInHome) {
        final String powerName = HomeKitNames.unique(HomeKitNames.clean(display + " Power", display), takenNames);
        takenNames.add(powerName);
        built.add(new PowerSensor(
            ids.idFor("power:" + circuit.id()), powerName, circuit.id() + "-power",
            outlet::watts, scheduler));
      }
      if (outlet.isSwitchable()) {
        switchable++;
      }
    }

    BackupBattery battery = null;
    if (config.showBattery == null || config.showBattery) {
      final var bess = SpanReadings.battery(tree).orElse(null);
      if (bess != null) {
        final String name = HomeKitNames.unique(HomeKitNames.clean(label + " Grid", "Grid"), takenNames);
        takenNames.add(name);
        battery = new BackupBattery(ids.idFor(bess.id()), name, tree, bess.id());
        built.add(battery);
      } else {
        log.info("panel {} has no battery commissioned; no backup accessory.", label);
      }
    }

    final var hiddenIds = new HashSet<String>();
    for (final var circuit : SpanReadings.circuits(tree)) {
      if (config.isHidden(label, SpanReadings.name(tree, circuit), circuit.id())) {
        hiddenIds.add(circuit.id());
      }
    }
    dashboardPanels.add(new DashboardModel.PanelSource(label, tree, outlets, hiddenIds, connection::isConnected));

    final var finalBattery = battery;
    tree.addListener((deviceId, node, property, value) -> {
      final var outlet = outlets.get(deviceId);
      if (outlet != null) {
        outlet.propertyChanged(node, property);
      }
      if (finalBattery != null) {
        finalBattery.propertyChanged(deviceId, node, property);
      }
    });

    log.info("panel {}: {} circuits ({} switchable){}",
        label, units.size(), switchable, battery == null ? "" : ", plus battery backup");
    return built;
  }

  /**
   * One power sensor per panel, plus a house total when there is more than one panel.
   *
   * <p>Totals are sums of circuit draw (see {@link SpanReadings#panelConsumptionWatts}), so the
   * panel and house figures always agree with the per-circuit readings.
   */
  private List<HomekitAccessory> buildPowerSensors(final AccessoryIds ids, final List<String> takenNames) {
    final var sensors = new ArrayList<HomekitAccessory>();
    for (var i = 0; i < connections.size(); i++) {
      final var tree = connections.get(i).tree();
      final String name = HomeKitNames.unique(HomeKitNames.clean(config.panels.get(i).label() + " Power", "Panel Power"), takenNames);
      takenNames.add(name);
      sensors.add(new PowerSensor(
          ids.idFor("power:" + tree.rootId()), name, tree.rootId() + "-power",
          () -> SpanReadings.panelConsumptionWatts(tree), scheduler));
    }
    if (connections.size() > 1) {
      final String name = HomeKitNames.unique("House Power", takenNames);
      takenNames.add(name);
      final List<HomieTree> trees = connections.stream().map(SpanPanelConnection::tree).toList();
      sensors.add(new PowerSensor(
          ids.idFor("power:house"), name, "house-power",
          () -> trees.stream().mapToDouble(SpanReadings::panelConsumptionWatts).sum(), scheduler));
    }
    return sensors;
  }

  public void awaitTermination() throws InterruptedException {
    terminated.await();
  }

  @Override
  public void close() {
    if (dashboard != null) {
      dashboard.close();
    }
    if (exporter != null) {
      exporter.close();
    }
    if (mdnsWatchdog != null) {
      mdnsWatchdog.stop();
    }
    scheduler.shutdownNow();
    if (bridge != null) {
      bridge.stop();
    }
    if (homekitServer != null) {
      homekitServer.stop();
    }
    connections.forEach(SpanPanelConnection::close);
    if (jmdns != null) {
      try {
        // Ours to close, since start() created it.
        jmdns.close();
      } catch (IOException e) {
        log.debug("could not close JmDNS cleanly: {}", e.getMessage());
      }
    }
    terminated.countDown();
  }

  /**
   * Why Apple Home can no longer reach this bridge, or empty while it still can.
   *
   * <p>Separate from whether the bridge is running, on purpose. A bridge whose mDNS
   * responder has died is still running - still reading the panels, still serving the
   * dashboard - and still completely invisible to HomeKit. Treating those as one thing is
   * what lets the failure go unnoticed.
   */
  public Optional<String> advertisementFailure() {
    return mdnsWatchdog == null ? Optional.empty() : mdnsWatchdog.deadReason();
  }

  /**
   * Stops the bridge starting its own HTTP server for the dashboard.
   *
   * <p>For the Spring Boot flavour, which serves the same page and the same routes through
   * Tomcat. Only one of the two may bind the dashboard port, and Spring is already listening on
   * it by the time the bridge starts, so this is how the bridge stands down. Must be called
   * before {@link #start()}.
   */
  public void dashboardServedElsewhere() {
    this.dashboardServedElsewhere = true;
  }

  /**
   * What the Breaker Board page reads, once the panels have been discovered.
   *
   * <p>Empty until {@link #start()} has built it. The CLI flavour never needs this - the
   * bridge serves the page itself on {@code dashboardPort} - but the Spring Boot flavour
   * serves the same data through its own controllers, with {@code dashboardPort} set to 0 so
   * only one of the two binds a port.
   */
  public Optional<DashboardModel> model() {
    return Optional.ofNullable(model);
  }

  /**
   * Called once if the HomeKit advertisement dies.
   *
   * <p>The bridge keeps serving either way, so the dashboard can still show the reason; it
   * is for the caller to decide what to do. Main exits non-zero so the service manager
   * restarts a process that cannot recover on its own.
   */
  public void onAdvertisementFailure(final Consumer<String> listener) {
    this.advertisementFailureListener = listener == null ? reason -> {} : listener;
  }

  private void onAdvertisementDead(final String reason) {
    try {
      advertisementFailureListener.accept(reason);
    } catch (RuntimeException e) {
      log.warn("the advertisement-failure listener failed: {}", e.getMessage());
    }
  }
}
