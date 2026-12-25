package org.shp.audit.messaging;

import com.mongodb.MongoCommandException;
import com.mongodb.MongoException;
import com.mongodb.MongoExecutionTimeoutException;
import com.mongodb.MongoInterruptedException;
import com.mongodb.MongoNodeIsRecoveringException;
import com.mongodb.MongoNotPrimaryException;
import com.mongodb.MongoServerUnavailableException;
import com.mongodb.MongoSocketException;
import com.mongodb.MongoTimeoutException;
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
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.dao.RecoverableDataAccessException;
import org.springframework.dao.TransientDataAccessResourceException;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.messaging.Message;
import org.springframework.messaging.support.MessageBuilder;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Audit intake for a batch of deliveries: one transaction writes the inbox markers, spool records
 * and pending projections of all of them, and a delivery is acknowledged only after that commit, so
 * a crash in between redelivers it and the inbox drops it.
 *
 * <p>When a batch fails on a single-event fault, its events are written one by one with the usual
 * attempts (bounded by {@code maxBatchDuration}, well below RabbitMQ's 30-minute ack timeout), so
 * only a bad event is dead-lettered. A connection-wide MongoDB failure stops the batch at once and
 * requeues every unprocessed delivery instead of isolating or dead-lettering healthy events.
 */
class AuditBatchConsumer {

  static final Duration DEFAULT_MAX_BATCH_DURATION = Duration.ofMinutes(2);
  private static final Duration MAX_BACKOFF = Duration.ofSeconds(10);

  /** MongoDB command error codes indicating server/replica-set unavailability, not a bad event. */
  private static final Set<Integer> SERVER_OUTAGE_CODES =
      Set.of(6, 7, 89, 91, 189, 262, 10107, 11600, 11602, 13435, 13436);

  private static final Logger log = LoggerFactory.getLogger(AuditBatchConsumer.class);

  private final MongoTemplate mongo;
  private final TransactionTemplate tx;
  private final Clock clock;
  private final AuditIntake intake;
  private final int maxAttempts;
  private final Duration backoff;
  private final Duration maxBatchDuration;
  private final OpenTelemetry telemetry;

  AuditBatchConsumer(
      OpenTelemetry telemetry,
      MongoTemplate mongo,
      TransactionTemplate tx,
      Clock clock,
      AuditIntake intake,
      int maxAttempts,
      Duration backoff) {
    this(telemetry, mongo, tx, clock, intake, maxAttempts, backoff, DEFAULT_MAX_BATCH_DURATION);
  }

  AuditBatchConsumer(
      OpenTelemetry telemetry,
      MongoTemplate mongo,
      TransactionTemplate tx,
      Clock clock,
      AuditIntake intake,
      int maxAttempts,
      Duration backoff,
      Duration maxBatchDuration) {
    this.telemetry = telemetry;
    this.mongo = mongo;
    this.tx = tx;
    this.clock = clock;
    this.intake = intake;
    this.maxAttempts = maxAttempts;
    this.backoff = backoff;
    this.maxBatchDuration = maxBatchDuration;
  }

  /**
   * A batch delivery in manual acknowledge mode: every message is acked, requeued or dead-lettered.
   */
  void receive(Message<Object> batch) {
    long deadlineNanos = System.nanoTime() + maxBatchDuration.toNanos();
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
    if (parsed.isEmpty()) {
      return;
    }
    long attemptStartNanos = System.nanoTime();
    try {
      store(parsed.stream().map(Delivery::event).toList());
    } catch (RuntimeException e) {
      if (isConnectionWideFailure(e)) {
        log.warn(
            "Audit batch of {} events stopped on MongoDB outage ({}), requeuing unprocessed"
                + " deliveries",
            parsed.size(),
            e.getClass().getSimpleName());
        if (pauseBeforeRequeue(attemptStartNanos, deadlineNanos)) {
          requeueAll(channel, parsed);
        }
        return;
      }
      if (System.nanoTime() >= deadlineNanos) {
        log.warn(
            "Audit batch of {} events exceeded time limit before fallback, requeuing",
            parsed.size());
        requeueAll(channel, parsed);
        return;
      }
      log.warn(
          "Audit batch of {} events failed, writing them one by one: {}",
          parsed.size(),
          e.getClass().getSimpleName());
      storeEach(channel, parsed, deadlineNanos);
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

  private void storeEach(Channel channel, List<Delivery> deliveries, long deadlineNanos) {
    for (int i = 0; i < deliveries.size(); i++) {
      if (System.nanoTime() >= deadlineNanos) {
        log.warn(
            "Audit batch time limit reached after {} of {} events, requeuing remaining",
            i,
            deliveries.size());
        requeueAll(channel, deliveries.subList(i, deliveries.size()));
        return;
      }
      Delivery delivery = deliveries.get(i);
      Duration wait = backoff;
      for (int attempt = 1; ; attempt++) {
        long attemptStartNanos = System.nanoTime();
        try {
          store(List.of(delivery.event()));
        } catch (RuntimeException e) {
          if (isConnectionWideFailure(e)) {
            log.warn(
                "Audit batch stopped on MongoDB outage ({}) at event {} of {}, requeuing remaining",
                e.getClass().getSimpleName(),
                i + 1,
                deliveries.size());
            if (pauseBeforeRequeue(attemptStartNanos, deadlineNanos)) {
              requeueAll(channel, deliveries.subList(i, deliveries.size()));
            }
            return;
          }
          if (attempt >= maxAttempts || e instanceof PoisonEventException) {
            deadLetter(channel, delivery.tag(), e);
            break;
          }
          long remainingNanos = deadlineNanos - System.nanoTime();
          if (remainingNanos <= wait.toNanos()) {
            log.warn(
                "Audit batch time limit reached during retry of event {} of {}, requeuing"
                    + " remaining",
                i + 1,
                deliveries.size());
            requeueAll(channel, deliveries.subList(i, deliveries.size()));
            return;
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

  /**
   * Recognizes MongoDB connectivity, timeout, failover and session-start failures so a storage
   * outage stops the batch instead of isolating or dead-lettering healthy events one by one.
   */
  static boolean isConnectionWideFailure(Throwable e) {
    for (Throwable t = e; t != null; t = t.getCause()) {
      if (t instanceof DataAccessResourceFailureException
          || t instanceof TransientDataAccessResourceException
          || t instanceof QueryTimeoutException
          || t instanceof RecoverableDataAccessException
          || t instanceof CannotCreateTransactionException
          || t instanceof MongoTimeoutException
          || t instanceof MongoSocketException
          || t instanceof MongoServerUnavailableException
          || t instanceof MongoNotPrimaryException
          || t instanceof MongoNodeIsRecoveringException
          || t instanceof MongoExecutionTimeoutException
          || t instanceof MongoInterruptedException) {
        return true;
      }
      if (t instanceof MongoCommandException cmd && SERVER_OUTAGE_CODES.contains(cmd.getCode())) {
        return true;
      }
      if (t instanceof MongoException m
          && (m.hasErrorLabel(MongoException.TRANSIENT_TRANSACTION_ERROR_LABEL)
              || m.hasErrorLabel(MongoException.UNKNOWN_TRANSACTION_COMMIT_RESULT_LABEL)
              || m.hasErrorLabel("RetryableWriteError"))) {
        return true;
      }
    }
    return false;
  }

  /**
   * Brief pause before requeuing after a fast connection error (e.g. connection refused in 1 ms) so
   * a short MongoDB restart does not spin through RabbitMQ 4's quorum queue delivery limit (20) in
   * milliseconds. Returns false if interrupted for shutdown (caller leaves deliveries unacked).
   */
  private boolean pauseBeforeRequeue(long attemptStartNanos, long deadlineNanos) {
    long elapsed = System.nanoTime() - attemptStartNanos;
    long want = backoff.toNanos() - elapsed;
    long remaining = deadlineNanos - System.nanoTime();
    long pauseNanos = Math.min(want, remaining);
    if (pauseNanos <= 0) {
      return true;
    }
    return pause(Duration.ofNanos(pauseNanos));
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

  /**
   * Hands unprocessed deliveries back to the broker immediately so the channel is never held past
   * RabbitMQ's 30-minute ack timeout. RabbitMQ quorum queues have no way to requeue a delivered
   * message without incrementing {@code x-delivery-count}; because {@code messaging.properties}
   * does not override {@code x-delivery-limit}, RabbitMQ 4's default limit (20) applies during a
   * sustained outage.
   */
  private static void requeueAll(Channel channel, List<Delivery> deliveries) {
    try {
      for (Delivery delivery : deliveries) {
        channel.basicNack(delivery.tag(), false, true);
      }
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
