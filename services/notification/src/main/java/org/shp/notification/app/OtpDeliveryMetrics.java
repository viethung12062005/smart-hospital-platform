package org.shp.notification.app;

import io.micrometer.core.instrument.MeterRegistry;
import java.util.Objects;
import java.util.Set;

public final class OtpDeliveryMetrics {

  private static final String PREFIX = "shp.notification.otp.";

  private static final Set<String> CHANNELS = Set.of("zalo", "sms", "email", "fake");

  private final MeterRegistry registry;

  private final double smsUnitCost;
  private final double monthlySmsBudget;

  public OtpDeliveryMetrics(MeterRegistry registry, double smsUnitCost, double monthlySmsBudget) {

    this.registry = Objects.requireNonNull(registry);

    if (!Double.isFinite(smsUnitCost)
        || !Double.isFinite(monthlySmsBudget)
        || smsUnitCost < 0
        || monthlySmsBudget < 0) {
      throw new IllegalArgumentException("Invalid SMS cost or budget");
    }

    this.smsUnitCost = smsUnitCost;
    this.monthlySmsBudget = monthlySmsBudget;

    registry.gauge(PREFIX + "sms.monthly.budget", this, OtpDeliveryMetrics::monthlySmsBudget);

    registry.gauge(PREFIX + "sms.unit.cost", this, OtpDeliveryMetrics::smsUnitCost);
  }

  public void recordRequest(String destinationKind) {
    String kind = "phone".equals(destinationKind) ? "phone" : "email";

    registry.counter(PREFIX + "requests", "kind", kind).increment();
  }

  public void recordFallback() {
    registry.counter(PREFIX + "sms.fallback").increment();
  }

  public void recordDelivery(String channel, boolean successful) {
    recordDelivery(channel, successful, false);
  }

  public void recordDelivery(String channel, boolean successful, boolean simulated) {

    String safeChannel = CHANNELS.contains(channel) ? channel : "unknown";

    registry
        .counter(
            PREFIX + "delivery.attempts",
            "channel",
            safeChannel,
            "outcome",
            successful ? "accepted" : "failed")
        .increment();

    if ("sms".equals(safeChannel) && successful && simulated) {
      registry.counter(PREFIX + "sms.simulated.messages").increment();
      return;
    }

    if ("sms".equals(safeChannel) && successful) {
      registry.counter(PREFIX + "sms.messages").increment();

      if (smsUnitCost > 0) {
        registry.counter(PREFIX + "sms.estimated.cost").increment(smsUnitCost);
      }
    }
  }

  public double monthlySmsBudget() {
    return monthlySmsBudget;
  }

  public double smsUnitCost() {
    return smsUnitCost;
  }
}
