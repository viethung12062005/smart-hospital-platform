package org.shp.notification.messaging;

import io.opentelemetry.api.OpenTelemetry;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;
import org.shp.data.mongo.MongoInbox;
import org.shp.events.CloudEvent;
import org.shp.messaging.EventConsumers;
import org.shp.messaging.PoisonEventException;
import org.shp.notification.app.DpoAlertSender;
import org.shp.notification.app.DpoAlertService;
import org.shp.notification.app.DpoContactResolver;
import org.shp.notification.app.DpoRecipientDirectory;
import org.shp.notification.config.DpoAlertProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.messaging.Message;

/**
 * Idempotent RabbitMQ consumer for {@code shp.audit.break-glass-alert.v1} (AUD-07, AC-10.1).
 * Enqueues independent email and push alert deliveries for configured DPO recipients.
 */
@Configuration
@EnableConfigurationProperties(DpoAlertProperties.class)
public class DpoAlertConsumerConfig {

  public static final String CONSUMER = "notification-dpo-alerts";
  public static final String BREAK_GLASS_ALERT_TYPE = "shp.audit.break-glass-alert.v1";

  private static final Logger log = LoggerFactory.getLogger(DpoAlertConsumerConfig.class);

  @Bean
  DpoRecipientDirectory dpoRecipientDirectory(DpoAlertProperties properties) {
    return () ->
        properties.getRecipients().keySet().stream()
            .filter(ref -> ref != null && !ref.isBlank())
            .toList();
  }

  @Bean
  DpoContactResolver dpoContactResolver(DpoAlertProperties properties) {
    return (recipientRef, channel) -> {
      DpoAlertProperties.RecipientContact contact = properties.getRecipients().get(recipientRef);
      if (contact == null) {
        log.warn("No DPO contact configured for recipientRef={} channel={}", recipientRef, channel);
        return Optional.empty();
      }
      String value =
          switch (channel) {
            case DpoAlertSender.EMAIL -> contact.getEmail();
            case DpoAlertSender.PUSH -> contact.getPushToken();
            default -> null;
          };
      if (value == null || value.isBlank()) {
        log.warn(
            "Missing DPO contact address for recipientRef={} channel={}", recipientRef, channel);
        return Optional.empty();
      }
      return Optional.of(value.strip());
    };
  }

  @Bean
  Consumer<Message<byte[]>> breakGlassAlertEvents(
      OpenTelemetry telemetry,
      MongoInbox inbox,
      DpoAlertService alertService,
      DpoRecipientDirectory directory) {
    return EventConsumers.idempotent(
        telemetry,
        CONSUMER,
        Set.of(BREAK_GLASS_ALERT_TYPE),
        inbox::handleOnce,
        event -> onBreakGlassAlert(event, alertService, directory));
  }

  private static void onBreakGlassAlert(
      CloudEvent event, DpoAlertService alertService, DpoRecipientDirectory directory) {
    if (event.data() == null) {
      throw new PoisonEventException(event.id(), event.type(), List.of("data"));
    }
    String reviewId = event.data().path("reviewId").asString("");
    String occurredAtRaw = event.data().path("occurredAt").asString("");
    Instant occurredAt;
    try {
      occurredAt = Instant.parse(occurredAtRaw);
    } catch (DateTimeParseException e) {
      throw new PoisonEventException(event.id(), event.type(), List.of("data /occurredAt"));
    }

    List<String> recipients = directory.activeRecipients();
    if (recipients == null || recipients.isEmpty()) {
      log.warn(
          "No DPO recipients configured; skipping break-glass alert delivery for reviewId={}",
          reviewId);
      return;
    }

    alertService.enqueueAlert(reviewId, occurredAt, () -> recipients);
  }
}
