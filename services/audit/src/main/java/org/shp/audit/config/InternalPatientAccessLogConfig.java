package org.shp.audit.config;

import java.time.Clock;
import java.util.Set;
import org.shp.audit.api.InternalPatientAccessLogFilter;
import org.shp.audit.app.PatientAccessLogService;
import org.shp.events.audit.AuditSink;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;

/** Registers A8 ({@code /internal/v1/patients/{id}/access-log}) after Spring Security. */
@Configuration
class InternalPatientAccessLogConfig {

  @Bean
  FilterRegistrationBean<InternalPatientAccessLogFilter> internalPatientAccessLogFilter(
      PatientAccessLogService service,
      @Value("${shp.audit.internal.access-log-clients:svc-clinical}") Set<String> allowedClients,
      AuditSink audit,
      Clock clock) {
    var registration =
        new FilterRegistrationBean<>(
            new InternalPatientAccessLogFilter(service, allowedClients, audit, clock));
    registration.addUrlPatterns("/internal/v1/patients/*");
    registration.setOrder(Ordered.LOWEST_PRECEDENCE - 100);
    return registration;
  }
}
