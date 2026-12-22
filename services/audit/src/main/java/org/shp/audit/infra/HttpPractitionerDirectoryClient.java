package org.shp.audit.infra;

import java.net.http.HttpClient;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import org.shp.web.auth.ServiceTokenInterceptor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;

/**
 * Calls clinical's {@code GET /internal/v1/practitioners/{id}/summary} with the service token (09
 * §4), caching results for 5 minutes and failing open to empty so a clinical outage never blocks
 * patients from viewing their access log. After a failed call no request is sent for {@link
 * #FAILURE_BACKOFF}, so an outage costs a page at most one timeout.
 */
@Component
public class HttpPractitionerDirectoryClient implements PractitionerDirectoryClient {

  private static final Logger log = LoggerFactory.getLogger(HttpPractitionerDirectoryClient.class);
  private static final Duration CACHE_TTL = Duration.ofMinutes(5);
  private static final Duration TIMEOUT = Duration.ofSeconds(2);
  static final Duration FAILURE_BACKOFF = Duration.ofSeconds(15);
  static final int MAX_CACHE_ENTRIES = 1_000;

  private record Cached(Optional<Summary> value, Instant expiresAt) {}

  private final RestClient http;
  private final Clock clock;

  /** Least recently used entry is evicted first; guarded by itself. */
  private final Map<String, Cached> cache =
      new LinkedHashMap<>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Cached> eldest) {
          return size() > MAX_CACHE_ENTRIES;
        }
      };

  private volatile Instant retryAt = Instant.MIN;

  @Autowired
  public HttpPractitionerDirectoryClient(
      @Value("${shp.clinical.url}") String clinicalUrl,
      ServiceTokenInterceptor serviceToken,
      Clock clock) {
    this(
        RestClient.builder()
            .baseUrl(clinicalUrl)
            .requestFactory(requestFactory())
            .requestInterceptor(serviceToken)
            .build(),
        clock);
  }

  public HttpPractitionerDirectoryClient(RestClient http, Clock clock) {
    this.http = http;
    this.clock = clock;
  }

  /** JDK client: no per-route connection limit, and every call has a time limit. */
  static JdkClientHttpRequestFactory requestFactory() {
    var factory =
        new JdkClientHttpRequestFactory(HttpClient.newBuilder().connectTimeout(TIMEOUT).build());
    factory.setReadTimeout(TIMEOUT);
    return factory;
  }

  @Override
  public Optional<Summary> summary(String practitionerId) {
    if (practitionerId == null || practitionerId.isBlank()) {
      return Optional.empty();
    }
    Instant now = clock.instant();
    Cached hit;
    synchronized (cache) {
      hit = cache.get(practitionerId);
    }
    if (hit != null && hit.expiresAt().isAfter(now)) {
      return hit.value();
    }
    if (now.isBefore(retryAt)) {
      return Optional.empty();
    }
    try {
      Summary body =
          http.get()
              .uri("/internal/v1/practitioners/{id}/summary", practitionerId)
              .retrieve()
              .body(Summary.class);
      return store(practitionerId, Optional.ofNullable(body), now);
    } catch (HttpClientErrorException.NotFound e) {
      return store(practitionerId, Optional.empty(), now);
    } catch (RuntimeException e) {
      retryAt = clock.instant().plus(FAILURE_BACKOFF);
      log.warn(
          "Practitioner summary lookup failed for id {}: {}",
          practitionerId,
          e.getClass().getSimpleName());
      return Optional.empty();
    }
  }

  private Optional<Summary> store(String practitionerId, Optional<Summary> value, Instant now) {
    synchronized (cache) {
      cache.put(practitionerId, new Cached(value, now.plus(CACHE_TTL)));
    }
    return value;
  }
}
