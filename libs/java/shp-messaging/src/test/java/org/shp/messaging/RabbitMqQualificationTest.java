package org.shp.messaging;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import io.opentelemetry.api.OpenTelemetry;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.shp.events.CloudEvent;
import org.shp.events.CloudEvents;
import org.shp.events.EventPublisher;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.testcontainers.containers.Container.ExecResult;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.rabbitmq.RabbitMQContainer;
import org.testcontainers.utility.DockerImageName;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * RabbitMQ qualification suite verifying ADR-0024 criteria against a real broker: topic routing
 * across distinct consumer groups, quorum queues + quorum DLQ + single-active-consumer, publisher
 * confirms, 5-attempt retry to DLQ, inbox deduplication + version tracking, and reconnect after
 * broker restart.
 */
@SpringBootTest(
    classes = RabbitMqQualificationTest.App.class,
    properties = {
      "spring.cloud.function.definition=serviceA;serviceB",
      "spring.cloud.stream.bindings.serviceA-in-0.destination=shp-events",
      "spring.cloud.stream.bindings.serviceA-in-0.group=qual-svc-a",
      "spring.cloud.stream.rabbit.bindings.serviceA-in-0.consumer.binding-routing-key="
          + RabbitMqQualificationTest.BOOKED,
      "spring.cloud.stream.bindings.serviceB-in-0.destination=shp-events",
      "spring.cloud.stream.bindings.serviceB-in-0.group=qual-svc-b",
      "spring.cloud.stream.rabbit.bindings.serviceB-in-0.consumer.binding-routing-key="
          + RabbitMqQualificationTest.BOOKED
          + ","
          + RabbitMqQualificationTest.CANCELLED,
      // short backoff for tests; the 5 attempts keep the messaging.properties default
      "spring.cloud.stream.default.consumer.back-off-initial-interval=10",
      "spring.cloud.stream.default.consumer.back-off-max-interval=50"
    })
@Testcontainers
class RabbitMqQualificationTest {
  static final String BOOKED = "shp.scheduling.appointment-booked.v1";
  static final String CANCELLED = "shp.scheduling.appointment-cancelled.v1";
  static final String QUEUE_A = "shp-events.qual-svc-a";
  static final String DLQ_A = QUEUE_A + ".dlq";
  static final String QUEUE_B = "shp-events.qual-svc-b";
  static final String DLQ_B = QUEUE_B + ".dlq";

  @Container @ServiceConnection
  static final RabbitMQContainer RABBIT =
      new RabbitMQContainer(
          DockerImageName.parse(
                  System.getenv().getOrDefault("SHP_TEST_RABBITMQ_IMAGE", "rabbitmq:4-management"))
              .asCompatibleSubstituteFor("rabbitmq"));

  @Autowired EventPublisher publisher;
  @Autowired ConnectionFactory connectionFactory;
  @Autowired RabbitTemplate rabbit;

  @Autowired
  @Qualifier("inboxA")
  InMemoryInbox inboxA;

  @Autowired
  @Qualifier("inboxB")
  InMemoryInbox inboxB;

  @Autowired
  @Qualifier("recorderA")
  Recorder recorderA;

  @Autowired
  @Qualifier("recorderB")
  Recorder recorderB;

  @Autowired InMemoryVersionTracker versionTrackerA;

  private static CloudEvent booked() throws Exception {
    return booked("Appointment/" + UUID.randomUUID(), 1);
  }

  private static CloudEvent booked(String subject, long version) throws Exception {
    ObjectNode data =
        (ObjectNode)
            CloudEvents.JSON.readTree(
                Files.readString(
                    Path.of(
                        "../../../contracts/events/scheduling/appointment-booked.v1.example.json")));
    data.put("version", version);
    return CloudEvents.create("scheduling", BOOKED, subject, data);
  }

  private static CloudEvent cancelled() throws Exception {
    JsonNode data =
        CloudEvents.JSON.readTree(
            Files.readString(
                Path.of(
                    "../../../contracts/events/scheduling/appointment-cancelled.v1.example.json")));
    return CloudEvents.create("scheduling", CANCELLED, "Appointment/" + UUID.randomUUID(), data);
  }

  @Test
  void topicRoutingDeliversToDistinctConsumerGroupsByRoutingKey() throws Exception {
    CloudEvent bookedEvt = booked();
    CloudEvent cancelledEvt = cancelled();

    publisher.publish(bookedEvt);
    publisher.publish(cancelledEvt);

    await()
        .atMost(Duration.ofSeconds(20))
        .until(() ->
            recorderA.attempts(bookedEvt.id()) == 1
                && recorderB.attempts(bookedEvt.id()) == 1
                && recorderB.attempts(cancelledEvt.id()) == 1);

    assertThat(inboxA.calls(cancelledEvt.id())).isZero();
    assertThat(recorderA.attempts(cancelledEvt.id())).isZero();
  }

  @Test
  void queuesAreQuorumWithQuorumDlqAndSingleActiveConsumer() throws Exception {
    ExecResult result =
        RABBIT.execInContainer(
            "rabbitmqctl", "list_queues", "--formatter", "json", "name", "type", "arguments");
    assertThat(result.getExitCode()).as("rabbitmqctl stderr: %s", result.getStderr()).isZero();

    JsonNode queues = CloudEvents.JSON.readTree(result.getStdout());
    Map<String, JsonNode> byName = new HashMap<>();
    for (JsonNode queue : queues) {
      byName.put(queue.path("name").asString(), queue);
    }

    for (String mainQueue : Set.of(QUEUE_A, QUEUE_B)) {
      JsonNode queue = byName.get(mainQueue);
      assertThat(queue).as("main queue %s", mainQueue).isNotNull();
      assertThat(queue.path("type").asString()).isEqualTo("quorum");
      JsonNode sac = argumentValue(queue.path("arguments"), "x-single-active-consumer");
      assertThat(sac.isBoolean()).as("x-single-active-consumer on %s", queue).isTrue();
      assertThat(sac.booleanValue()).isTrue();
    }

    for (String dlq : Set.of(DLQ_A, DLQ_B)) {
      JsonNode queue = byName.get(dlq);
      assertThat(queue).as("dlq %s", dlq).isNotNull();
      assertThat(queue.path("type").asString()).isEqualTo("quorum");
    }
  }

  private static JsonNode argumentValue(JsonNode arguments, String key) {
    if (arguments.isObject()) {
      return arguments.path(key);
    }
    if (arguments.isArray()) {
      for (JsonNode entry : arguments) {
        if (entry.isArray() && entry.size() >= 3 && key.equals(entry.get(0).asString())) {
          return entry.get(2);
        }
      }
    }
    return CloudEvents.JSON.missingNode();
  }

  @Test
  void publisherConfirmsAreEnabledAndAckedByBroker() throws Exception {
    assertThat(publisher).isInstanceOf(StreamEventPublisher.class);
    assertThat(connectionFactory.isPublisherConfirms()).isTrue();

    CloudEvent evt = booked();
    publisher.publish(evt);

    await()
        .atMost(Duration.ofSeconds(20))
        .until(() -> recorderA.attempts(evt.id()) == 1 && recorderB.attempts(evt.id()) == 1);
  }

  @Test
  void persistentConsumerFailureRetriesFiveTimesThenRoutesToDlq() throws Exception {
    CloudEvent evt = booked();
    recorderA.failFor(evt.id());

    publisher.publish(evt);

    Message dead =
        await().atMost(Duration.ofSeconds(30)).until(() -> rabbit.receive(DLQ_A), m -> m != null);
    assertThat(CloudEvents.parse(new String(dead.getBody(), StandardCharsets.UTF_8)).id())
        .isEqualTo(evt.id());
    assertThat(recorderA.attempts(evt.id())).isEqualTo(5);
    await().atMost(Duration.ofSeconds(20)).until(() -> recorderB.attempts(evt.id()) == 1);
  }

  @Test
  void inboxDeduplicatesRedeliveryAndVersionTrackerSkipsStaleVersions() throws Exception {
    String dedupSubject = "Appointment/" + UUID.randomUUID();
    CloudEvent dup = booked(dedupSubject, 1);
    publisher.publish(dup);
    publisher.publish(dup);

    await().atMost(Duration.ofSeconds(20)).until(() -> inboxA.completed(dup.id()) == 2);
    assertThat(recorderA.attempts(dup.id())).isEqualTo(1);
    assertThat(versionTrackerA.lastProcessedVersion(dedupSubject)).isEqualTo(1);

    String versionSubject = "Appointment/" + UUID.randomUUID();
    CloudEvent v2 = booked(versionSubject, 2);
    publisher.publish(v2);

    await().atMost(Duration.ofSeconds(20)).until(() -> inboxA.completed(v2.id()) == 1);
    assertThat(recorderA.attempts(v2.id())).isEqualTo(1);
    assertThat(versionTrackerA.lastProcessedVersion(versionSubject)).isEqualTo(2);

    CloudEvent staleLower = booked(versionSubject, 1);
    CloudEvent staleEqual = booked(versionSubject, 2);
    publisher.publish(staleLower);
    publisher.publish(staleEqual);

    await()
        .atMost(Duration.ofSeconds(20))
        .until(
            () -> inboxA.completed(staleLower.id()) == 1 && inboxA.completed(staleEqual.id()) == 1);
    assertThat(recorderA.attempts(staleLower.id())).isZero();
    assertThat(recorderA.attempts(staleEqual.id())).isZero();
    assertThat(versionTrackerA.lastProcessedVersion(versionSubject)).isEqualTo(2);

    CloudEvent newer = booked(versionSubject, 3);
    publisher.publish(newer);

    await().atMost(Duration.ofSeconds(20)).until(() -> inboxA.completed(newer.id()) == 1);
    assertThat(recorderA.attempts(newer.id())).isEqualTo(1);
    assertThat(versionTrackerA.lastProcessedVersion(versionSubject)).isEqualTo(3);
  }

  @Test
  void clientReconnectsAfterBrokerRestartAndResumesPublishAndConsume() throws Exception {
    ExecResult stop = RABBIT.execInContainer("rabbitmqctl", "stop_app");
    assertThat(stop.getExitCode()).as("stop_app stderr: %s", stop.getStderr()).isZero();

    ExecResult start = RABBIT.execInContainer("rabbitmqctl", "start_app");
    assertThat(start.getExitCode()).as("start_app stderr: %s", start.getStderr()).isZero();

    CloudEvent afterRestart = booked();
    await()
        .atMost(Duration.ofSeconds(30))
        .pollInterval(Duration.ofMillis(250))
        .until(() -> {
          try {
            publisher.publish(afterRestart);
            return true;
          } catch (RuntimeException e) {
            return false;
          }
        });

    await()
        .atMost(Duration.ofSeconds(30))
        .until(() ->
            recorderA.attempts(afterRestart.id()) == 1
                && recorderB.attempts(afterRestart.id()) == 1);
  }

  @SpringBootConfiguration
  @EnableAutoConfiguration
  static class App {
    @Bean
    InMemoryInbox inboxA() {
      return new InMemoryInbox();
    }

    @Bean
    InMemoryInbox inboxB() {
      return new InMemoryInbox();
    }

    @Bean
    Recorder recorderA() {
      return new Recorder();
    }

    @Bean
    Recorder recorderB() {
      return new Recorder();
    }

    @Bean
    InMemoryVersionTracker versionTrackerA() {
      return new InMemoryVersionTracker();
    }

    @Bean
    Consumer<org.springframework.messaging.Message<byte[]>> serviceA(
        @Qualifier("inboxA") InMemoryInbox inboxA,
        InMemoryVersionTracker versionTrackerA,
        @Qualifier("recorderA") Recorder recorderA) {
      return EventConsumers.idempotent(
          OpenTelemetry.noop(),
          "qual-svc-a",
          Set.of(BOOKED),
          inboxA,
          versionTrackerA,
          recorderA::handle);
    }

    @Bean
    Consumer<org.springframework.messaging.Message<byte[]>> serviceB(
        @Qualifier("inboxB") InMemoryInbox inboxB, @Qualifier("recorderB") Recorder recorderB) {
      return EventConsumers.idempotent(
          OpenTelemetry.noop(), "qual-svc-b", Set.of(BOOKED, CANCELLED), inboxB, recorderB::handle);
    }
  }

  static final class InMemoryInbox implements Inbox {
    private final Set<String> seen = ConcurrentHashMap.newKeySet();
    private final Map<String, AtomicInteger> calls = new ConcurrentHashMap<>();
    private final Map<String, AtomicInteger> completed = new ConcurrentHashMap<>();

    @Override
    public boolean handleOnce(String consumer, CloudEvent event, Runnable handler) {
      calls.computeIfAbsent(event.id(), k -> new AtomicInteger()).incrementAndGet();
      String key = consumer + "|" + event.id();
      if (!seen.add(key)) {
        completed.computeIfAbsent(event.id(), k -> new AtomicInteger()).incrementAndGet();
        return false;
      }
      try {
        handler.run();
        completed.computeIfAbsent(event.id(), k -> new AtomicInteger()).incrementAndGet();
        return true;
      } catch (RuntimeException e) {
        seen.remove(key);
        throw e;
      }
    }

    int calls(String id) {
      AtomicInteger n = calls.get(id);
      return n == null ? 0 : n.get();
    }

    int completed(String id) {
      AtomicInteger n = completed.get(id);
      return n == null ? 0 : n.get();
    }
  }

  static final class InMemoryVersionTracker implements EventConsumers.VersionTracker {
    private final Map<String, Long> versions = new ConcurrentHashMap<>();

    @Override
    public long lastProcessedVersion(String subject) {
      return versions.getOrDefault(subject, 0L);
    }

    @Override
    public void recordVersion(String subject, long version) {
      versions.merge(subject, version, Math::max);
    }
  }

  static final class Recorder {
    private final Map<String, AtomicInteger> attempts = new ConcurrentHashMap<>();
    private final Set<String> failing = ConcurrentHashMap.newKeySet();

    void handle(CloudEvent evt) {
      attempts.computeIfAbsent(evt.id(), k -> new AtomicInteger()).incrementAndGet();
      if (failing.contains(evt.id())) {
        throw new IllegalStateException("simulated failure");
      }
    }

    void failFor(String id) {
      failing.add(id);
    }

    int attempts(String id) {
      AtomicInteger n = attempts.get(id);
      return n == null ? 0 : n.get();
    }
  }
}
