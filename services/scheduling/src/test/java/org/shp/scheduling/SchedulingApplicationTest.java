package org.shp.scheduling;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;
import org.shp.data.postgres.OutboxRelay;
import org.shp.data.postgres.PostgresOutbox;
import org.shp.events.CloudEvent;
import org.shp.events.CloudEvents;
import org.shp.events.EventPublisher;
import org.shp.events.StoredEvent;
import org.shp.events.Uuids;
import org.shp.events.audit.AuditActions;
import org.shp.events.audit.AuditRecord;
import org.shp.events.audit.AuditRecordBuilder;
import org.shp.events.audit.AuditSink;
import org.shp.web.authz.UnprotectedEndpoints;
import org.springframework.amqp.core.AmqpAdmin;
import org.springframework.amqp.core.Binding;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.rabbitmq.RabbitMQContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * Framework test: the service starts with a real DB, platform endpoints are correct, and NO
 * endpoint is missing its authorization declaration.
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {"shp.auth.authority=https://idp.test/realms/shp", "shp.auth.audience=shp-api"})
@Import(SchedulingApplicationTest.BatchRecorderConfig.class)
@Testcontainers
class SchedulingApplicationTest {
  static final class BatchRecorder {
    final CopyOnWriteArrayList<List<String>> batches = new CopyOnWriteArrayList<>();
  }

  @TestConfiguration
  static class BatchRecorderConfig {
    @Bean
    BatchRecorder batchRecorder() {
      return new BatchRecorder();
    }

    @Bean
    static BeanPostProcessor recordEventPublisherBatches(BatchRecorder recorder) {
      return new BeanPostProcessor() {
        @Override
        public Object postProcessAfterInitialization(Object bean, String beanName) {
          if (bean instanceof EventPublisher delegate) {
            return new EventPublisher() {
              @Override
              public void publish(CloudEvent event) {
                delegate.publish(event);
              }

              @Override
              public List<RuntimeException> publishBatch(List<StoredEvent> events) {
                recorder.batches.add(events.stream().map(StoredEvent::id).toList());
                return delegate.publishBatch(events);
              }
            };
          }
          return bean;
        }
      };
    }
  }

  @Container @ServiceConnection
  static final PostgreSQLContainer DB =
      new PostgreSQLContainer(
          DockerImageName.parse(
                  System.getenv().getOrDefault("SHP_TEST_POSTGRES_IMAGE", "postgres:16-alpine"))
              .asCompatibleSubstituteFor("postgres"));

  /** Local bus (13-events §1.1): the outbox relay publishes to a real RabbitMQ. */
  @Container @ServiceConnection
  static final RabbitMQContainer BUS =
      new RabbitMQContainer(
          DockerImageName.parse(
                  System.getenv().getOrDefault("SHP_TEST_RABBITMQ_IMAGE", "rabbitmq:4-management"))
              .asCompatibleSubstituteFor("rabbitmq"));

  @Autowired Environment env;
  @Autowired PostgresOutbox outbox;
  @Autowired AuditSink auditSink;
  @Autowired OutboxRelay relay;
  @Autowired Clock clock;
  @Autowired BatchRecorder batchRecorder;
  @Autowired TransactionTemplate tx;
  @Autowired JdbcClient jdbc;
  @Autowired ApplicationContext ctx;

  private HttpResponse<String> get(String path) throws Exception {
    var uri = URI.create("http://localhost:" + env.getProperty("local.server.port") + path);
    try (var client = HttpClient.newHttpClient()) {
      return client.send(HttpRequest.newBuilder(uri).build(), HttpResponse.BodyHandlers.ofString());
    }
  }

  @Autowired AmqpAdmin amqp;

  @Test
  void platformEndpointsWork() throws Exception {
    assertThat(get("/health/live").statusCode()).isEqualTo(200);
    assertThat(get("/health/ready").statusCode()).isEqualTo(200);
    assertThat(get("/info").body()).contains("\"name\":\"scheduling\"");
  }

  @Test
  void everyEndpointDeclaresItsAuthorizationRule() {
    assertThat(UnprotectedEndpoints.find(ctx)).isEmpty();
  }

  @Test
  void theOutboxRetryIndexesAreOnTheServiceTable() {
    // The service works in scheduling.outbox, not in the platform copy in public.
    assertThat(
            jdbc.sql(
                    "SELECT indexname FROM pg_indexes"
                        + " WHERE schemaname = 'scheduling' AND tablename = 'outbox'")
                .query(String.class)
                .list())
        .contains(
            "ix_outbox_unpublished_subject", "ix_outbox_retry_due", "ix_outbox_retry_subject");
  }

  @Test
  void outboxEventsArePublishedToTheBus() {
    // A returned (unroutable) event stays in the outbox, so bind a queue as a consumer would.
    var queue = amqp.declareQueue();
    amqp.declareBinding(
        new Binding(
            queue.getName(),
            Binding.DestinationType.QUEUE,
            "shp-events",
            "shp.scheduling.appointment-booked.v1",
            null));
    CloudEvent evt =
        CloudEvents.create(
            "scheduling",
            "shp.scheduling.appointment-booked.v1",
            "Appointment/" + UUID.randomUUID(),
            Map.of("appointmentId", UUID.randomUUID().toString()));
    tx.executeWithoutResult(s -> outbox.add(evt));

    await()
        .atMost(Duration.ofSeconds(20))
        .until(() ->
            jdbc.sql("SELECT published_at IS NOT NULL FROM outbox WHERE id = ?")
                .param(UUID.fromString(evt.id()))
                .query(Boolean.class)
                .single());
  }

  @Test
  void aBatchMarksOnlyTheEventsTheBrokerCouldRoute() {
    String audit = "shp.audit.recorded.v1";
    String statusChanged = "shp.scheduling.appointment-status-changed.v1";
    var queue = amqp.declareQueue();
    amqp.declareBinding(
        new Binding(
            queue.getName(), Binding.DestinationType.QUEUE, "shp-events", statusChanged, null));
    UUID appointmentId = Uuids.v7(clock);
    UUID patientId = Uuids.v7(clock);
    CloudEvent routed =
        CloudEvents.create(
            "scheduling",
            statusChanged,
            "Appointment/" + appointmentId,
            Map.of(
                "appointmentId",
                appointmentId.toString(),
                "version",
                2,
                "patientId",
                patientId.toString(),
                "previousStatus",
                "booked",
                "newStatus",
                "noshow",
                "changedAt",
                clock.instant().toString()),
            clock,
            null);
    AuditRecord auditRecord =
        AuditRecordBuilder.build(
            clock,
            "scheduling",
            AuditActions.UPDATE,
            AuditActions.SUCCESS,
            new AuditRecord.Actor("system:no-show-job", "system", null),
            "Appointment/" + appointmentId,
            patientId,
            "TREAT",
            null,
            null,
            null,
            null);
    UUID routedId = UUID.fromString(routed.id());
    UUID auditId = auditRecord.eventId();

    // Pause the background relay while queuing both rows so they are claimed in one batch.
    relay.stop();
    try {
      batchRecorder.batches.clear();
      auditSink.emit(auditRecord);
      tx.executeWithoutResult(s -> outbox.add(routed, true));
    } finally {
      relay.start();
    }

    await().atMost(Duration.ofSeconds(20)).until(() -> published(routedId));
    await()
        .atMost(Duration.ofSeconds(20))
        .until(() ->
            jdbc.sql("SELECT attempts > 0 FROM outbox WHERE id = ?")
                .param(auditId)
                .query(Boolean.class)
                .single());
    assertThat(batchRecorder.batches)
        .anySatisfy(batch -> assertThat(batch).contains(routed.id(), auditId.toString()));
    assertThat(published(auditId)).isFalse();

    amqp.declareBinding(
        new Binding(queue.getName(), Binding.DestinationType.QUEUE, "shp-events", audit, null));
    await().atMost(Duration.ofSeconds(40)).until(() -> published(auditId));
  }

  private boolean published(UUID eventId) {
    return jdbc.sql("SELECT published_at IS NOT NULL FROM outbox WHERE id = ?")
        .param(eventId)
        .query(Boolean.class)
        .single();
  }

  @Test
  void apiRequiresAToken() throws Exception {
    var r = get("/api/v1/anything");
    assertThat(r.statusCode()).isEqualTo(401);
    assertThat(r.body()).contains("unauthenticated");
  }
}
