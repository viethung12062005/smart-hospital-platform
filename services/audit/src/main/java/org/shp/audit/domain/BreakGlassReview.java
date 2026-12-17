package org.shp.audit.domain;

import java.time.Instant;

/** Review of a successful emergency access event (US-051). */
public record BreakGlassReview(
    String id,
    String patientId,
    String actorSubject,
    String practitionerRef,
    String reason,
    Instant occurredAt,
    String status,
    String decision,
    String note,
    String reviewedBy,
    Instant reviewedAt) {

  public static final String NEW = "new";
  public static final String ACKNOWLEDGED = "acknowledged";

  public static final String JUSTIFIED = "justified";
  public static final String UNJUSTIFIED = "unjustified";

  public static boolean validDecision(String decision) {
    return JUSTIFIED.equals(decision) || UNJUSTIFIED.equals(decision);
  }

  /** Review versions follow the irreversible lifecycle: new = 1, acknowledged = 2. */
  public long version() {
    return ACKNOWLEDGED.equals(status) ? 2L : 1L;
  }
}
