package org.shp.audit.domain;

import java.time.Instant;

/**
 * Projection of a clinical staff access event stored in {@code patient_access_log} (05 §1.3, 11
 * A7). Never stores client IP, user agent, break-glass reason, raw subject, or clinical content.
 */
public record PatientAccessLogEntry(
    String eventId,
    String patientId,
    Instant occurredAt,
    String actorRole,
    String actorFhirUser,
    String action,
    String purposeOfUse,
    boolean emergencyAccess) {}
