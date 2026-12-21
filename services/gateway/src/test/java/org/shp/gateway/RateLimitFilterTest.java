package org.shp.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.InetSocketAddress;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;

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
}
