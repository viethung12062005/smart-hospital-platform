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
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.Scope;
import io.opentelemetry.context.propagation.TextMapGetter;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.bson.Document;
import org.shp.audit.app.AuditIntake;
import org.shp.data.mongo.MongoMessaging;
import org.shp.events.CloudEvent;
import org.shp.events.CloudEvents;
import org.shp.events.EventSchemas;
import org.shp.messaging.PoisonEventException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.support.AmqpHeaders;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.dao.RecoverableDataAccessException;
import org.springframework.dao.TransientDataAccessResourceException;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.messaging.Message;
import org.springframework.messaging.MessageHeaders;
import org.springframework.messaging.support.MessageBuilder;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Audit intake for a batch of deliveries: one transaction writes the inbox markers, spool records
 * and pending projections of all of them, and a delivery is acknowledged only after that commit, so
 * a crash in between redelivers it and the inbox drops it.
 *
 * <p>When a batch fails on a single-event fault, its events are written one by one with the usual
 * attempts (bounded by {@code maxBatchDuration}, well below RabbitMQ's 30-minute ack timeout), so
 * only a bad event is dead-lettered. A connection-wide MongoDB failure is retried in process with a
 * growing pause, so a MongoDB restart does not use up the quorum queue delivery limit; only when it
 * outlasts {@code maxBatchDuration} are the unprocessed deliveries requeued.
 */
class AuditBatchConsumer {

  static final Duration DEFAULT_MAX_BATCH_DURATION = Duration.ofMinutes(2);
  private static final Duration MAX_BACKOFF = Duration.ofSeconds(10);

  /** MongoDB command error codes indicating server/replica-set unavailability, not a bad event. */
  private static final Set<Integer> SERVER_OUTAGE_CODES =
      Set.of(6, 7, 89, 91, 189, 262, 10107, 11600, 11602, 13435, 13436);

  private static final List<String> ENVELOPE_ATTRIBUTES =
      List.of(
          "specversion",
          "id",
          "source",
          "type",
          "subject",
          "time",
          "datacontenttype",
          "dataschema",
          "traceparent");

  private static final TextMapGetter<Map<String, String>> TRACE_GETTER =
      new TextMapGetter<>() {
        @Override
        public Iterable<String> keys(Map<String, String> carrier) {
          return carrier.keySet();
        }

        @Override
        public String get(Map<String, String> carrier, String key) {
          return carrier == null ? null : carrier.get(key);
        }
      };

  private static final Logger log = LoggerFactory.getLogger(AuditBatchConsumer.class);

  private final MongoTemplate mongo;
  private final TransactionTemplate tx;
  private final Clock clock;
  private final AuditIntake intake;
  private final int maxAttempts;
  private final Duration backoff;
  private final Duration maxBatchDuration;
  private final Tracer tracer;
  private final CountDownLatch stopping = new CountDownLatch(1);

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
    this.tracer = telemetry.getTracer("org.shp.messaging");
    this.mongo = mongo;
    this.tx = tx;
    this.clock = clock;
    this.intake = intake;
    this.maxAttempts = maxAttempts;
    this.backoff = backoff;
    this.maxBatchDuration = maxBatchDuration;
  }

  /**
   * Ends every pause at once. The context publishes this before it stops the listener container, so
   * a consumer waiting out a MongoDB outage returns and leaves its deliveries unacknowledged.
   */
  @EventListener(ContextClosedEvent.class)
  void shutDown() {
    stopping.countDown();
  }

  /**
   * A batch delivery in manual acknowledge mode: every message is acked, requeued or dead-lettered.
   */
  void receive(Message<Object> batch) {
    // Declared as Object: the function catalog empties a List<byte[]> while converting it.
    List<?> payloads = (List<?>) batch.getPayload();
    Channel channel = batch.getHeaders().get(AmqpHeaders.CHANNEL, Channel.class);
    List<?> headers = batch.getHeaders().get("amqp_batchedHeaders", List.class);
    Acknowledger acks = new Acknowledger(channel);
    boolean done = false;
    try {
      headers.forEach(own -> acks.unsettled.add(deliveryTag(own)));
      settle(payloads, headers, acks);
      done = true;
    } catch (RuntimeException e) {
      // Not rethrown: the listener container would reject some exception types without requeue.
      log.error("Audit batch not settled, requeuing: {}", e.getClass().getSimpleName());
    } finally {
      if (!done) {
        requeueUnsettled(acks);
      }
    }
  }

  /**
   * In manual acknowledge mode nobody else settles the deliveries of a failed batch: on a channel
   * that is still open they would stay unacknowledged until the broker's ack timeout. On shutdown
   * nothing is sent: the broker redelivers when the channel closes, and a requeue now would come
   * straight back, using up the delivery limit.
   */
  private void requeueUnsettled(Acknowledger acks) {
    if (!pause(backoff)) {
      return;
    }
    try {
      // One by one: the broker closes the channel over a tag that is already settled.
      for (long tag : List.copyOf(acks.unsettled)) {
        acks.requeue(tag);
      }
    } catch (RuntimeException e) {
      // The channel is gone: the broker redelivers by itself.
      log.warn("Audit batch requeue not sent: {}", e.getClass().getSimpleName());
    }
  }

  private static long deliveryTag(Object headers) {
    return ((Number) ((Map<?, ?>) headers).get(AmqpHeaders.DELIVERY_TAG)).longValue();
  }

  private void settle(List<?> payloads, List<?> headers, Acknowledger acks) {
    long deadlineNanos = System.nanoTime() + maxBatchDuration.toNanos();
    List<Delivery> parsed = new ArrayList<>();
    try {
      for (int i = 0; i < payloads.size(); i++) {
        @SuppressWarnings("unchecked")
        Map<String, Object> own = (Map<String, Object>) headers.get(i);
        long tag = deliveryTag(own);
        try {
          CloudEvent event =
              parseAndValidate(
                  MessageBuilder.withPayload((byte[]) payloads.get(i)).copyHeaders(own).build());
          if (event != null) {
            Span span = startConsumeSpan(event);
            try {
              intake.verify(event);
            } catch (RuntimeException e) {
              span.setStatus(StatusCode.ERROR);
              span.end();
              throw e;
            }
            parsed.add(new Delivery(tag, event, span));
            continue;
          }
        } catch (RuntimeException e) {
          deadLetter(acks, tag, e);
          continue;
        }
        // An ignored event. Outside the try: a failing ack means redelivery, never a dead letter.
        acks.ack(tag);
      }
      if (parsed.isEmpty()) {
        return;
      }
      Outcome outcome;
      try {
        outcome = storeThroughOutage(parsed.stream().map(Delivery::event).toList(), deadlineNanos);
      } catch (RuntimeException e) {
        if (System.nanoTime() >= deadlineNanos) {
          log.warn(
              "Audit batch of {} events exceeded time limit before fallback, requeuing",
              parsed.size());
          finishAllError(parsed);
          requeueAll(acks, parsed);
          return;
        }
        log.warn(
            "Audit batch of {} events failed, writing them one by one: {}",
            parsed.size(),
            e.getClass().getSimpleName());
        storeEach(acks, parsed, deadlineNanos);
        return;
      }
      if (outcome != Outcome.COMMITTED) {
        finishAllError(parsed);
        if (outcome == Outcome.OUTAGE) {
          requeueAll(acks, parsed);
        }
        return;
      }
      // Outside the try: a failing ack means redelivery, never a dead letter.
      for (Delivery delivery : parsed) {
        acks.ack(delivery.tag());
        delivery.finishOk();
      }
    } finally {
      // Guarantees every started span ends (marked ERROR if it did not complete cleanly).
      finishAllError(parsed);
    }
  }

  void receiveOne(Message<byte[]> message) {
    CloudEvent event = parseAndValidate(message);
    if (event == null) {
      return;
    }
    Span span = startConsumeSpan(event);
    Scope scope = span.makeCurrent();
    try {
      intake.verify(event);
      store(List.of(event));
    } catch (RuntimeException | Error e) {
      span.setStatus(StatusCode.ERROR);
      throw e;
    } finally {
      scope.close();
      span.end();
    }
  }

  private static final class Delivery {
    private final long tag;
    private final CloudEvent event;
    private final Span span;
    private boolean finished;

    Delivery(long tag, CloudEvent event, Span span) {
      this.tag = tag;
      this.event = event;
      this.span = span;
    }

    long tag() {
      return tag;
    }

    CloudEvent event() {
      return event;
    }

    Span span() {
      return span;
    }

    void finishOk() {
      if (!finished) {
        finished = true;
        span.end();
      }
    }

    void finishError() {
      if (!finished) {
        finished = true;
        span.setStatus(StatusCode.ERROR);
        span.end();
      }
    }
  }

  private static void finishAllError(List<Delivery> deliveries) {
    for (Delivery delivery : deliveries) {
      delivery.finishError();
    }
  }

  private void storeEach(Acknowledger acks, List<Delivery> deliveries, long deadlineNanos) {
    for (int i = 0; i < deliveries.size(); i++) {
      if (System.nanoTime() >= deadlineNanos) {
        log.warn(
            "Audit batch time limit reached after {} of {} events, requeuing remaining",
            i,
            deliveries.size());
        List<Delivery> remaining = deliveries.subList(i, deliveries.size());
        finishAllError(remaining);
        requeueAll(acks, remaining);
        return;
      }
      Delivery delivery = deliveries.get(i);
      Duration wait = backoff;
      for (int attempt = 1; ; attempt++) {
        try {
          Outcome outcome;
          Scope scope = delivery.span().makeCurrent();
          try {
            outcome = storeThroughOutage(List.of(delivery.event()), deadlineNanos);
          } finally {
            scope.close();
          }
          if (outcome != Outcome.COMMITTED) {
            List<Delivery> remaining = deliveries.subList(i, deliveries.size());
            finishAllError(remaining);
            if (outcome == Outcome.OUTAGE) {
              requeueAll(acks, remaining);
            }
            return;
          }
        } catch (RuntimeException e) {
          if (attempt >= maxAttempts || e instanceof PoisonEventException) {
            delivery.finishError();
            deadLetter(acks, delivery.tag(), e);
            break;
          }
          long remainingNanos = deadlineNanos - System.nanoTime();
          if (remainingNanos <= wait.toNanos()) {
            log.warn(
                "Audit batch time limit reached during retry of event {} of {}, requeuing"
                    + " remaining",
                i + 1,
                deliveries.size());
            List<Delivery> remaining = deliveries.subList(i, deliveries.size());
            finishAllError(remaining);
            requeueAll(acks, remaining);
            return;
          }
          if (!pause(wait)) {
            return;
          }
          wait = longer(wait);
          continue;
        }
        acks.ack(delivery.tag());
        delivery.finishOk();
        break;
      }
    }
  }

  /**
   * Recognizes MongoDB connectivity, timeout, failover and session-start failures so a storage
   * outage is waited out instead of isolating or dead-lettering healthy events one by one.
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

  private enum Outcome {
    COMMITTED,
    /** MongoDB was still unavailable at the batch deadline. */
    OUTAGE,
    SHUTDOWN
  }

  /**
   * Stores the events, retrying a connection-wide MongoDB failure with a growing pause until the
   * batch deadline. Repeating a store whose commit result is unknown is safe: the inbox drops what
   * was already written. Any other failure is thrown.
   */
  private Outcome storeThroughOutage(List<CloudEvent> events, long deadlineNanos) {
    Duration wait = backoff;
    while (true) {
      try {
        store(events);
        return Outcome.COMMITTED;
      } catch (RuntimeException e) {
        if (!isConnectionWideFailure(e)) {
          throw e;
        }
        long remainingNanos = deadlineNanos - System.nanoTime();
        log.warn(
            "MongoDB unavailable for {} audit events ({}), {}",
            events.size(),
            e.getClass().getSimpleName(),
            remainingNanos > 0 ? "retrying" : "requeuing unprocessed deliveries");
        if (remainingNanos <= 0) {
          return Outcome.OUTAGE;
        }
        if (!pause(Duration.ofNanos(Math.min(wait.toNanos(), remainingNanos)))) {
          return Outcome.SHUTDOWN;
        }
        wait = longer(wait);
      }
    }
  }

  private static Duration longer(Duration wait) {
    Duration doubled = wait.multipliedBy(2);
    return doubled.compareTo(MAX_BACKOFF) < 0 ? doubled : MAX_BACKOFF;
  }

  /** False when the service is shutting down: what is not acknowledged is delivered again. */
  private boolean pause(Duration wait) {
    try {
      return !stopping.await(wait.toNanos(), TimeUnit.NANOSECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return false;
    }
  }

  /**
   * Parses and validates the CloudEvent envelope and schema. Returns {@code null} for an event type
   * not handled by this consumer. Never places an unvalidated event id into the thrown exception.
   */
  private CloudEvent parseAndValidate(Message<byte[]> message) {
    CloudEvent event = parseEnvelope(message);
    if (event.id() == null || event.type() == null) {
      throw new PoisonEventException("<invalid>", "<invalid>", List.of("envelope"));
    }
    if (!AuditIntake.TYPE.equals(event.type())) {
      return null;
    }
    List<String> errors = EventSchemas.validate(event);
    if (!errors.isEmpty()) {
      throw new PoisonEventException(
          AuditIntake.safeId(event.id()), AuditIntake.TYPE, locations(errors));
    }
    return event;
  }

  private Span startConsumeSpan(CloudEvent event) {
    Context parent =
        W3CTraceContextPropagator.getInstance()
            .extract(
                Context.root(),
                event.traceParent() == null ? Map.of() : Map.of("traceparent", event.traceParent()),
                TRACE_GETTER);
    return tracer
        .spanBuilder("event.consume")
        .setParent(parent)
        .setSpanKind(SpanKind.CONSUMER)
        .startSpan();
  }

  private static CloudEvent parseEnvelope(Message<byte[]> message) {
    try {
      String body = new String(message.getPayload(), StandardCharsets.UTF_8);
      JsonNode node = CloudEvents.JSON.readTree(body);
      if (node != null
          && node.isObject()
          && node.hasNonNull("specversion")
          && node.hasNonNull("id")
          && node.hasNonNull("type")) {
        return parseObjectNode((ObjectNode) node);
      }
      ObjectNode rebuilt = rebuildEnvelope(message.getHeaders(), node);
      if (rebuilt != null) {
        return parseObjectNode(rebuilt);
      }
      return CloudEvents.parse(body);
    } catch (RuntimeException e) {
      throw new PoisonEventException(e);
    }
  }

  private static CloudEvent parseObjectNode(ObjectNode envelope) {
    JsonNode trace = envelope.get("traceparent");
    if (trace != null
        && (!trace.isString()
            || !trace.asString().matches("00-[0-9a-f]{32}-[0-9a-f]{16}-[0-9a-f]{2}"))) {
      envelope.remove("traceparent");
    }
    return CloudEvents.parse(CloudEvents.JSON.writeValueAsString(envelope));
  }

  private static ObjectNode rebuildEnvelope(MessageHeaders headers, JsonNode data) {
    ObjectNode envelope = CloudEvents.JSON.createObjectNode();
    for (String attribute : ENVELOPE_ATTRIBUTES) {
      Object value = firstHeader(headers, attribute);
      if (value != null) {
        envelope.put(attribute, value.toString());
      }
    }
    if (!envelope.hasNonNull("id") || !envelope.hasNonNull("type")) {
      return null;
    }
    if (data != null) {
      envelope.set("data", data);
    }
    return envelope;
  }

  private static Object firstHeader(MessageHeaders headers, String attribute) {
    for (String prefix : List.of("ce_", "ce-")) {
      Object value = headers.get(prefix + attribute);
      if (value != null) {
        return value;
      }
    }
    return null;
  }

  /** "data /patientId: ..." → "data /patientId": drop the message part that may contain values. */
  private static List<String> locations(List<String> errors) {
    return errors.stream()
        .map(e -> e.contains(":") ? e.substring(0, e.indexOf(':')) : e)
        .distinct()
        .toList();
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

  /** Settles the deliveries of one batch and keeps the tags that are still unacknowledged. */
  private static final class Acknowledger {
    private final Channel channel;
    private final Set<Long> unsettled = new LinkedHashSet<>();

    Acknowledger(Channel channel) {
      this.channel = channel;
    }

    void ack(long tag) {
      try {
        channel.basicAck(tag, false);
      } catch (IOException e) {
        throw new UncheckedIOException(e);
      }
      unsettled.remove(tag);
    }

    void requeue(long tag) {
      nack(tag, true);
    }

    void reject(long tag) {
      nack(tag, false);
    }

    private void nack(long tag, boolean requeue) {
      try {
        channel.basicNack(tag, false, requeue);
      } catch (IOException e) {
        throw new UncheckedIOException(e);
      }
      unsettled.remove(tag);
    }
  }

  /**
   * Hands unprocessed deliveries back to the broker so the channel is never held past RabbitMQ's
   * 30-minute ack timeout. Up to RabbitMQ 4.2 a quorum queue counts each such requeue against its
   * delivery limit (default 20, not overridden by {@code messaging.properties}).
   */
  private static void requeueAll(Acknowledger acks, List<Delivery> deliveries) {
    for (Delivery delivery : deliveries) {
      acks.requeue(delivery.tag());
    }
  }

  private static void deadLetter(Acknowledger acks, long tag, RuntimeException cause) {
    // A poison message built by parseAndValidate or AuditIntake.verify carries only a validated
    // UUID (or "<invalid>"), known event type and field pointers; a MongoDB message can contain
    // the document.
    log.error(
        "Audit event dead-lettered: {}",
        cause instanceof PoisonEventException
            ? cause.getMessage()
            : cause.getClass().getSimpleName());
    acks.reject(tag);
  }
}
