package org.shp.audit.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Query sink configuration ({@code shp.audit-sink.*}) for the audit worker. Everything is empty by
 * default, which means no sink — the service still writes the WORM original. Loki is used when
 * {@code lokiUrl} is set.
 *
 * @param lokiUrl base URL of Loki (empty = no Loki)
 */
@ConfigurationProperties("shp.audit-sink")
public record AuditSinkProperties(String lokiUrl) {

  public AuditSinkProperties {
    lokiUrl = lokiUrl == null ? "" : lokiUrl;
  }

  /** The Loki sink is used when a Loki URL is set. */
  public boolean lokiConfigured() {
    return !lokiUrl.isBlank();
  }

  /** Whether any query sink is active. */
  public boolean enabled() {
    return lokiConfigured();
  }
}
