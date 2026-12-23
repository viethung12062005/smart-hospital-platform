package org.shp.messaging;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.shp.events.CloudEvent;
import org.shp.events.CloudEvents;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.cloud.stream.binder.test.InputDestination;
import org.springframework.cloud.stream.binder.test.TestChannelBinderConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.messaging.Message;
import org.springframework.messaging.support.MessageBuilder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Consumer behaviour through the real Spring Cloud Function / Stream path (test binder, no broker):
 * a full-envelope body must be handled whatever content type the publisher declared. The Python
 * services used to publish {@code application/cloudevents+json}, which makes Spring Cloud Function
 * unwrap the envelope so that the consumer saw no id/type and rejected every event.
 */
@SpringBootTest(
    classes = ConsumerContentTypeTest.App.class,
    properties = {
      "spring.cloud.function.definition=testIn",
      "spring.cloud.stream.default-binder=test",
      "spring.cloud.stream.bindings.testIn-in-0.destination=shp-events",
      "spring.cloud.stream.bindings.testIn-in-0.group=test-svc",
      "spring.cloud.stream.default.consumer.back-off-initial-interval=10",
      "spring.cloud.stream.default.consumer.back-off-max-interval=50"
    })
class ConsumerContentTypeTest {
  static final String BOOKED = "shp.scheduling.appointment-booked.v1";
  static final String CLOUDEVENTS_JSON = "application/cloudevents+json";
  static final String TRACE_PARENT = "00-0123456789abcdef0123456789abcdef-0123456789abcdef-01";

  @Autowired InputDestination input;
  @Autowired Recorder recorder;

  static CloudEvent booked() throws Exception {
    JsonNode data =
        CloudEvents.JSON.readTree(
            Files.readString(
                Path.of(
                    "../../../contracts/events/scheduling/appointment-booked.v1.example.json")));
    return CloudEvents.create(
        "scheduling", BOOKED, "Appointment/" + java.util.UUID.randomUUID(), data);
  }

  static CloudEvent withTraceParent(CloudEvent evt) {
    return new CloudEvent(
        evt.specVersion(),
        evt.id(),
        evt.source(),
        evt.type(),
        evt.subject(),
        evt.time(),
        evt.dataContentType(),
        evt.dataSchema(),
        TRACE_PARENT,
        evt.data());
  }

  private void send(CloudEvent event, String contentType) {
    input.send(
        MessageBuilder.withPayload(CloudEvents.toJson(event).getBytes(StandardCharsets.UTF_8))
            .setHeader("contentType", contentType)
            .setHeader("type", event.type())
            .build(),
        "shp-events");
  }

  @Test
  void consumerContinuesEnvelopeTrace() throws Exception {
    CloudEvent evt = withTraceParent(booked());
    send(evt, "application/json");
    await().atMost(Duration.ofSeconds(10)).until(() -> recorder.contexts.containsKey(evt.id()));
    SpanContext context = recorder.contexts.get(evt.id());
    assertThat(context.getTraceId()).isEqualTo(TRACE_PARENT.split("-")[1]);
    assertThat(context.getSpanId()).isNotEqualTo(TRACE_PARENT.split("-")[2]);
  }

  @Test
  void invalidTraceParentDoesNotRejectMessage() throws Exception {
    CloudEvent event = booked();
    ObjectNode body = CloudEvents.JSON.valueToTree(event);
    body.put("traceparent", "invalid");
    input.send(
        MessageBuilder.withPayload(CloudEvents.JSON.writeValueAsBytes(body))
            .setHeader("contentType", "application/json")
            .build(),
        "shp-events");
    await().atMost(Duration.ofSeconds(10)).until(() -> recorder.contexts.containsKey(event.id()));
    assertThat(recorder.contexts.get(event.id()).isValid()).isTrue();
  }

  @Test
  void applicationJsonEnvelopeIsHandled() throws Exception {
    CloudEvent evt = booked();
    send(evt, "application/json");
    await().atMost(Duration.ofSeconds(10)).until(() -> recorder.handled.contains(evt.id()));
  }

  @Test
  void cloudEventsJsonEnvelopeFromOlderPythonPublishersIsHandled() throws Exception {
    CloudEvent evt = withTraceParent(booked());
    send(evt, CLOUDEVENTS_JSON);
    await().atMost(Duration.ofSeconds(10)).until(() -> recorder.handled.contains(evt.id()));
    CloudEvent received = recorder.byId(evt.id());
    assertThat(received.specVersion()).isEqualTo(evt.specVersion());
    assertThat(received.id()).isEqualTo(evt.id());
    assertThat(received.source()).isEqualTo(evt.source());
    assertThat(received.type()).isEqualTo(evt.type());
    assertThat(received.subject()).isEqualTo(evt.subject());
    assertThat(received.time()).isEqualTo(evt.time());
    assertThat(received.dataContentType()).isEqualTo(evt.dataContentType());
    assertThat(received.dataSchema()).isEqualTo(evt.dataSchema());
    assertThat(received.traceParent()).isEqualTo(TRACE_PARENT);
    assertThat(received.data()).isEqualTo(evt.data());
  }

  @Test
  void cloudEventsJsonWithIdAndTypeInsideDataPayloadIsRebuiltFromHeaders() throws Exception {
    CloudEvent base = withTraceParent(booked());
    ObjectNode data = (ObjectNode) base.data().deepCopy();
    data.put("id", "payload-inner-id");
    data.put("type", "payload.inner.type");
    CloudEvent evt =
        new CloudEvent(
            base.specVersion(),
            base.id(),
            base.source(),
            base.type(),
            base.subject(),
            base.time(),
            base.dataContentType(),
            base.dataSchema(),
            base.traceParent(),
            data);
    send(evt, CLOUDEVENTS_JSON);
    await().atMost(Duration.ofSeconds(10)).until(() -> recorder.handled.contains(evt.id()));
    CloudEvent received = recorder.byId(evt.id());
    assertThat(received.specVersion()).isEqualTo(evt.specVersion());
    assertThat(received.id()).isEqualTo(evt.id());
    assertThat(received.source()).isEqualTo(evt.source());
    assertThat(received.type()).isEqualTo(evt.type());
    assertThat(received.subject()).isEqualTo(evt.subject());
    assertThat(received.time()).isEqualTo(evt.time());
    assertThat(received.dataContentType()).isEqualTo(evt.dataContentType());
    assertThat(received.dataSchema()).isEqualTo(evt.dataSchema());
    assertThat(received.traceParent()).isEqualTo(TRACE_PARENT);
    assertThat(received.data()).isEqualTo(data);
    assertThat(received.data().get("id").asString()).isEqualTo("payload-inner-id");
    assertThat(received.data().get("type").asString()).isEqualTo("payload.inner.type");
  }

  @Test
  void poisonEventIsAttemptedOnceAndOtherErrorsAreRetried() throws Exception {
    CloudEvent bad =
        CloudEvents.create(
            "scheduling",
            BOOKED,
            "Appointment/x",
            CloudEvents.JSON.readTree("{\"appointmentId\":\"nope\"}"));
    deliveries.set(0);
    send(bad, "application/json");
    CloudEvent failing = booked();
    recorder.failing = failing.id();
    send(failing, "application/json");
    await()
        .atMost(Duration.ofSeconds(20))
        .until(() -> recorder.attempts.getOrDefault(failing.id(), new AtomicInteger()).get() == 5);
    assertThat(recorder.attempts.get(bad.id())).isNull(); // rejected before the handler
    // 1 delivery for the poison event (no retry) + 5 for the failing one (retried)
    assertThat(deliveries.get()).isEqualTo(6);
  }

  static final AtomicInteger deliveries = new AtomicInteger();

  @SpringBootConfiguration
  @EnableAutoConfiguration
  @Import(TestChannelBinderConfiguration.class)
  static class App {
    @Bean
    Recorder recorder() {
      return new Recorder();
    }

    @Bean
    Consumer<Message<byte[]>> testIn(OpenTelemetry telemetry, Recorder recorder) {
      Inbox inbox =
          (consumer, event, handler) -> {
            handler.run();
            return true;
          };
      Consumer<Message<byte[]>> delegate =
          EventConsumers.idempotent(telemetry, "test-svc", Set.of(BOOKED), inbox, recorder::handle);
      return message -> {
        deliveries.incrementAndGet();
        delegate.accept(message);
      };
    }
  }

  static final class Recorder {
    final List<String> handled = new CopyOnWriteArrayList<>();
    final List<CloudEvent> seen = new CopyOnWriteArrayList<>();
    final Map<String, AtomicInteger> attempts = new ConcurrentHashMap<>();

    final Map<String, SpanContext> contexts = new ConcurrentHashMap<>();

    volatile String failing;

    CloudEvent byId(String id) {
      return seen.stream().filter(e -> id.equals(e.id())).findFirst().orElseThrow();
    }

    void handle(CloudEvent evt) {
      attempts.computeIfAbsent(evt.id(), k -> new AtomicInteger()).incrementAndGet();
      if (evt.id().equals(failing)) {
        throw new IllegalStateException("simulated failure");
      }
      contexts.put(evt.id(), Span.current().getSpanContext());
      handled.add(evt.id());
      seen.add(evt);
    }
  }
}
