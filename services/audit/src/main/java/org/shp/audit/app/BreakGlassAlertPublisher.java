package org.shp.audit.app;

import java.time.Instant;

/**
 * Publishes a notification request for a newly created break-glass review.
 *
 * <p>Implementations must participate in the same MongoDB transaction as the review insertion.
 *
 * <p>Only opaque review identifiers and occurrence timestamps cross the service boundary.
 */
@FunctionalInterface
public interface BreakGlassAlertPublisher {

  void publish(String reviewId, Instant occurredAt);
}
