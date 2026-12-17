package org.shp.identity.keycloak.otp;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

class OtpRateLimiterTest {
  private final Map<String, Long> expiry = new HashMap<>();
  private long now;

  private final OtpRateLimiter limiter =
      new OtpRateLimiter(
          new OtpRateLimiter.Limits(2, 3, 60),
          (key, ttl) -> {
            if (expiry.getOrDefault(key, 0L) > now) {
              return false;
            }
            expiry.put(key, now + ttl);
            return true;
          });

  @Test
  void limitsEachDestinationUntilTheWindowEnds() {
    limiter.acquire("+84901234567", "10.0.0.1");
    limiter.acquire("+84901234567", "10.0.0.2");
    assertThatThrownBy(() -> limiter.acquire("+84901234567", "10.0.0.3"))
        .isInstanceOf(OtpRateLimitedException.class);
    now = 61;
    assertThatCode(() -> limiter.acquire("+84901234567", "10.0.0.3")).doesNotThrowAnyException();
  }

  @Test
  void limitsEachClientIpAcrossDestinations() {
    for (int i = 0; i < 3; i++) {
      limiter.acquire("u" + i + "@example.test", "10.0.0.1");
    }
    assertThatThrownBy(() -> limiter.acquire("u9@example.test", "10.0.0.1"))
        .isInstanceOf(OtpRateLimitedException.class);
    assertThatCode(() -> limiter.acquire("u9@example.test", null)).doesNotThrowAnyException();
  }
}
