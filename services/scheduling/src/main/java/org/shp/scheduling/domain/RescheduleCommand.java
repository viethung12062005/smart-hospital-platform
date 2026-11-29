package org.shp.scheduling.domain;

import java.util.Objects;
import java.util.UUID;

/** Input of {@code $reschedule} (08 §4, S15) after the API validated it. */
public record RescheduleCommand(
    String subject,
    String idempotencyKey,
    byte[] requestHash,
    UUID oldAppointmentId,
    long expectedVersion,
    UUID newSlotId,
    String comment,
    boolean staff) {

  public RescheduleCommand {
    Objects.requireNonNull(subject, "subject must not be null");
    Objects.requireNonNull(idempotencyKey, "idempotencyKey must not be null");
    Objects.requireNonNull(requestHash, "requestHash must not be null");
    Objects.requireNonNull(oldAppointmentId, "oldAppointmentId must not be null");
    Objects.requireNonNull(newSlotId, "newSlotId must not be null");
  }
}
