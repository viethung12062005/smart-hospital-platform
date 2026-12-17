package org.shp.audit.config;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Scheduled hash chain check ({@code shp.audit-integrity.*}, 05-storage-audit-blob §1.2).
 *
 * @param initialDelay wait after startup before the first check
 * @param interval pause between the end of one check and the start of the next
 * @param writeGrace how long the newest blob of a chain may be incomplete while being written
 */
@ConfigurationProperties("shp.audit-integrity")
public record AuditIntegrityProperties(
    Duration initialDelay, Duration interval, Duration writeGrace) {
  public AuditIntegrityProperties {
    initialDelay = positiveOr(initialDelay, Duration.ofMinutes(1));
    interval = positiveOr(interval, Duration.ofHours(24));
    writeGrace = positiveOr(writeGrace, Duration.ofMinutes(5));
  }

  private static Duration positiveOr(Duration value, Duration fallback) {
    return value == null || value.isZero() || value.isNegative() ? fallback : value;
  }
}
