package org.shp.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.InetSocketAddress;
import java.security.Principal;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.ratelimit.RedisRateLimiter;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

class RateLimitFilterTest {

  @Test
  void policyRatesMatchInteractiveUiAndSearchBudgets() {
    assertThat(RateLimitFilter.DEFAULT)
        .isEqualTo(new RateLimitFilter.Policy("default", 10, 120, 1, false));
    assertThat(RateLimitFilter.PATIENT_SEARCH)
        .isEqualTo(new RateLimitFilter.Policy("patient-search", 2, 30, 1, false));
    assertThat(RateLimitFilter.BOOKING)
        .isEqualTo(new RateLimitFilter.Policy("booking", 1, 60, 6, false));
    assertThat(RateLimitFilter.AI).isEqualTo(new RateLimitFilter.Policy("ai", 1, 30, 3, false));
    assertThat(RateLimitFilter.REGISTRATION)
        .isEqualTo(new RateLimitFilter.Policy("registration", 1, 3600, 720, true));

    assertThat(RateLimitFilter.DEFAULT.retryAfterSeconds()).isEqualTo(1L);
    assertThat(RateLimitFilter.PATIENT_SEARCH.retryAfterSeconds()).isEqualTo(1L);
    assertThat(RateLimitFilter.BOOKING.retryAfterSeconds()).isEqualTo(6L);
    assertThat(RateLimitFilter.REGISTRATION.retryAfterSeconds()).isEqualTo(720L);
  }

  @Test
  void policySelectionAndClientIpExtractionWork() {
    assertThat(RateLimitFilter.policyFor(MockServerHttpRequest.get("/fhir/Slot").build()))
        .isEqualTo(RateLimitFilter.DEFAULT);
    assertThat(
            RateLimitFilter.policyFor(
                MockServerHttpRequest.method(HttpMethod.POST, "/fhir/Patient/_search").build()))
        .isEqualTo(RateLimitFilter.PATIENT_SEARCH);
    assertThat(
            RateLimitFilter.policyFor(
                MockServerHttpRequest.method(HttpMethod.POST, "/fhir/Appointment/$book").build()))
        .isEqualTo(RateLimitFilter.BOOKING);
    assertThat(
            RateLimitFilter.policyFor(
                MockServerHttpRequest.method(HttpMethod.POST, "/api/v1/registration").build()))
        .isEqualTo(RateLimitFilter.REGISTRATION);
    assertThat(
            RateLimitFilter.policyFor(
                MockServerHttpRequest.get("/api/v1/ai/conversations").build()))
        .isEqualTo(RateLimitFilter.AI);

    var xffReq =
        MockServerHttpRequest.get("/api/v1/registration")
            .header("X-Forwarded-For", "203.0.113.9, 10.0.0.2")
            .build();
    assertThat(RateLimitFilter.clientIp(xffReq)).isEqualTo("203.0.113.9");

    var directReq =
        MockServerHttpRequest.get("/api/v1/registration")
            .remoteAddress(new InetSocketAddress("198.51.100.4", 54321))
            .build();
    assertThat(RateLimitFilter.clientIp(directReq)).isEqualTo("198.51.100.4");
  }

  @Test
  void rejectedRequestDoesNotInvokeFilterChainAndAllowedInvokesOnce() {
    var deniedLimiter = stubLimiter(false);
    var deniedFilter = new RateLimitFilter(deniedLimiter);
    var deniedCalls = new AtomicInteger();
    GatewayFilterChain deniedChain =
        ex -> {
          deniedCalls.incrementAndGet();
          return Mono.empty();
        };
    ServerWebExchange deniedExchange =
        withPrincipal(
            MockServerWebExchange.from(
                MockServerHttpRequest.post("/fhir/Appointment/$book").body("{}")),
            "user-1");

    deniedFilter.filter(deniedExchange, deniedChain).block();
    assertThat(deniedExchange.getResponse().getStatusCode())
        .isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
    assertThat(deniedExchange.getResponse().getHeaders().getFirst("Retry-After")).isEqualTo("6");
    assertThat(deniedCalls.get()).isZero();

    var allowedFilter = new RateLimitFilter(stubLimiter(true));
    var allowedCalls = new AtomicInteger();
    GatewayFilterChain allowedChain =
        ex -> {
          allowedCalls.incrementAndGet();
          return Mono.empty();
        };
    ServerWebExchange allowedExchange =
        withPrincipal(
            MockServerWebExchange.from(
                MockServerHttpRequest.post("/fhir/Appointment/$book").body("{}")),
            "user-2");

    allowedFilter.filter(allowedExchange, allowedChain).block();
    assertThat(allowedCalls.get()).isEqualTo(1);

    var publicCalls = new AtomicInteger();
    GatewayFilterChain publicChain =
        ex -> {
          publicCalls.incrementAndGet();
          return Mono.empty();
        };
    ServerWebExchange publicExchange =
        MockServerWebExchange.from(MockServerHttpRequest.get("/health"));

    allowedFilter.filter(publicExchange, publicChain).block();
    assertThat(publicCalls.get()).isEqualTo(1);
  }

  private static RedisRateLimiter stubLimiter(boolean allowed) {
    return new RedisRateLimiter(1, 1) {
      @Override
      public Mono<Response> isAllowed(String routeId, String id) {
        return Mono.just(new Response(allowed, Map.of()));
      }
    };
  }

  private static ServerWebExchange withPrincipal(ServerWebExchange delegate, String name) {
    Principal p = () -> name;
    return new org.springframework.web.server.ServerWebExchangeDecorator(delegate) {
      @Override
      @SuppressWarnings("unchecked")
      public <T extends Principal> Mono<T> getPrincipal() {
        return (Mono<T>) Mono.just(p);
      }
    };
  }
}
