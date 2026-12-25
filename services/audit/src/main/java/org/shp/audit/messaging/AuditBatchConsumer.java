package org.shp.audit.messaging;

import com.rabbitmq.client.Channel;
import io.opentelemetry.api.OpenTelemetry;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import org.bson.Document;
import org.shp.audit.app.AuditIntake;
import org.shp.data.mongo.MongoMessaging;
import org.shp.events.CloudEvent;
import org.shp.messaging.EventConsumers;
import org.shp.messaging.PoisonEventException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.support.AmqpHeaders;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.messaging.Message;
import org.springframework.messaging.support.MessageBuilder;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Audit intake for a batch of deliveries: one transaction writes the inbox markers, spool records
 * and pending projections of all of them, and a delivery is acknowledged only after that commit, so
 * a crash in between redelivers it and the inbox drops it. When the batch cannot be written, its
 * events are written one by one with the usual attempts, so only a bad one is dead-lettered.
 */
class AuditBatchConsumer {

  private static final Duration MAX_BACKOFF = Duration.ofSeconds(10);
  private static final Logger log = LoggerFactory.getLogger(AuditBatchConsumer.class);

  private final MongoTemplate mongo;
  private final TransactionTemplate tx;
  private final Clock clock;
  private final AuditIntake intake;
  private final int maxAttempts;
  private final Duration backoff;
  private final OpenTelemetry telemetry;

  AuditBatchConsumer(
      OpenTelemetry telemetry,
      MongoTemplate mongo,
      TransactionTemplate tx,
      Clock clock,
      AuditIntake intake,
      int maxAttempts,
      Duration backoff) {
    this.telemetry = telemetry;
    this.mongo = mongo;
    this.tx = tx;
    this.clock = clock;
    this.intake = intake;
    this.maxAttempts = maxAttempts;
    this.backoff = backoff;
  }

  /** A batch delivery in manual acknowledge mode: every message is acked or dead-lettered. */
  void receive(Message<Object> batch) {
    // Declared as Object: the function catalog empties a List<byte[]> while converting it.
    List<?> payloads = (List<?>) batch.getPayload();
    Channel channel = batch.getHeaders().get(AmqpHeaders.CHANNEL, Channel.class);
    List<?> headers = batch.getHeaders().get("amqp_batchedHeaders", List.class);
    List<Delivery> parsed = new ArrayList<>();
    for (int i = 0; i < payloads.size(); i++) {
      @SuppressWarnings("unchecked")
      Map<String, Object> own = (Map<String, Object>) headers.get(i);
      long tag = ((Number) own.get(AmqpHeaders.DELIVERY_TAG)).longValue();
      try {
        CloudEvent event =
            parse(MessageBuilder.withPayload((byte[]) payloads.get(i)).copyHeaders(own).build());
        if (event == null) {
          ack(channel, tag);
        } else {
          parsed.add(new Delivery(tag, event));
        }
      } catch (RuntimeException e) {
        deadLetter(channel, tag, e);
      }
    }
    try {
      store(parsed.stream().map(Delivery::event).toList());
    } catch (RuntimeException e) {
      log.warn(
          "Audit batch of {} events failed, writing them one by one: {}",
          parsed.size(),
          e.getClass().getSimpleName());
      storeEach(channel, parsed);
      return;
    }
    // Outside the try: a failing ack means redelivery, never a dead letter.
    parsed.forEach(d -> ack(channel, d.tag()));
  }

  void receiveOne(Message<byte[]> message) {
    CloudEvent event = parse(message);
    if (event != null) {
      store(List.of(event));
    }
  }

  private record Delivery(long tag, CloudEvent event) {}

  private void storeEach(Channel channel, List<Delivery> deliveries) {
    for (Delivery delivery : deliveries) {
      Duration wait = backoff;
      for (int attempt = 1; ; attempt++) {
        try {
          store(List.of(delivery.event()));
        } catch (RuntimeException e) {
          if (attempt >= maxAttempts || e instanceof PoisonEventException) {
            deadLetter(channel, delivery.tag(), e);
            break;
          }
          if (!pause(wait)) {
            return;
          }
          wait =
              wait.multipliedBy(2).compareTo(MAX_BACKOFF) < 0 ? wait.multipliedBy(2) : MAX_BACKOFF;
          continue;
        }
        ack(channel, delivery.tag());
        break;
      }
    }
  }

  /** False when the service is shutting down: what is not acknowledged is delivered again. */
  private static boolean pause(Duration wait) {
    try {
      Thread.sleep(wait);
      return true;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return false;
    }
  }

  /**
   * The shared envelope and schema checks, with one consume span per event, without handling.
   * Returns null for an event type that is not for this consumer.
   */
  private CloudEvent parse(Message<byte[]> message) {
    CloudEvent[] accepted = new CloudEvent[1];
    Consumer<Message<byte[]>> checks =
        EventConsumers.idempotent(
            telemetry,
            AuditIntake.CONSUMER,
            Set.of(AuditIntake.TYPE),
            (consumer, event, handler) -> {
              intake.verify(event);
              accepted[0] = event;
              return true;
            },
            event -> {});
    checks.accept(message);
    return accepted[0];
  }

  private void store(List<CloudEvent> events) {
    if (events.isEmpty()) {
      return;
    }
    MongoMessaging.inTransaction(
        tx,
        () -> {
          Map<String, CloudEvent> fresh = new LinkedHashMap<>();
          events.forEach(e -> fresh.putIfAbsent(AuditIntake.CONSUMER + "|" + e.id(), e));
          mongo
              .find(
                  Query.query(Criteria.where("_id").in(fresh.keySet())),
                  Document.class,
                  MongoMessaging.INBOX)
              .forEach(marker -> fresh.remove(marker.getString("_id")));
          if (!fresh.isEmpty()) {
            Date now = Date.from(clock.instant());
            mongo.insert(
                fresh.keySet().stream()
                    .map(key -> new Document("_id", key).append("processedAt", now))
                    .toList(),
                MongoMessaging.INBOX);
            intake.recordAll(List.copyOf(fresh.values()));
          }
          return null;
        });
    // Project only committed pending rows: repairs a crash between commit and projection without
    // ever projecting a rejected duplicate with different data.
    intake.projectPending(events.stream().map(CloudEvent::id).distinct().toList());
  }

  private static void ack(Channel channel, long tag) {
    try {
      channel.basicAck(tag, false);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static void deadLetter(Channel channel, long tag, RuntimeException cause) {
    // A poison message names only id, type and pointers; a MongoDB message can contain the
    // document.
    log.error(
        "Audit event dead-lettered: {}",
        cause instanceof PoisonEventException
            ? cause.getMessage()
            : cause.getClass().getSimpleName());
    try {
      channel.basicNack(tag, false, false);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }
}
