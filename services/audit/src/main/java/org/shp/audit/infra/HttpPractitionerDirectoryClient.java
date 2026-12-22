package org.shp.audit.infra;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import org.shp.web.auth.ServiceTokenInterceptor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;

/**
 * Calls clinical's {@code GET /internal/v1/practitioners/{id}/summary} with the service token (09
 * §4), caching results for 5 minutes and failing open to empty so a clinical outage never blocks
 * patients from viewing their access log.
 */
@Component
public class HttpPractitionerDirectoryClient implements PractitionerDirectoryClient {

  private static final Logger log = LoggerFactory.getLogger(HttpPractitionerDirectoryClient.class);
  private static final Duration CACHE_TTL = Duration.ofMinutes(5);
  private static final int MAX_CACHE_ENTRIES = 1_000;

  private record Cached(Optional<Summary> value, Instant expiresAt) {}

  private final RestClient http;
  private final Clock clock;
  private final Map<String, Cached> cache = new ConcurrentHashMap<>();

  @Autowired
  public HttpPractitionerDirectoryClient(
      @Value("${shp.clinical.url}") String clinicalUrl,
      ServiceTokenInterceptor serviceToken,
      Clock clock) {
    this(RestClient.builder().baseUrl(clinicalUrl).requestInterceptor(serviceToken).build(), clock);
  }

  public HttpPractitionerDirectoryClient(RestClient http, Clock clock) {
    this.http = http;
    this.clock = clock;
  }

  @Override
  public Optional<Summary> summary(String practitionerId) {
    if (practitionerId == null || practitionerId.isBlank()) {
      return Optional.empty();
    }
    Instant now = clock.instant();
    Cached hit = cache.get(practitionerId);
    if (hit != null && hit.expiresAt().isAfter(now)) {
      return hit.value();
    }
    try {
      Summary body =
          http.get()
              .uri("/internal/v1/practitioners/{id}/summary", practitionerId)
              .retrieve()
              .body(Summary.class);
      Optional<Summary> result = Optional.ofNullable(body);
      putCache(practitionerId, result, now);
      return result;
    } catch (HttpClientErrorException.NotFound e) {
      putCache(practitionerId, Optional.empty(), now);
      return Optional.empty();
    } catch (RuntimeException e) {
      log.warn("Practitioner summary lookup failed for id {}: {}", practitionerId, e.toString());
      return Optional.empty();
    }
  }

  private void putCache(String practitionerId, Optional<Summary> value, Instant now) {
    if (cache.size() >= MAX_CACHE_ENTRIES) {
      cache.clear();
    }
    cache.put(practitionerId, new Cached(value, now.plus(CACHE_TTL)));
  }
}
