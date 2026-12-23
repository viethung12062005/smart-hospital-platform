package org.shp.notification.config;

import java.net.http.HttpClient;
import java.time.Duration;
import org.shp.notification.app.AppointmentStatusClient;
import org.shp.notification.infra.HttpAppointmentStatusClient;
import org.shp.security.ServiceTokenProvider;
import org.shp.web.auth.ServiceTokenInterceptor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

/**
 * Wires the HTTP client for the scheduling service's internal appointment lookup (S18 {@code GET
 * /internal/v1/appointments/{id}}).
 *
 * <p>The platform's shared {@code ServiceTokenInterceptor} bean asks for a clinical token, which
 * scheduling refuses, so this client builds its own for the {@code scheduling} audience.
 */
@Configuration
class AppointmentStatusClientConfig {

  @Bean
  AppointmentStatusClient appointmentStatusClient(
      @Value("${shp.scheduling.url}") String schedulingUrl, ServiceTokenProvider tokens) {
    var http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    var requestFactory = new JdkClientHttpRequestFactory(http);
    requestFactory.setReadTimeout(Duration.ofSeconds(5));
    return new HttpAppointmentStatusClient(
        RestClient.builder()
            .baseUrl(schedulingUrl)
            .requestFactory(requestFactory)
            .requestInterceptor(new ServiceTokenInterceptor(tokens, "scheduling"))
            .build());
  }
}
