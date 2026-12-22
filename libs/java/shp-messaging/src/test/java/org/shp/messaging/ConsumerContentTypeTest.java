package org.shp.messaging;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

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

  private void send(CloudEvent event, String contentType) {
    input.send(
        MessageBuilder.withPayload(CloudEvents.toJson(event).getBytes(StandardCharsets.UTF_8))
            .setHeader("contentType", contentType)
            .setHeader("type", event.type())
            .build(),
        "shp-events");
  }

  @Test
  void applicationJsonEnvelopeIsHandled() throws Exception {
    CloudEvent evt = booked();
    send(evt, "application/json");
    await().atMost(Duration.ofSeconds(10)).until(() -> recorder.handled.contains(evt.id()));
  }

  @Test
  void cloudEventsJsonEnvelopeFromOlderPythonPublishersIsHandled() throws Exception {
    CloudEvent evt = booked();
    send(evt, CLOUDEVENTS_JSON);
    await().atMost(Duration.ofSeconds(10)).until(() -> recorder.handled.contains(evt.id()));
    assertThat(recorder.seen.get(0).specVersion()).isEqualTo(evt.specVersion());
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
    Consumer<Message<byte[]>> testIn(Recorder recorder) {
      Inbox inbox =
          (consumer, event, handler) -> {
            handler.run();
            return true;
          };
      Consumer<Message<byte[]>> delegate =
          EventConsumers.idempotent("test-svc", Set.of(BOOKED), inbox, recorder::handle);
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

    volatile String failing;

    void handle(CloudEvent evt) {
      attempts.computeIfAbsent(evt.id(), k -> new AtomicInteger()).incrementAndGet();
      if (evt.id().equals(failing)) {
        throw new IllegalStateException("simulated failure");
      }
      handled.add(evt.id());
      seen.add(evt);
    }
  }
}
