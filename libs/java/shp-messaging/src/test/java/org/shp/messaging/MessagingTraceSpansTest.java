package org.shp.messaging;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.TraceFlags;
import io.opentelemetry.api.trace.TraceState;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SpanExporter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.shp.events.CloudEvent;
import org.shp.events.CloudEvents;
import org.shp.events.EventPublisher;
import org.springframework.amqp.core.AmqpAdmin;
import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.cloud.stream.function.StreamBridge;
import org.springframework.context.annotation.Bean;
import org.springframework.messaging.support.MessageBuilder;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.rabbitmq.RabbitMQContainer;
import org.testcontainers.utility.DockerImageName;
import tools.jackson.databind.JsonNode;

/**
 * NFR-O1 over RabbitMQ: one publish is one producer span and carries its W3C context in the AMQP
 * header; the Spring Integration and Spring Cloud Function wrappers of the same call add no spans.
 */
@SpringBootTest(
    classes = MessagingTraceSpansTest.App.class,
    properties = {
      "management.tracing.export.enabled=true",
      "management.opentelemetry.tracing.export.schedule-delay=100ms",
      "spring.cloud.function.definition=traceIn",
      "spring.cloud.stream.bindings.traceIn-in-0.destination=shp-events",
      "spring.cloud.stream.bindings.traceIn-in-0.group=trace-svc",
      "spring.cloud.stream.rabbit.bindings.traceIn-in-0.consumer.binding-routing-key="
          + MessagingTraceSpansTest.BOOKED
    })
@Testcontainers
class MessagingTraceSpansTest {
  static final String BOOKED = "shp.scheduling.appointment-booked.v1";
  static final String DLQ = "shp-events.trace-svc.dlq";

  static final List<SpanData> SPANS = new CopyOnWriteArrayList<>();

  @Container @ServiceConnection
  static final RabbitMQContainer RABBIT =
      new RabbitMQContainer(
          DockerImageName.parse(
                  System.getenv().getOrDefault("SHP_TEST_RABBITMQ_IMAGE", "rabbitmq:4-management"))
              .asCompatibleSubstituteFor("rabbitmq"));

  @Autowired EventPublisher publisher;
  @Autowired StreamBridge bridge;
  @Autowired RabbitTemplate rabbit;
  @Autowired AmqpAdmin admin;
  @Autowired SdkTracerProvider tracerProvider;
  @Autowired Map<String, SpanContext> handled;

  @Test
  void onePublishIsOneProducerSpanWithItsContextOnTheWire() throws Exception {
    Queue tap = new Queue("trace-tap-" + UUID.randomUUID(), true, false, false);
    admin.declareQueue(tap);
    admin.declareBinding(
        new Binding(tap.getName(), Binding.DestinationType.QUEUE, "shp-events", BOOKED, null));
    SpanContext parent =
        SpanContext.create(
            "4bf92f3577b34da6a3ce929d0e0e4736",
            "00f067aa0ba902b7",
            TraceFlags.getSampled(),
            TraceState.getDefault());
    JsonNode data =
        CloudEvents.JSON.readTree(
            Files.readString(
                Path.of(
                    "../../../contracts/events/scheduling/appointment-booked.v1.example.json")));
    CloudEvent event;
    var scope = Span.wrap(parent).makeCurrent();
    try {
      event = CloudEvents.create("scheduling", BOOKED, "Appointment/" + UUID.randomUUID(), data);
    } finally {
      scope.close();
    }
    SPANS.clear();

    publisher.publish(event); // as the outbox relay does: no current span

    Message wire =
        await()
            .atMost(Duration.ofSeconds(20))
            .until(() -> rabbit.receive(tap.getName()), m -> m != null);
    await().atMost(Duration.ofSeconds(20)).until(() -> handled.containsKey(event.id()));
    // the envelope still links the consumer to the request that created the event
    assertThat(handled.get(event.id()).getTraceId()).isEqualTo(parent.getTraceId());
    // flush and wait for the broker-side consumer span to be exported
    awaitConsumerReceiveSpan();
    assertThat(SPANS)
        .extracting(SpanData::getName)
        .noneMatch(n -> n.startsWith("streamBridge") || n.endsWith(" process"));
    assertThat(SPANS).filteredOn(s -> s.getKind() == SpanKind.PRODUCER).hasSize(1);
    SpanData producer =
        SPANS.stream().filter(s -> s.getKind() == SpanKind.PRODUCER).findFirst().orElseThrow();
    String header = wire.getMessageProperties().getHeader("traceparent");
    assertThat(header).contains(producer.getTraceId()).contains(producer.getSpanId());
    // the broker-side consumer span continues the producer's trace through that header
    assertThat(SPANS)
        .filteredOn(s -> s.getKind() == SpanKind.CONSUMER && s.getName().endsWith(" receive"))
        .singleElement()
        .satisfies(s -> assertThat(s.getParentSpanId()).isEqualTo(producer.getSpanId()));
  }

  @Test
  void poisonEventMarksErrorInProducerTraceAndReachesDlq() {
    String rawPayload = "{bad-json-DO_NOT_LEAK}";
    SPANS.clear();

    bridge.send(
        StreamEventPublisher.BINDING,
        MessageBuilder.withPayload(rawPayload.getBytes(StandardCharsets.UTF_8))
            .setHeader(StreamEventPublisher.TYPE_HEADER, BOOKED)
            .build());

    Message dead =
        await().atMost(Duration.ofSeconds(20)).until(() -> rabbit.receive(DLQ), m -> m != null);
    assertThat(new String(dead.getBody(), StandardCharsets.UTF_8)).isEqualTo(rawPayload);

    awaitConsumerReceiveSpan();
    SpanData producer =
        SPANS.stream().filter(s -> s.getKind() == SpanKind.PRODUCER).findFirst().orElseThrow();
    assertThat(SPANS)
        .filteredOn(s -> s.getKind() == SpanKind.CONSUMER && s.getName().endsWith(" receive"))
        .singleElement()
        .satisfies(s -> {
          assertThat(s.getTraceId()).isEqualTo(producer.getTraceId());
          assertThat(s.getParentSpanId()).isEqualTo(producer.getSpanId());
          assertThat(s.getStatus().getStatusCode()).isEqualTo(StatusCode.ERROR);
          assertThat(s.getStatus().getDescription()).isEmpty();
          assertThat(s.getAttributes().get(AttributeKey.stringKey("error.type")))
              .isEqualTo(PoisonEventException.class.getName());
          assertThat(s.getEvents()).isEmpty();
          assertThat(s.getAttributes().asMap().values().toString()).doesNotContain("DO_NOT_LEAK");
        });
  }

  private void awaitConsumerReceiveSpan() {
    await()
        .atMost(Duration.ofSeconds(20))
        .until(() -> {
          tracerProvider.forceFlush().join(5, TimeUnit.SECONDS);
          return SPANS.stream()
              .anyMatch(s -> s.getKind() == SpanKind.CONSUMER && s.getName().endsWith(" receive"));
        });
  }

  @SpringBootConfiguration
  @EnableAutoConfiguration
  static class App {
    @Bean
    Map<String, SpanContext> handled() {
      return new ConcurrentHashMap<>();
    }

    @Bean
    Consumer<org.springframework.messaging.Message<byte[]>> traceIn(
        OpenTelemetry telemetry, Map<String, SpanContext> handled) {
      Inbox inbox =
          (consumer, received, work) -> {
            work.run();
            return true;
          };
      return EventConsumers.idempotent(
          telemetry,
          "trace-svc",
          Set.of(BOOKED),
          inbox,
          event -> handled.put(event.id(), Span.current().getSpanContext()));
    }

    @Bean
    SpanExporter capture() {
      return new SpanExporter() {
        @Override
        public CompletableResultCode export(Collection<SpanData> spans) {
          SPANS.addAll(spans);
          return CompletableResultCode.ofSuccess();
        }

        @Override
        public CompletableResultCode flush() {
          return CompletableResultCode.ofSuccess();
        }

        @Override
        public CompletableResultCode shutdown() {
          return CompletableResultCode.ofSuccess();
        }
      };
    }
  }
}
