package org.shp.clinical.domain;

import java.time.Instant;

/**
 * One immutable, versioned data-processing consent record in {@code clinical.consents} (03 §2.2, 09
 * §10). Records are append-only and never overwritten; absence of a record means consent is not
 * granted.
 */
public record ConsentRecord(
    String consentId,
    String patientId,
    String purpose,
    int version,
    String status,
    String termsVersion,
    String actorSubject,
    String actorRole,
    String actorFhirUser,
    String onBehalfOf,
    String relationship,
    Instant recordedAt) {

  public boolean granted() {
    return "granted".equals(status);
  }
}
