package org.shp.messaging;

import io.opentelemetry.api.GlobalOpenTelemetry;
import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.Scope;
import io.opentelemetry.context.propagation.TextMapGetter;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import org.shp.events.CloudEvent;
import org.shp.events.CloudEvents;
import org.shp.events.EventSchemas;
import org.springframework.messaging.Message;
import org.springframework.messaging.MessageHeaders;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Build consumers for Spring Cloud Stream per 13-events §1.1: parse + validate the schema, skip
 * unregistered types, process exactly once through the inbox. Handler throws exception → binder
 * does not ack → redelivery, more than 5 times → DLQ.
 *
 * <pre>{@code
 * @Bean
 * Consumer<Message<byte[]>> appointmentEvents(PostgresInbox inbox, ReminderService reminders) {
 *   return EventConsumers.idempotent("notification", Set.of("shp.scheduling.appointment-booked.v1"),
 *       inbox::handleOnce, reminders::onBooked);
 * }
 * }</pre>
 */
public final class EventConsumers {
  private EventConsumers() {}

  /**
   * Tracks the highest processed event version per subject so stale out-of-order events can be
   * skipped.
   */
  public interface VersionTracker {
    long lastProcessedVersion(String subject);

    void recordVersion(String subject, long version);
  }

  public static Consumer<Message<byte[]>> idempotent(
      String consumer, Set<String> types, Inbox inbox, Consumer<CloudEvent> handler) {
    return idempotent(consumer, types, inbox, null, handler);
  }

  public static Consumer<Message<byte[]>> idempotent(
      String consumer,
      Set<String> types,
      Inbox inbox,
      VersionTracker versionTracker,
      Consumer<CloudEvent> handler) {
    return idempotent(GlobalOpenTelemetry.get(), consumer, types, inbox, versionTracker, handler);
  }

  public static Consumer<Message<byte[]>> idempotent(
      OpenTelemetry telemetry,
      String consumer,
      Set<String> types,
      Inbox inbox,
      Consumer<CloudEvent> handler) {
    return idempotent(telemetry, consumer, types, inbox, null, handler);
  }

  public static Consumer<Message<byte[]>> idempotent(
      OpenTelemetry telemetry,
      String consumer,
      Set<String> types,
      Inbox inbox,
      VersionTracker versionTracker,
      Consumer<CloudEvent> handler) {
    var tracer = telemetry.getTracer("org.shp.messaging");
    Set<String> accepted = Set.copyOf(types);
    return message -> {
      CloudEvent event = parse(message);
      if (event.id() == null || event.type() == null) {
        throw new PoisonEventException(event.id(), event.type(), List.of("envelope"));
      }
      if (!accepted.contains(event.type())) {
        return; // not this consumer's job
      }
      List<String> errors = EventSchemas.validate(event);
      if (!errors.isEmpty()) {
        throw new PoisonEventException(event.id(), event.type(), locations(errors));
      }
      Context parent =
          W3CTraceContextPropagator.getInstance()
              .extract(
                  Context.root(),
                  event.traceParent() == null
                      ? Map.of()
                      : Map.of("traceparent", event.traceParent()),
                  TRACE_GETTER);
      Span span =
          tracer
              .spanBuilder("event.consume")
              .setParent(parent)
              .setSpanKind(SpanKind.CONSUMER)
              .startSpan();
      Scope scope = span.makeCurrent();
      try {
        inbox.handleOnce(
            consumer,
            event,
            () -> {
              if (versionTracker != null && event.subject() != null) {
                Long version = extractVersion(event);
                if (version != null) {
                  if (version <= versionTracker.lastProcessedVersion(event.subject())) {
                    return;
                  }
                  handler.accept(event);
                  versionTracker.recordVersion(event.subject(), version);
                  return;
                }
              }
              handler.accept(event);
            });
      } catch (RuntimeException | Error e) {
        span.setStatus(StatusCode.ERROR);
        throw e;
      } finally {
        scope.close();
        span.end();
      }
    };
  }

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

  private static CloudEvent parseEnvelope(ObjectNode envelope) {
    JsonNode trace = envelope.get("traceparent");
    if (trace != null
        && (!trace.isString()
            || !trace.asString().matches("00-[0-9a-f]{32}-[0-9a-f]{16}-[0-9a-f]{2}"))) {
      envelope.remove("traceparent");
    }
    return CloudEvents.parse(CloudEvents.JSON.writeValueAsString(envelope));
  }

  private static Long extractVersion(CloudEvent event) {
    JsonNode data = event.data();
    if (data == null) {
      return null;
    }
    JsonNode versionNode = data.get("version");
    if (versionNode == null || !versionNode.isNumber()) {
      return null;
    }
    return versionNode.longValue();
  }

  private static CloudEvent parse(Message<byte[]> message) {
    try {
      String body = new String(message.getPayload(), StandardCharsets.UTF_8);
      JsonNode node = CloudEvents.JSON.readTree(body);
      if (node != null
          && node.isObject()
          && node.hasNonNull("specversion")
          && node.hasNonNull("id")
          && node.hasNonNull("type")) {
        return parseEnvelope((ObjectNode) node);
      }
      // Messages published with content type application/cloudevents+json (older Python
      // publishers): Spring Cloud Function has already moved the envelope attributes into
      // ce_* headers and left only the data as payload. Rebuild the envelope from them.
      ObjectNode rebuilt = rebuildEnvelope(message.getHeaders(), node);
      if (rebuilt != null) {
        return parseEnvelope(rebuilt);
      }
      return CloudEvents.parse(body);
    } catch (RuntimeException e) {
      throw new PoisonEventException(e);
    }
  }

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
}
