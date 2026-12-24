package org.shp.audit.messaging;

import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import org.shp.audit.app.BreakGlassAlertPublisher;
import org.shp.data.mongo.MongoOutbox;
import org.shp.events.CloudEvent;
import org.shp.events.CloudEvents;
import org.springframework.stereotype.Component;

/**
 * Writes {@code shp.audit.break-glass-alert.v1} into the audit transactional outbox so it commits
 * atomically with {@code break_glass_reviews} insertion and is relayed to RabbitMQ with routing key
 * {@code shp.audit.break-glass-alert.v1}.
 */
@Component
public class OutboxBreakGlassAlertPublisher implements BreakGlassAlertPublisher {

  public static final String EVENT_TYPE = "shp.audit.break-glass-alert.v1";

  private final MongoOutbox outbox;
  private final Clock clock;

  public OutboxBreakGlassAlertPublisher(MongoOutbox outbox, Clock clock) {
    this.outbox = outbox;
    this.clock = clock;
  }

  @Override
  public void publish(String reviewId, Instant occurredAt) {
    CloudEvent event =
        CloudEvents.create(
            "audit",
            EVENT_TYPE,
            "BreakGlassReview/" + reviewId,
            Map.of("reviewId", reviewId, "occurredAt", occurredAt.toString()),
            clock,
            null);
    outbox.add(event);
  }
}
