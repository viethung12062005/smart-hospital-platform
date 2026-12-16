package org.shp.audit.domain;

import java.time.Instant;

/** Persisted state of an asynchronous export owned by one caller. */
public record AuditExport(
    String id,
    String owner,
    AuditExportRequest request,
    boolean hideReason,
    AuditExportStatus status,
    Instant createdAt,
    Instant startedAt,
    Instant completedAt,
    Instant expiresAt,
    String blobName,
    Long rowCount,
    String errorCode) {}
