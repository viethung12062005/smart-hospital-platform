package org.shp.servicedefaults;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.actuate.info.InfoContributor;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.config.observation.SecurityObservationSettings;

/**
 * Shared configuration: health live/ready, /info, tracing, Prometheus metrics. A service only needs
 * this library on the classpath; no code required.
 */
@AutoConfiguration
public class ServiceDefaultsAutoConfiguration {

  @Bean
  ServiceInfo shpServiceInfo(
      @Value("${spring.application.name:unknown}") String name,
      @Value("${shp.version:dev}") String version,
      @Value("${GIT_SHA:unknown}") String gitSha) {
    return new ServiceInfo(name, version, gitSha);
  }

  @Bean
  InfoContributor shpInfoContributor(ServiceInfo info) {
    return builder ->
        builder
            .withDetail("name", info.name())
            .withDetail("version", info.version())
            .withDetail("gitSha", info.gitSha());
  }

  /**
   * No observations for the Spring Security filter chain: they add four internal spans to every
   * request, which the collector and the trace store pay for. Server and client spans, and with
   * them the trace of each request, are not affected.
   */
  @Configuration(proxyBeanMethods = false)
  @ConditionalOnClass(SecurityObservationSettings.class)
  static class SecuritySpans {

    @Bean
    @ConditionalOnMissingBean
    SecurityObservationSettings shpSecurityObservationSettings() {
      return SecurityObservationSettings.noObservations();
    }
  }
}
