package io.github.hapjava.server.impl;

import io.github.hapjava.server.HomekitAuthInfo;
import io.github.hapjava.server.HomekitWebHandler;
import java.io.IOException;
import javax.jmdns.JmDNS;

/**
 * Builds a HAP-Java bridge on a web handler of our choosing.
 *
 * <p>{@link HomekitServer#createBridge} always uses HAP-Java's own Netty front end, and the
 * {@link HomekitRoot} constructor that takes a {@link HomekitWebHandler} is package-private.
 * This class lives in HAP-Java's package for that one reason: it does what
 * {@code createBridge} does, with the handler passed in. It holds no logic of its own, so a
 * HAP-Java upgrade that changes {@code createBridge} only needs this mirrored.
 */
public final class HomekitRootFactory {

  private HomekitRootFactory() {}

  /** As {@link HomekitServer#createBridge}, advertising through {@code jmdns}. */
  public static HomekitRoot createBridge(
      final HomekitWebHandler webHandler,
      final JmDNS jmdns,
      final HomekitAuthInfo authInfo,
      final String label,
      final int category,
      final String manufacturer,
      final String model,
      final String serialNumber,
      final String firmwareRevision,
      final String hardwareRevision)
      throws IOException {
    final var root = new HomekitRoot(label, category, webHandler, jmdns, authInfo);
    root.addAccessory(
        new HomekitBridge(
            label, serialNumber, model, manufacturer, firmwareRevision, hardwareRevision));
    return root;
  }
}
