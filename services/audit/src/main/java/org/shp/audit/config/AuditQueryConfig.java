package org.shp.audit.config;

import com.azure.identity.DefaultAzureCredentialBuilder;
import org.shp.audit.infra.AuditQueryBackend;
import org.shp.audit.infra.LogAnalyticsAuditQueryBackend;
import org.shp.audit.infra.LokiAuditQueryBackend;
import org.shp.web.errors.ShpException;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Configures the read-only audit query backend for A1. */
@Configuration(proxyBeanMethods = false)
public class AuditQueryConfig {

  @Bean
  AuditQueryBackend auditQueryBackend(AuditSinkProperties props) {

    if (props.configured()) {
      return new LogAnalyticsAuditQueryBackend(
          props.workspaceId(), new DefaultAzureCredentialBuilder().build());
    }

    if (props.lokiConfigured()) {
      return new LokiAuditQueryBackend(props.lokiUrl());
    }

    return (query, position) -> {
      throw new ShpException("dependency-unavailable", "Audit query backend is not configured");
    };
  }
}
