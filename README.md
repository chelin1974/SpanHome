# SpanHome

Puts SPAN smart panels into Apple Home: every circuit as an outlet you can see and (if you
allow it) switch, live power readings, and battery backup with a grid-outage sensor. It also
serves **Breaker Board**, a live dashboard of every breaker for any phone or computer on your
Wi-Fi, and can record everything in Prometheus for history and Grafana.

<p align="center">
  <img src="docs/images/breaker-board.png" width="760" alt="Breaker Board: house, panel and battery totals, then every circuit from both panels sorted by how much it is drawing, each with a 24-hour graph and a switch">
</p>

```
SPAN Panel  →  local SPAN API (MQTT over TLS)  →  this bridge  →  Apple Home / Siri
                                                       ├──────→  Breaker Board (browser)
                                                       └──────→  Prometheus → Grafana
```

No cloud. The bridge talks to each panel on your home network through
[SPAN API](https://github.com/spanio/SPAN-API-Client-Docs), the official local interface SPAN
released in 2026, and speaks the HomeKit Accessory Protocol directly via
[HAP-Java](https://github.com/hap-java/HAP-Java). Changes show up in seconds, not minutes.
Several panels share one bridge.

**Contents:** [What shows up in Home](#what-shows-up-in-home) ·
[Requirements](#requirements) · [Getting started](#getting-started) ·
[Running it as a service](#running-it-as-a-service) ·
[Breaker Board dashboard](#breaker-board-dashboard) ·
[History with Prometheus](#history-with-prometheus-opentelemetry) ·
[Configuration](#configuration) · [Files to keep](#files-to-keep) ·
[Troubleshooting](#troubleshooting)

## What shows up in Home

| In Home | What it is | From the panel |
| --- | --- | --- |
| An **outlet** per circuit | On = relay closed (powered). "In use" = drawing ≥ 5 W. | `switch/relay`, `meter/active-power` |
| **Watts** per circuit, in the Home app | A "<circuit> Power" tile next to each switch, reading in "lux": 1,450 W shows as 1450 lux (see below) | `meter/active-power` |
| **Panel and house power** | A "Main Power" and "Second Power" sensor per panel, plus "House Power" for all panels together, also in "lux" | sum of circuit draw |
| **Watts, kWh, volts, amps**, properly labelled | In the free **Eve** app | `meter/*`, panel voltage |
| A **"Grid"** contact sensor per panel with a battery | *Closed* on grid, *open* during an outage, so you can build "when the power goes out" automations | MID `grid/islanding-state` |
| **Battery level** on that accessory | Charge %, charging state, low-battery alert below 20 % | BESS `soc/soc`, `power-flows/battery` |

### Why watts show as "lux"

Apple Home has no characteristic for power, so it cannot show watts anywhere. The common
workaround, used here, is a light sensor whose reading is the wattage: Home shows the number
with a "lux" label. It also works in automations ("when Pool Power rises above 1000").

Each circuit's reading is its own accessory, "<circuit> Power", so it gets a tile of its own
next to the circuit's switch. (A reading attached to the switch's accessory would be folded into
the switch's tile.) New power tiles land in your default room; move them once. Turn all of this
off with `"showWattsInHome": false` and `"showPanelPower": false`, and use the Eve app instead.
With both on, a bridge carries about two accessories per circuit, well inside HomeKit's limit
of 149.

### Switching circuits

Every circuit the panel allows switching can be switched from Home. Turning one off cuts its
power, so list any that Home must never touch in `readOnlyCircuits`:

```json
"readOnlyCircuits": ["Furnace", "Main: Sub Zero"]
```

Those still show their state and power, and snap back if tapped. To go the other way and allow
only a few, set `switchCircuits` to just those, e.g. `["Pool", "Barn"]`.

Match by circuit name, `"Panel: Circuit"` for one panel's circuit, or the circuit's ID;
`switchCircuits` also takes `"*"` (the default). Circuits the panel itself won't switch (the
commissioned solar and battery circuits, for instance) are always read-only.

## Requirements

- **SPAN firmware with SPAN API.** Built against `spanos3/r202633` (the parent/child data
  model). The SPAN API beta started on the MAIN 32. `--list` prints each panel's model and
  firmware.
- **Java 27** to run the bridge: `brew install openjdk@27` on a Mac,
  `sudo apt install openjdk-27-jre-headless` on Debian or Ubuntu. Maven to build
  (`brew install maven`, `sudo apt install maven`), or Docker instead. The build targets 27,
  so an older JDK will not compile it; note that 27 is a six-month release rather than an
  LTS, superseded by 28 in March 2027.
- **Docker** (optional) for Prometheus, Grafana and the build. The bridge itself runs outside
  Docker: on a Mac, Docker Desktop's VM doesn't pass the Bonjour traffic HomeKit and the
  panels' `.local` names depend on.
- **A machine that stays on**, on the same network as the panels and your Home hub (Apple TV
  or HomePod). HomeKit finds the bridge over Bonjour, so no guest Wi-Fi or VLAN between them.

## Getting started

**1. Build.** From the repo folder:

```bash
mvn package
```

Or, without Maven installed, in Docker:

```bash
docker compose run --rm build
```

Either way you get two jars:

| Jar | What it is |
| --- | --- |
| `cli/target/span-home.jar` (~18 MB) | the plain runnable jar: HomeKit, the Breaker Board dashboard on its own small HTTP server, no Spring Boot. This is what launchd and systemd run. |
| `web/target/span-home-web.jar` (~29 MB) | the same bridge inside Spring Boot: the dashboard served by Tomcat, a REST API, and actuator health with liveness and readiness groups. This is what the container runs. |

Both read the same `span-home.config.json` and write the same files, so you can swap between
them - but run only one at a time, since they would both advertise the same HomeKit bridge and
both write the same pairing state.

**2. Configure.** Copy the example and set your panel serials (shown in the SPAN Home app):

```bash
cp span-home.config.example.json span-home.config.json
```

Each panel is reached at `span-<serial>.local`. If `.local` names don't resolve on your
network, add `"host": "192.168.x.x"` to that panel. Give panels a static DHCP lease: the panel
re-issues its TLS certificate whenever its IP changes.

**3. Register with each panel.** This pairs the bridge with the panel's SPAN API and saves
the broker credentials to `span-home.credentials.json` (owner-only).

```bash
java -jar cli/target/span-home.jar --register
```

For each panel, it waits while you **open the panel door and press the door switch twice
more** (opening it counts as the first press); the breaker LEDs flash to confirm. Or skip the
door with the passphrase from the SPAN Home app; you'll be prompted for it:

```bash
java -jar cli/target/span-home.jar --register --passphrase
```

Use `--panel <serial>` to register just one.

**4. Look before you switch anything on.**

```bash
java -jar cli/target/span-home.jar --list
```

```
Panel Main (nj-2410-00h2v) MAIN_32, firmware spanos3/r202633/04, 121 V
  Spaces  Circuit                         Watts   Relay  In Home as
  3       Kitchen Fridge                    142  CLOSED  read-only (panel will not switch it)
  17,19   Hot Tub                          1451  CLOSED  SWITCHABLE
  Battery: 76%, discharging, on grid, ~10h12m backup
```

Use the names exactly as listed in `readOnlyCircuits`, `switchCircuits`, `hiddenCircuits`,
`combinedCircuits` and `rooms`.

**5. Start it and pair.**

```bash
java -jar cli/target/span-home.jar
```

It runs in that terminal until you press **Ctrl+C**. The log prints the address the bridge is
advertised on, the Breaker Board address, and a setup code. In the Home app:
**+ → Add Accessory → More options… → SPAN**, enter the code, and accept the "uncertified
accessory" warning.

**6. History (optional).** To keep history for the dashboard's graphs and Grafana, start
Prometheus and point the bridge at it, as described in
[History with Prometheus](#history-with-prometheus-opentelemetry).

Once it works, stop it with Ctrl+C and set it up as a service, below, so it keeps running
without a terminal.

## Running it as a service

Run it as a service so it starts on its own after a reboot and restarts if it crashes. Stop any
copy running in a terminal first: two can't share the HomeKit port. The pairing travels with
the files, so you don't need to pair again.

### macOS (launchd)

On a Mac the bridge runs as a launchd agent: it starts when you log in and is restarted if it
stops.

**1. Create the agent.** From the repo folder, after `mvn package`, paste this whole block.
It records where your Java and the repo are, and writes the agent definition:

```bash
JAVA="$(which java)"
DIR="$(pwd)"
cat > ~/Library/LaunchAgents/io.github.chelin1974.spanhome.plist <<EOF
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
  <key>Label</key><string>io.github.chelin1974.spanhome</string>
  <key>ProgramArguments</key>
  <array>
    <string>$JAVA</string>
    <string>-jar</string>
    <string>$DIR/cli/target/span-home.jar</string>
    <string>--config</string>
    <string>$DIR/span-home.config.json</string>
  </array>
  <key>WorkingDirectory</key><string>$DIR</string>
  <key>RunAtLoad</key><true/>
  <key>KeepAlive</key><true/>
  <key>StandardOutPath</key><string>$HOME/Library/Logs/span-home.log</string>
  <key>StandardErrorPath</key><string>$HOME/Library/Logs/span-home.log</string>
</dict>
</plist>
EOF
```

**2. Start it.**

```bash
launchctl bootstrap gui/$(id -u) ~/Library/LaunchAgents/io.github.chelin1974.spanhome.plist
```

**3. Check the log.** The setup code (if not paired yet) and the Breaker Board address are in it:

```bash
tail -f ~/Library/Logs/span-home.log
```

Press Ctrl+C to stop watching; the agent keeps running.

| To | Run |
| --- | --- |
| Restart (after a config change or `mvn package`) | `launchctl kickstart -k gui/$(id -u)/io.github.chelin1974.spanhome` |
| Stop and remove | `launchctl bootout gui/$(id -u)/io.github.chelin1974.spanhome` |
| Check it's running | `launchctl print gui/$(id -u)/io.github.chelin1974.spanhome \| grep state` |
| Read the log | `tail -50 ~/Library/Logs/span-home.log` |

The agent runs only while you're logged in and the Mac is awake. A sleeping laptop, lid
closed included, takes the accessories to "No Response" until it wakes. For an always-on
setup, use a Mac mini set to never sleep, or a Linux box.

**Prometheus and Grafana** come back on their own after a restart once Docker Desktop is
running: in Docker Desktop, **Settings → General → Start Docker Desktop when you sign in**.

### Linux (systemd)

On Linux the bridge runs as a systemd service under its own user, from `/opt/span-home`.
`span-home.service` in this repo is the unit file.

**1. Install Java 27**, e.g. on Debian or Ubuntu:

```bash
sudo apt install openjdk-27-jre-headless
```

**2. Create a user and a folder for it, and copy in the jar, your config and the panel
credentials** from [Getting started](#getting-started). If the bridge was already paired on
another machine, copy its `span-home.state.json` and `span-home.accessories.json` too, so you
don't have to pair again and your rooms and automations are kept.

```bash
sudo useradd --system --home-dir /opt/span-home --shell /usr/sbin/nologin span-home
sudo mkdir -p /opt/span-home
sudo cp cli/target/span-home.jar span-home.config.json span-home.credentials.json /opt/span-home/
sudo cp span-home.state.json span-home.accessories.json /opt/span-home/ 2>/dev/null || true
sudo chown -R span-home: /opt/span-home
sudo chmod 700 /opt/span-home
```

**3. Install and start the service.**

```bash
sudo cp span-home.service /etc/systemd/system/
sudo systemctl daemon-reload
sudo systemctl enable --now span-home
```

**4. Check the log.** The setup code (if not paired yet) and the Breaker Board address are in it:

```bash
journalctl -u span-home -f
```

| To | Run |
| --- | --- |
| Restart (after a config change) | `sudo systemctl restart span-home` |
| Stop / start | `sudo systemctl stop span-home` / `sudo systemctl start span-home` |
| Check it's running | `systemctl status span-home` |
| Read the log | `journalctl -u span-home -n 100` |
| Stop it starting at boot | `sudo systemctl disable span-home` |

**Firewall.** If the machine runs one, open HomeKit's port, Bonjour and the dashboard:

```bash
sudo ufw allow 51828/tcp   # HomeKit (the "port" setting)
sudo ufw allow 5353/udp    # Bonjour, so the Home app can find the bridge
sudo ufw allow 8089/tcp    # Breaker Board (the "dashboardPort" setting)
```

**Prometheus and Grafana** restart on their own with Docker (`restart: unless-stopped` in
`docker-compose.yml`) as long as Docker starts at boot: `sudo systemctl enable docker`.

### Updating

```bash
git pull
mvn package
```

Then restart it: on a Mac, `launchctl kickstart -k gui/$(id -u)/io.github.chelin1974.spanhome`;
on Linux, copy the new jar over and restart:

```bash
sudo cp cli/target/span-home.jar /opt/span-home/
sudo systemctl restart span-home
```

## Docker and Kubernetes

A `Dockerfile` builds the bridge, `docker-compose.yml` can run it alongside its own
Prometheus and Grafana, and `deploy/k8s/` holds Kubernetes manifests. Images are published to
`ghcr.io/chelin1974/span-home` by `.github/workflows/image.yml` for amd64 and arm64.

```bash
mkdir -p data                                                    # config, credentials and state together
cp -n span-home.config.example.json data/span-home.config.json   # then edit it
docker compose --profile bridge up -d                            # the bridge in a container
kubectl apply -k deploy/k8s                                      # then the Secret - see deploy/k8s/README.md
```

`--profile bridge` is not optional. Plain `docker compose up -d` starts Prometheus and nothing
else, on purpose - see [the pairing state is shared with the host](#the-pairing-state-is-shared-with-the-host)
for why. `docker compose config --services` lists what a given invocation would really start,
which is the quickest way to tell the two apart.

Register with your panels before that first containerised start. Without
`data/span-home.credentials.json` the bridge still comes up and serves the dashboard, but logs
`panel ... is not registered yet` and retries every 60 seconds forever - and `--register` wants
three door-switch presses or the app passphrase, which cannot be done from inside a container.

### The pairing state is shared with the host

`docker-compose.yml` bind-mounts `./data` at `/data`. Everything the bridge writes - pairing
state, the panel credentials earned at registration, accessory IDs, the layout number - is
resolved relative to the config file, so the config lives in `./data` alongside them, and all
of it is ordinary files you can see, back up and reuse.

That means a container and a run outside Docker can share one pairing, but only if both use
the same directory. **If you paired outside Docker and the container asks you to pair again**,
the two are reading different files - move yours in:

```bash
mkdir -p data
mv span-home.config.json span-home.credentials.json span-home.state.json data/
mv span-home.accessories.json span-home.layout.json data/   # if they exist
```

and point the native run at the same copy from then on:

```bash
java -jar cli/target/span-home.jar --config ./data/span-home.config.json
```

Only ever run **one** of them at a time. Two bridges sharing these files both advertise the
same HomeKit identity and both write the same state, which shows up as accessories flapping
to "No Response" - and is why the bridge sits behind a `bridge` compose profile rather than
starting with `docker compose up`.

Register with the panels before the first containerised start, since `--register` needs three
door-switch presses or the app passphrase and cannot be done from inside a pod:

```bash
java -jar cli/target/span-home.jar --config ./data/span-home.config.json --register
```

On a Linux host the container runs as UID 10001 and `./data` has to be writable by it, or the
bridge reports `Permission denied` on that path:

```bash
mkdir -p data && sudo chown 10001:10001 data
```

Docker Desktop on a Mac maps ownership for you, so this is not needed there.

**This bridge needs the local network for two reasons, and a container on a bridge or overlay
network has neither.** HomeKit discovery is mDNS multicast to `224.0.0.251:5353` on the local
link, and the bridge speaks MQTT directly to your panels. So it runs on the host's network —
`network_mode: host` under Docker, `hostNetwork: true` in Kubernetes. That in turn means:

- The container's ports are the host's ports: `8089` for the dashboard, `51828` for HomeKit.
  (The DaikinHome bridge uses 8080/51826 and CellGateHome 8090/51829, so all three can share
  a node.)
- In Kubernetes the pod must be pinned to a node on the same LAN as your panels, your Apple
  TV and your HomePod, which is what the `homekit=true` `nodeSelector` is for. **A cloud
  cluster cannot host this at all.**
- Docker Desktop on macOS and Windows does not give a container the real LAN, so host
  networking does not help there. Run the bridge outside Docker on those, and use
  `docker-compose.yml` for Prometheus and Grafana only — which is why the bridge sits behind
  a `bridge` profile and `docker compose up -d` still means "Prometheus only".

Three more things specific to this bridge:

- **Register with your panels first, outside the cluster.** `--register` wants three door
  presses or the app passphrase, which you cannot do from inside a pod. Register once, then
  load the resulting `span-home.credentials.json` with `deploy/k8s/create-secret.sh`.
- **Everything the bridge writes lives next to its config file** — pairing state, the panel
  credentials, accessory IDs, the layout number — and one of those has no path override at
  all. So in the cluster the config is copied onto the data volume and read from there, which
  is what the init container in `deployment.yaml` does.
- **One replica, `strategy: Recreate`.** Two copies would fight over the HomeKit port, the
  state files and the panels' MQTT sessions.

`deploy/k8s/README.md` has the full walkthrough. One failure gets special handling: JmDNS, the
mDNS responder HomeKit depends on, can die under a running bridge and never come back,
leaving it invisible to Apple Home while the dashboard keeps serving. The bridge now watches
for that and turns `GET /healthz` into a 503 with the reason, then exits 70 so a supervisor
restarts it.

## Breaker Board dashboard

The bridge serves a dashboard on your home network: live watts for every breaker, panel and
house totals, the battery, a 24-hour graph behind each breaker, and switching.

Open `http://<this-machine>.local:8089` from any phone or computer on your Wi-Fi; the exact
address is in the startup log (`Breaker Board dashboard at http://…`). In Safari on iPhone,
**Share → Add to Home Screen** makes it open like an app.

- **All circuits** shows every circuit from all panels in one list, sorted by **usage**
  (biggest draw first), **name**, or **room**. Rooms come from `rooms` in the config: the Home
  app doesn't share its rooms with accessories, so the bridge can't read them from there.
- **As wired** draws each panel the way it is wired: odd spaces on the left, even on the right,
  two-pole breakers spanning two rows.
- **Tap a circuit** for its details: the last 24 hours against its 30-day average for each time
  of day, its peaks, average draw, hours running, energy used, and the hours it's busiest.
  These need [Prometheus](#history-with-prometheus-opentelemetry). **Tap its switch** to turn it
  on or off.

<p align="center">
  <img src="docs/images/circuit-detail.png" width="430" alt="A circuit's details: the last 24 hours drawn over its 30-day average, peaks, average draw, hours running, energy, and a bar per hour of the day showing when it is busiest">
  &nbsp;
  <img src="docs/images/breaker-board-phone.png" width="260" alt="Breaker Board on an iPhone in dark mode, with circuits grouped by room">
</p>

<p align="center">
  <img src="docs/images/as-wired.png" width="640" alt="The As wired view: a panel drawn as it is wired, with a graph and switch on each breaker">
</p>

<sub>Screenshots use sample data.</sub>

- **Switching** needs the household passcode you set as `dashboardPasscode`. Each device asks
  once and remembers it. Without a passcode the dashboard is view-only. Five wrong passcodes lock
  that device out for five minutes. Switching goes through the same path as HomeKit, so
  `readOnlyCircuits` and the panel's own locks apply, and the Home app updates too.
- **Turning a circuit off takes two taps**, because it cuts the power at the breaker.
- **Home network only.** The dashboard answers private, link-local and loopback addresses and
  refuses everything else, even if a router forwards the port by mistake. It has no HTTPS: use
  it on networks you trust.
- `"dashboardPort": 0` turns it off.

## History with Prometheus (OpenTelemetry)

The bridge doesn't keep history itself. It publishes its readings as OpenTelemetry metrics over
OTLP/HTTP, and Prometheus 3 stores them. The dashboard's 24-hour graphs read them back with
PromQL, and you can use the same data in Grafana, alerts, or anything else that speaks PromQL.

**1. Run Prometheus 3 with its OTLP receiver.** From the repo folder, with Docker:

```bash
docker compose up -d                      # Prometheus on http://localhost:9090
docker compose --profile grafana up -d    # also Grafana on http://localhost:3000 (admin / admin)
```

`docker-compose.yml` runs Prometheus 3.5 with the OTLP receiver on, 400 days of retention, and
`prometheus.yml` from this repo (no scraping, OTLP settings, an out-of-order window). Data lives
in a Docker volume, so it survives restarts and upgrades; containers come back on their own
after a reboot once Docker Desktop starts. Prometheus listens on this machine only.

**Grafana** (http://localhost:3000, sign in as admin / admin the first time) comes with
Prometheus as its data source and two dashboards, under **Dashboards**:

- **SPAN Home** (`grafana/dashboards/span-home.json`): house, panel, battery and grid right now;
  house and panel power over time; the circuits you pick, stacked; what's drawing now; the
  biggest energy users and kWh per day; today against the same time a week ago; battery charge
  and power, panel voltage and grid outages. Energy comes from each circuit's energy counter
  where the panel reports one, and otherwise from its watts.

This stack is SpanHome's own: its own `prometheus.yml`, its own Grafana provisioning, and only
its own dashboard. The DaikinHome and CellGateHome bridges each ship theirs in their own
repository, so any one of the three runs with or without the others and each Grafana shows one
bridge. CellGateHome's stack uses its own ports and can run alongside this one; DaikinHome's
serves the same pair as this one, so run only one of those two and point both bridges at it:

| Bridge | Prometheus | Grafana |
| --- | --- | --- |
| SpanHome | 9090 | 3000 |
| DaikinHome | 9090 | 3000 |
| CellGateHome | 9092 | 3002 |

Pick panels, circuits or thermostats at the top of each, and the time range at the top right.
Changes you save in Grafana last until this repo's copy of that dashboard changes; to keep one
for good, export the dashboard's JSON over its file in `grafana/dashboards`.

`docker compose down` stops them and keeps the data; `docker compose down -v` deletes it.
Without Docker, `brew install prometheus` and run it with the same flags as the compose file.

**2. Point the bridge at it** in `span-home.config.json`, and restart the bridge:

```json
"prometheusUrl": "http://localhost:9090"
```

The bridge then pushes every 15 seconds to `<prometheusUrl>/api/v1/otlp/v1/metrics`. To send
somewhere else, such as an OpenTelemetry Collector, set `otlpEndpoint` to its OTLP/HTTP metrics
URL; the dashboard still reads history from `prometheusUrl`. If Prometheus is down, the bridge
logs it once and keeps working, and the graphs show a gap for that time.

**What Prometheus receives.** OTLP names are translated: dots become underscores and the unit
becomes a suffix.

| In Prometheus | What it is | Labels |
| --- | --- | --- |
| `span_circuit_power_watts` | Watts the circuit is drawing | `panel`, `circuit`, `circuit_id`, `circuit_spaces` |
| `span_circuit_relay` | 1 = on, 0 = off | same |
| `span_circuit_energy_joules_total` | Lifetime energy drawn, in joules (counter; ÷ 3,600,000 for kWh) | same |
| `span_panel_power_watts` | Sum of the panel's circuits | `panel`, `panel_serial` |
| `span_panel_voltage_volts` | Average of the two legs | `panel`, `panel_serial` |
| `span_house_power_watts` | Sum of every panel | |
| `span_battery_charge_percent` | Battery state of charge | `panel` |
| `span_battery_power_watts` | Battery power, + while charging | `panel` |
| `span_grid_connected` | 1 on grid, 0 during an outage | `panel` |
| `span_homekit_connections` | Open HomeKit connections | `homekit_verified` (`true` once pair-verify is done) |
| `span_homekit_connections_closed_total` | HomeKit connections closed (counter) | `homekit_verified` |
| `span_homekit_requests_total` | HomeKit requests answered (counter) | `homekit_route`, `homekit_outcome` |
| `span_homekit_request_duration_seconds` | Time to answer a HomeKit request (histogram) | `homekit_route` |
| `span_homekit_events_total` | Change notifications offered to controllers (counter) | `homekit_delivered` |

The `span_homekit_*` series describe the bridge itself, so they keep coming while a panel is
offline. The Grafana dashboard has a **HomeKit** row built from them.

Some queries to start with:

```promql
topk(5, avg_over_time(span_circuit_power_watts[1h]))      # biggest loads, last hour
sum(increase(span_circuit_energy_joules_total[24h])) / 3.6e6     # kWh used in the last day
min_over_time(span_grid_connected[7d]) == 0               # any outage this week
max_over_time(span_homekit_connections{homekit_verified="true"}[30m]) == 0   # no hub connected for 30 min
```

## Configuration

`span-home.config.json`, next to the jar or passed with `--config`. Restart the bridge after
changing it.

| Setting | Default | Notes |
| --- | --- | --- |
| `panels[].serial` | — | Required. |
| `panels[].host` | `span-<serial>.local` | An IP works too. |
| `panels[].name` | the serial | Short label, used for `"Panel: Circuit"` matching and to tell same-named circuits apart. |
| `switchCircuits` | `["*"]` (all) | Circuits Home may switch. See above. |
| `readOnlyCircuits` | none | Circuits Home must never switch. Overrides `switchCircuits`. No `"*"`. |
| `hiddenCircuits` | none | Circuits left out of Home. No `"*"` here. |
| `combinedCircuits` | none | Circuits that feed one load, shown and switched as one: `{"Garage": ["Second: Garage", "Second: Garage 2"]}`. See below. |
| `rooms` | none | Room name to its circuits, for the dashboard's room sort, e.g. `{"Kitchen": ["Oven", "Dishwasher"]}`. Matched like the lists above. |
| `showBattery` | `true` | Publish the Grid/battery accessory when a battery is commissioned. |
| `showWattsInHome` | `true` | A "<circuit> Power" tile for each circuit, so Home shows its draw. |
| `showPanelPower` | `true` | Per-panel and whole-house power sensors. |
| `bridgeName` | `SPAN` | Shown while pairing. |
| `port` | `51828` | HomeKit port. Different from the DaikinHome and CellGateHome bridges', so all three can run on one machine. |
| `bindAddress` | chosen automatically | LAN IP to advertise on. Set it if the Home app can't find the bridge. |
| `dashboardPort` | `8089` | Breaker Board dashboard port. `0` turns it off. |
| `dashboardPasscode` | none | Household passcode for switching from the dashboard. Without it the dashboard is view-only. |
| `prometheusUrl` | none | Prometheus 3 base URL. Turns on metrics export and the dashboard's 24 h graphs. |
| `otlpEndpoint` | `<prometheusUrl>/api/v1/otlp/v1/metrics` | Where OTLP metrics go, if not straight to Prometheus. |
| `metricsIntervalSeconds` | `15` | Seconds between metric pushes. |
| `storagePath`, `credentialsPath`, `accessoryIdsPath` | next to the config | See below. |

**Combined circuits.** A 240 V load wired through two single-pole breakers shows up as two
circuits, because that's how the panel reports it. `combinedCircuits` makes it one: one outlet
and one Power tile in Home, one breaker on the dashboard. Its watts are the sum of its legs, it's
on while any leg is on, and switching it switches every leg. If a leg can't be switched, the
bridge switches the others back, so the load is never left on one leg. It's switchable only if
every leg is. In Home it keeps the first leg's accessory, with its room and scenes; the other
legs' accessories go away. Prometheus still records each leg on its own.

In all of these lists a name ending in `*` matches every circuit whose name starts with the rest,
which helps with long names: `"Master bed*"`, or `"Second: Lights*"` for one panel only.

## Troubleshooting

| Symptom | Try |
| --- | --- |
| The Home app doesn't find the bridge | Same network as your iPhone and Home hub, no guest Wi-Fi or VLAN in between. Check the advertised address in the log is your LAN IP; if not, set `bindAddress`. On Linux, open the firewall ports above. |
| No setup code in the log | The bridge is already paired. To pair again, remove it in the Home app, stop the bridge, delete `span-home.state.json`, and start it. |
| "panel … is not registered yet" | Run `--register` for that panel. |
| Accessories show "No Response" | The bridge isn't running, or the machine is asleep. Check the log. If every accessory on the bridge went at once, look for `HomeKit advertisement is dead`: the bridge checks every minute that it still answers Bonjour queries for itself, and after three failures in a row it exits with status 70 so systemd, launchd, Docker or Kubernetes starts it afresh. If the bridge is discoverable and `/healthz` is OK, look at the HomeKit connection lines instead (`HomeKit connection opened`, `completed pair-verify`, `closed after`). Hubs that connect and close without completing pair-verify are being rejected; no lines at all means nothing is reaching the bridge. The Grafana **HomeKit** row shows the same thing over time. Save the log *before* restarting; in the image it is also kept in `/data/logs`. |
| Breaker Board graphs are empty | Set `prometheusUrl` and check Prometheus is running: `curl -s localhost:9090/-/ready`. Graphs fill in as history is recorded. |
| Grafana panels say "No data" | Check Prometheus has the data: `curl -s 'localhost:9090/api/v1/query?query=span_house_power_watts'`. Restart Grafana with `docker compose --profile grafana restart grafana`. |

## Files to keep

| File | Holds | If lost |
| --- | --- | --- |
| `span-home.state.json` | HomeKit pairing | Every accessory goes "No Response"; remove and re-add the bridge. |
| `span-home.accessories.json` | A stable HomeKit ID per circuit | Rooms, names and automations are reset. |
| `span-home.credentials.json` | Each panel's broker password and CA | Run `--register` again. |
| `span-home.layout.json` | HomeKit's configuration number, raised when accessories change so iOS reloads them | Nothing: it is rebuilt on the next start. |
| `logs/span-home.log` | The log as JSON lines, rolled at 10 MB and capped at 100 MB (container image only; set by `SPAN_LOG_FILE`) | Nothing, except the history of what happened before the last restart. |

All of these are in `.gitignore`. The credentials file controls every breaker in the house:
keep it owner-only.

## How it works

- **Discovery.** The panel publishes a Homie 5 device tree: the panel, then each circuit,
  lugs and battery as children, and the battery's MID as a grandchild. The bridge subscribes to
  `ebus/5/#`, waits until every device has described itself, then publishes accessories.
  Devices are identified by their `type`, never by parsing IDs.
- **Security.** At registration the bridge downloads the panel's self-signed CA and pins it.
  The passphrase is sent over HTTPS verified against that CA, and every MQTT connection is TLS
  with hostname verification against it. A different device answering on the panel's address
  is refused.
- **Switching** publishes `OPEN`/`CLOSED` to `ebus/5/<circuit>/switch/relay/set`. Home shows the
  new state at once; the panel's own report then takes over.
- **Sign conventions.** A circuit's `active-power` is negative while it consumes, so the bridge
  shows `-active-power` as consumption, and a circuit backfeeding solar shows 0 W. Charging
  state comes from the panel's `power-flows/battery` (positive = charging), because the BESS
  `meter/active-power` sign flipped in firmware r202639.
- **Reconnects** are automatic after a network drop or panel reboot.

## Known gaps

- **Watts in Home are labelled "lux".** See above; Eve labels them properly. Eve shows live
  values only: its history graphs need Eve's proprietary history service, which this bridge
  doesn't implement.
- **The house total assumes neither panel feeds the other through a breaker.** It sums every
  circuit's draw, which is exact when the second panel is fed from the first's feed-through lugs
  or from the meter. If a breaker on one panel feeds the other, that panel's load counts twice
  in "House Power".
- **Battery has no Home tile of its own.** The level appears in the Grid accessory's details,
  and low-battery alerts work. Eve shows the level too.
- **New circuits need a restart.** Accessories are built at startup.
- **SPAN Drive and load-shed priorities** aren't exposed, though the API allows both.
- **SPAN API is a beta** and community-supported. SPAN's notes on each firmware release are in
  the [changelog](https://github.com/spanio/SPAN-API-Client-Docs/blob/main/CHANGELOG.md);
  breaking changes have happened (r202633, r202639).

## Development

```bash
mvn test
```

The SPAN API REST client is not written by hand: `mvn` generates it from SPAN's OpenAPI spec,
checked in at `core/src/main/openapi/span-api.json` (firmware release r202645), with
[OpenAPI Generator](https://openapi-generator.tech/) 7.28.0. It is a Spring HTTP interface,
`SpanPanelApi`, with a Java record for each request and response. To follow a new firmware
release, replace the spec as `core/src/main/openapi/README.md` describes.

| Path | What it does |
| --- | --- |
| `span/HomieTree` | Pure model of one panel's device tree, fed MQTT messages. **Start here.** |
| `span/SpanReadings` | What the properties mean: signs, units, battery and grid state |
| `span/SpanPanelConnection` | TLS MQTT client per panel |
| `span/SpanRegistration` | `--register`: CA download and `auth/register`, through the generated client |
| `span/api` (generated) | `SpanPanelApi` and its records, generated at build time by OpenAPI Generator from SPAN's own spec in `core/src/main/openapi` |
| `homekit/CircuitOutlet` | A circuit as an outlet, with Eve power characteristics |
| `homekit/BackupBattery` | Grid contact sensor and battery service |
| `metrics/OtlpMetrics` | Readings to an OTLP metrics request (pure) |
| `metrics/OtlpExporter` | Pushes OTLP/HTTP JSON on a timer, on its own thread |
| `web/DashboardServer` | The dashboard page, its API, passcode and home-network checks |
| `web/PrometheusHistory` | 24 h of 15-minute averages back from Prometheus |
| `src/main/resources/dashboard/index.html` | The Breaker Board page |
| `SpanHomeBridge` | Startup, discovery, wiring panels to accessories |

## License

MIT
