package org.shp.clinical.config;

import java.net.http.HttpClient;
import java.time.Duration;
import org.shp.clinical.app.TimelineDocuments;
import org.shp.clinical.infra.HttpTimelineDocuments;
import org.shp.security.ServiceTokenProvider;
import org.shp.web.auth.ServiceTokenInterceptor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

/**
 * The client for the document service's internal list (D8), with the 300 ms default budget of 09
 * C19.
 */
@Configuration
public class TimelineDocumentsConfig {

  @Bean
  TimelineDocuments timelineDocuments(
      @Value("${shp.document.url}") String documentUrl,
      @Value("${shp.document.timeline-timeout:300ms}") Duration budget,
      ServiceTokenProvider tokens) {
    var factory =
        new JdkClientHttpRequestFactory(HttpClient.newBuilder().connectTimeout(budget).build());
    factory.setReadTimeout(budget);
    return new HttpTimelineDocuments(
        RestClient.builder()
            .baseUrl(documentUrl)
            .requestFactory(factory)
            .requestInterceptor(new ServiceTokenInterceptor(tokens, "document"))
            .build());
  }
}
