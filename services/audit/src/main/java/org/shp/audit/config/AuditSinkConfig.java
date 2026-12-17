package org.shp.audit.config;

import org.shp.audit.infra.AuditSink;
import org.shp.audit.infra.LokiAuditSink;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Lazy;

/**
 * Audit sink wiring for the audit worker (05-storage-audit-blob §1.3): the Loki query sink and one
 * startup line (no secrets) stating whether it is active.
 */
@Configuration
@EnableConfigurationProperties(AuditSinkProperties.class)
public class AuditSinkConfig {

  private static final Logger log = LoggerFactory.getLogger(AuditSinkConfig.class);

  /** The query sink: Loki when configured, otherwise fail closed. */
  @Bean
  @Lazy
  AuditSink auditQuerySink(AuditSinkProperties props) {
    if (props.lokiConfigured()) {
      return new LokiAuditSink(props.lokiUrl());
    }
    throw new IllegalStateException("No audit query sink is configured");
  }

  /** One clear startup line so a missing query sink cannot go unnoticed. */
  @Bean
  ApplicationRunner auditSinkStatus(AuditSinkProperties props) {
    return args -> {
      if (props.lokiConfigured()) {
        log.info("Loki audit sink: configured");
      } else {
        log.info("Audit query sink: disabled (set SHP_AUDIT_SINK_LOKI_URL)");
      }
    };
  }
}
