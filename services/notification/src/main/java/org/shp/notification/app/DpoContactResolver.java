package org.shp.notification.app;

import java.util.Optional;

/**
 * Resolves the current authorized delivery address of a DPO.
 *
 * <p>Email addresses and device tokens are transient and must not be persisted or logged.
 */
@FunctionalInterface
public interface DpoContactResolver {

  Optional<String> resolve(String recipientRef, String channel);
}
