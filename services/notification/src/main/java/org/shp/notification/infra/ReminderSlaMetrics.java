package org.shp.notification.infra;

import io.micrometer.core.instrument.MeterRegistry;
import java.util.List;
import org.shp.notification.domain.ReminderKind;
import org.springframework.stereotype.Component;

/**
 * Micrometer counters for NFR-P8 SLA compliance and undeliverable notifications.
 *
 * <p>{@code shp.notification.reminder.sla.total{kind, outcome="met|missed"}} is incremented only by
 * the replica whose atomic MongoDB update transitions {@code slaOutcome} from absent to a final
 * value, so restarts and multiple replicas never double-count.
 */
@Component
public class ReminderSlaMetrics {

  public static final String SLA_METRIC = "shp.notification.reminder.sla.total";
  public static final String UNDELIVERABLE_METRIC = "shp.notification.undeliverable.total";

  private static final List<String> COMMON_UNDELIVERABLE_REASONS =
      List.of("missing-email", "contact-not-found", "channel-disabled", "no-permitted-destination");

  private final MeterRegistry registry;

  public ReminderSlaMetrics(MeterRegistry registry) {
    this.registry = registry;
    for (ReminderKind kind : ReminderKind.values()) {
      registry.counter(SLA_METRIC, "kind", kind.value(), "outcome", "met");
      registry.counter(SLA_METRIC, "kind", kind.value(), "outcome", "missed");
      for (String reason : COMMON_UNDELIVERABLE_REASONS) {
        registry.counter(UNDELIVERABLE_METRIC, "kind", kind.value(), "reason", reason);
      }
    }
  }

  public void recordSla(String kind, String outcome) {
    String safeKind = (kind == null || kind.isBlank()) ? "unknown" : kind;
    registry.counter(SLA_METRIC, "kind", safeKind, "outcome", outcome).increment();
  }

  public void recordUndeliverable(String kind, String reason) {
    String safeKind = (kind == null || kind.isBlank()) ? "unknown" : kind;
    String safeReason = (reason == null || reason.isBlank()) ? "unknown" : reason;
    registry.counter(UNDELIVERABLE_METRIC, "kind", safeKind, "reason", safeReason).increment();
  }
}
