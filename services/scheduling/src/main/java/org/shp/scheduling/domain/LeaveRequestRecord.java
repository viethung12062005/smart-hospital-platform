package org.shp.scheduling.domain;

import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

/** Persistent row of {@code scheduling.leave_request} (S19–S22). */
public record LeaveRequestRecord(
    UUID id,
    int versionId,
    UUID scheduleId,
    UUID practitionerId,
    String practitionerDisplay,
    String specialty,
    LocalDate fromDate,
    LocalDate toDate,
    String shift,
    String reason,
    String status,
    String requestedBy,
    Instant createdAt,
    String reviewedBy,
    String reviewedByRole,
    Instant reviewedAt,
    String reviewNote,
    int blockedSlotsCount) {}
