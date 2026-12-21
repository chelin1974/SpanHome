package io.github.chelin1974.spanhome.web;

import io.github.chelin1974.spanhome.SpanHomeBridge;
import jakarta.annotation.PreDestroy;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.IntConsumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.availability.AvailabilityChangeEvent;
import org.springframework.boot.availability.LivenessState;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * Starts the bridge once the web application is up, and keeps trying if it can't.
 *
 * <p>Deliberately does not fail application startup when a panel is unreachable. A service
 * whose health endpoint is unreachable because its dependency is down is a service you cannot
 * diagnose - better to come up, report DOWN, serve the dashboard with the reason on it, and
 * retry in the background.
 */
@Component
public class BridgeLifecycle {

  private static final Logger log = LoggerFactory.getLogger(BridgeLifecycle.class);

  /** Long enough not to hammer an unreachable panel, short enough to recover unattended. */
  private static final long RETRY_SECONDS = 60;

  /** The CLI's exit status for the same failure, so both flavours read the same in a log. */
  static final int ADVERTISEMENT_DEAD_EXIT = 70;

  private final SpanHomeBridge bridge;
  private final BridgeStatus status;
  private final ApplicationEventPublisher events;

  /**
   * Ends the process. Replaced in tests.
   *
   * <p>From a thread of its own, because {@code System.exit} runs the shutdown hooks and waits
   * for them, and Spring's hook closes this bean, which shuts down the bridge's scheduler - the
   * very thread the watchdog reports the failure on.
   */
  IntConsumer exit =
      status -> new Thread(() -> System.exit(status), "span-bridge-exit").start();

  private final ScheduledExecutorService retries =
      Executors.newSingleThreadScheduledExecutor(
          runnable -> {
            final Thread thread = new Thread(runnable, "span-bridge-start");
            thread.setDaemon(true);
            return thread;
          });

  public BridgeLifecycle(
      final SpanHomeBridge bridge, final BridgeStatus status, final ApplicationEventPublisher events) {
    this.bridge = bridge;
    this.status = status;
    this.events = events;
  }

  /**
   * Off the event thread, on purpose.
   *
   * <p>Starting the bridge means discovering panels over MQTT, which can take the better part
   * of a minute. Doing that inline leaves Spring reporting the application OUT_OF_SERVICE
   * until it returns, so readiness lies for as long as discovery takes.
   */
  @EventListener(ApplicationReadyEvent.class)
  public void startBridge() {
    retries.execute(this::attemptStart);
  }

  @EventListener(ApplicationReadyEvent.class)
  public void watchAdvertisement() {
    bridge.onAdvertisementFailure(this::advertisementDead);
  }

  /**
   * The mDNS responder dying is not recoverable in-process - JmDNS does not come back - so
   * this publishes BROKEN, then exits non-zero.
   *
   * <p>BROKEN alone is not enough. It turns {@code /actuator/health/liveness} and
   * {@code /healthz} 503, which Kubernetes acts on, but nothing else does: Docker only marks
   * the container unhealthy and leaves it running ({@code restart: unless-stopped} acts on an
   * exit, never on a failed healthcheck), and systemd's {@code Restart=on-failure} likewise
   * waits for the process to end. Under either, every accessory stayed "No Response" until
   * someone restarted the bridge by hand. Exiting is what the CLI flavour already does, and
   * every supervisor restarts a process that has exited non-zero. The reason is in the log.
   *
   * <p>Visible for tests.
   */
  void advertisementDead(final String reason) {
    log.error("HomeKit advertisement is dead: {}", reason);
    status.advertisementDead(reason);
    AvailabilityChangeEvent.publish(events, this, LivenessState.BROKEN);
    log.error("exiting so the service manager restarts the bridge");
    exit.accept(ADVERTISEMENT_DEAD_EXIT);
  }

  private void attemptStart() {
    try {
      bridge.start();
      status.running();
      log.info("bridge started");
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    } catch (Exception e) {
      final var reason = io.github.chelin1974.spanhome.Failures.describe(e);
      status.recoverable(reason);
      log.warn("could not start the bridge, retrying in {}s: {}", RETRY_SECONDS, reason);
      retries.schedule(this::attemptStart, RETRY_SECONDS, TimeUnit.SECONDS);
    }
  }

  @PreDestroy
  public void shutdown() {
    retries.shutdownNow();
    bridge.close();
  }
}
