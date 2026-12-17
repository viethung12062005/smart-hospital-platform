package org.shp.audit.domain;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

/** Validated export criteria for A2 and UC-43. */
public record AuditExportRequest(
    Instant from, Instant to, UUID patientId, String format, String purpose) {

  public static final Duration MAX_RANGE = Duration.ofDays(366);
  public static final int MAX_ROWS = 100_000;
  public static final int MAX_PURPOSE_LENGTH = 500;
  public static final int MAX_CONCURRENT_EXPORTS = 3;
  public static final Duration DOWNLOAD_TTL = Duration.ofMinutes(5);
  public static final Duration RETENTION = Duration.ofHours(24);

  public AuditExportRequest {
    if (from == null || to == null) {
      throw new IllegalArgumentException("from and to are required");
    }

    if (from.isAfter(to)) {
      throw new IllegalArgumentException("from must not be after to");
    }

    if (Duration.between(from, to).compareTo(MAX_RANGE) > 0) {
      throw new IllegalArgumentException("The export range must not exceed 366 days");
    }

    if (!"csv".equals(format)) {
      throw new IllegalArgumentException("Only csv format is supported");
    }

    if (purpose == null || purpose.isBlank()) {
      throw new IllegalArgumentException("Export purpose is required");
    }

    if (purpose.length() > MAX_PURPOSE_LENGTH
        || purpose.chars().anyMatch(Character::isISOControl)) {
      throw new IllegalArgumentException("Invalid export purpose");
    }

    purpose = purpose.strip();
  }
}
