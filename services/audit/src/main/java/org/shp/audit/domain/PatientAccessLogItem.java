package org.shp.audit.domain;

import java.time.Instant;

/**
 * Single row returned by A7 ({@code GET /api/v1/audit/my-access-log}) and A8 ({@code GET
 * /internal/v1/patients/{id}/access-log}). Never includes client IP, user agent, break-glass
 * reason, raw subject, or clinical content.
 */
public record PatientAccessLogItem(
    Instant occurredAt,
    String actorRole,
    String actorName,
    String department,
    String action,
    String purposeOfUse,
    boolean emergencyAccess,
    String dpoReviewStatus) {}
