package org.shp.notification.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class OtpDeliveryMetricsTest {

  private static final String PREFIX = "shp.notification.otp.";

  private final SimpleMeterRegistry registry = new SimpleMeterRegistry();

  private final OtpDeliveryMetrics metrics = new OtpDeliveryMetrics(registry, 500, 100000);

  @AfterEach
  void closeRegistry() {
    registry.close();
  }

  @Test
  void countsPhoneAndEmailRequestsSeparately() {
    metrics.recordRequest("phone");
    metrics.recordRequest("phone");
    metrics.recordRequest("email");

    assertThat(registry.get(PREFIX + "requests").tag("kind", "phone").counter().count())
        .isEqualTo(2);

    assertThat(registry.get(PREFIX + "requests").tag("kind", "email").counter().count())
        .isEqualTo(1);
  }

  @Test
  void countsDeliveryOutcomesByChannel() {
    metrics.recordDelivery("zalo", true);
    metrics.recordDelivery("zalo", false);
    metrics.recordDelivery("sms", true);

    assertThat(
            registry
                .get(PREFIX + "delivery.attempts")
                .tags("channel", "zalo", "outcome", "accepted")
                .counter()
                .count())
        .isEqualTo(1);

    assertThat(
            registry
                .get(PREFIX + "delivery.attempts")
                .tags("channel", "zalo", "outcome", "failed")
                .counter()
                .count())
        .isEqualTo(1);

    assertThat(
            registry
                .get(PREFIX + "delivery.attempts")
                .tags("channel", "sms", "outcome", "accepted")
                .counter()
                .count())
        .isEqualTo(1);
  }

  @Test
  void countsSmsFallbackAttempts() {
    metrics.recordFallback();
    metrics.recordFallback();

    assertThat(registry.get(PREFIX + "sms.fallback").counter().count()).isEqualTo(2);
  }

  @Test
  void estimatesCostOnlyForSuccessfulSmsDeliveries() {
    metrics.recordDelivery("sms", true);
    metrics.recordDelivery("sms", true);
    metrics.recordDelivery("sms", false);
    metrics.recordDelivery("zalo", true);
    metrics.recordDelivery("email", true);

    assertThat(registry.get(PREFIX + "sms.messages").counter().count()).isEqualTo(2);

    assertThat(registry.get(PREFIX + "sms.estimated.cost").counter().count()).isEqualTo(1000);
  }

  @Test
  void exposesConfiguredBudgetAndUnitCost() {
    assertThat(registry.get(PREFIX + "sms.monthly.budget").gauge().value()).isEqualTo(100000);

    assertThat(registry.get(PREFIX + "sms.unit.cost").gauge().value()).isEqualTo(500);
  }

  @Test
  void unknownChannelDoesNotBecomeAnArbitraryMetricLabel() {
    metrics.recordDelivery("synthetic-sensitive-value", false);

    assertThat(
            registry
                .get(PREFIX + "delivery.attempts")
                .tags("channel", "unknown", "outcome", "failed")
                .counter()
                .count())
        .isEqualTo(1);

    assertThat(
            registry
                .find(PREFIX + "delivery.attempts")
                .tag("channel", "synthetic-sensitive-value")
                .counter())
        .isNull();
  }

  @Test
  void invalidCostAndBudgetAreRejected() {
    assertThatThrownBy(() -> new OtpDeliveryMetrics(registry, -1, 100000))
        .isInstanceOf(IllegalArgumentException.class);

    assertThatThrownBy(() -> new OtpDeliveryMetrics(registry, 500, -1))
        .isInstanceOf(IllegalArgumentException.class);

    assertThatThrownBy(() -> new OtpDeliveryMetrics(registry, Double.NaN, 100000))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void simulatedSmsDoesNotIncreaseProviderCosts() {
    metrics.recordDelivery("sms", true, true);

    assertThat(registry.get(PREFIX + "sms.simulated.messages").counter().count()).isEqualTo(1);

    assertThat(registry.find(PREFIX + "sms.messages").counter()).isNull();

    assertThat(registry.find(PREFIX + "sms.estimated.cost").counter()).isNull();
  }
}
