package org.shp.notification.app;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

/**
 * Port to the scheduling service's internal appointment lookup (S18 {@code GET
 * /internal/v1/appointments/{id}}). Used immediately before transmitting an appointment reminder to
 * verify the appointment has not been cancelled, closed, or moved to a different start time.
 */
public interface AppointmentStatusClient {

  /** Authoritative status and start time of an appointment, empty when not found (404). */
  Optional<AppointmentStatus> findStatus(UUID appointmentId);

  /** Authoritative appointment state returned by scheduling. Carries no PII. */
  record AppointmentStatus(String status, Instant start) {
    /** Only {@code booked} appointments remain eligible for reminder delivery. */
    public boolean isOpen() {
      return "booked".equals(status);
    }
  }
}
