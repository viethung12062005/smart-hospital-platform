package org.shp.document.config;

import java.net.http.HttpClient;
import org.shp.document.domain.EncounterLookup;
import org.shp.document.infra.HttpEncounterLookup;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

@Configuration
class EncounterLookupConfig {

  @Bean
  EncounterLookup encounterLookup(@Value("${shp.clinical.url}") String clinicalUrl) {

    HttpClient http =
        HttpClient.newBuilder()
            .connectTimeout(CareLookupConfig.CONNECT_TIMEOUT)
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();

    var factory = new JdkClientHttpRequestFactory(http);
    factory.setReadTimeout(CareLookupConfig.READ_TIMEOUT);

    return new HttpEncounterLookup(
        RestClient.builder().baseUrl(clinicalUrl).requestFactory(factory).build());
  }
}
