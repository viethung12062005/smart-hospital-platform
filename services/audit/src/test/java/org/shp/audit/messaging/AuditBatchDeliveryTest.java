package org.shp.audit.messaging;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.mongodb.ConnectionString;
import com.mongodb.MongoClientSettings;
import com.mongodb.MongoSocketReadException;
import com.mongodb.ServerAddress;
import com.mongodb.client.MongoClients;
import com.rabbitmq.client.Channel;
import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanBuilder;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.Scope;
import java.io.IOException;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.bson.Document;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.shp.audit.AuditEvents;
import org.shp.audit.AuditTestContainers;
import org.shp.audit.app.AuditIntake;
import org.shp.audit.infra.MongoBreakGlassReviewStore;
import org.shp.audit.infra.MongoPatientAccessLogStore;
import org.shp.data.mongo.MongoMessaging;
import org.shp.events.CloudEvent;
import org.shp.events.CloudEvents;
import org.shp.events.audit.AuditRecord;
import org.shp.messaging.PoisonEventException;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.core.MessageBuilder;
import org.springframework.amqp.rabbit.core.RabbitAdmin;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.amqp.support.AmqpHeaders;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.data.mongodb.MongoTransactionManager;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.SimpleMongoClientDatabaseFactory;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.messaging.Message;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mongodb.MongoDBContainer;
import tools.jackson.databind.node.ObjectNode;

/** Batched audit intake on a real broker and MongoDB replica set. */
@SpringBootTest(
    properties = {
      "shp.auth.authority=https://idp.test/realms/shp",
      "shp.auth.audience=shp-api",
      "shp.audit-blob.instance=batch-0",
      "spring.cloud.stream.default.consumer.max-attempts=2"
    })
@Testcontainers
class AuditBatchDeliveryTest {

  private static final String QUEUE = "shp-events.audit";
  private static final UUID PATIENT_1 = UUID.fromString("0192f8a4-6c1e-7b2a-9f00-1a2b3c4d5e02");
  private static final UUID PATIENT_2 = UUID.fromString("0192f8a4-6c1e-7b2a-9f00-1a2b3c4d5e99");

  @Container @ServiceConnection static final MongoDBContainer MONGO = AuditTestContainers.mongo();

  @Container
  static final GenericContainer<?> RABBIT =
      new GenericContainer<>("rabbitmq:4-management").withExposedPorts(5672);

  @DynamicPropertySource
  static void rabbit(DynamicPropertyRegistry registry) {
    registry.add("spring.rabbitmq.host", RABBIT::getHost);
    registry.add("spring.rabbitmq.port", () -> RABBIT.getMappedPort(5672));
    registry.add("spring.rabbitmq.username", () -> "guest");
    registry.add("spring.rabbitmq.password", () -> "guest");
  }

  @Autowired RabbitTemplate rabbit;
  @Autowired MongoTemplate mongo;
  @Autowired TransactionTemplate tx;
  @Autowired Clock clock;
  @Autowired AuditBatchConsumer consumer;
  @MockitoSpyBean AuditIntake intake;

  @BeforeEach
  void clean() {
    reset(intake);
    for (String name :
        List.of(
            MongoMessaging.INBOX,
            "audit_spool",
            MongoPatientAccessLogStore.COLLECTION,
            MongoPatientAccessLogStore.PENDING_COLLECTION,
            MongoBreakGlassReviewStore.COLLECTION,
            MongoMessaging.OUTBOX)) {
      mongo.remove(new Query(), name);
    }
  }

  @Test
  void onlyTheBadMessageOfABatchIsDeadLettered() throws Exception {
    clearInvocations(intake);
    List<UUID> ids = ids(20);
    // On one channel: the broker keeps the order only of what one channel published.
    rabbit.invoke(channel -> {
      for (int i = 0; i < ids.size(); i++) {
        byte[] body =
            i == 7 ? "not json".getBytes(StandardCharsets.UTF_8) : AuditEvents.bytes(ids.get(i));
        channel.send(
            "shp-events",
            "shp.audit.recorded.v1",
            MessageBuilder.withBody(body).setContentType("application/json").build());
      }
      return null;
    });

    var admin = new RabbitAdmin(rabbit);
    long deadline = System.nanoTime() + 60_000_000_000L;
    while ((count("audit_spool") < 19 || admin.getQueueInfo(QUEUE + ".dlq").getMessageCount() < 1)
        && System.nanoTime() < deadline) {
      Thread.sleep(100);
    }
    Thread.sleep(500);

    List<String> expected = new ArrayList<>(ids.stream().map(UUID::toString).toList());
    expected.remove(7);
    assertThat(spooledInOrder()).containsExactlyElementsOf(expected);
    assertThat(count("inbox")).isEqualTo(19);
    assertThat(count("patient_access_log")).isEqualTo(19);
    assertThat(count("patient_access_log_pending")).isZero();
    assertThat(admin.getQueueInfo(QUEUE + ".dlq").getMessageCount()).isEqualTo(1);
    assertThat(admin.getQueueInfo(QUEUE).getMessageCount()).isZero();

    // Verify batching actually happened: more than one valid message in a single recordAll call.
    @SuppressWarnings("unchecked")
    ArgumentCaptor<List<CloudEvent>> batches = ArgumentCaptor.forClass(List.class);
    verify(intake, atLeastOnce()).recordAll(batches.capture());
    assertThat(batches.getAllValues()).anyMatch(b -> b.size() > 1);
  }

  @Test
  void aFailureDuringShutdownSendsNoNack() throws Exception {
    var stopping =
        new AuditBatchConsumer(
            OpenTelemetry.noop(), mongo, tx, clock, intake, 2, Duration.ofMillis(10));
    stopping.shutDown();
    Channel dying = mock(Channel.class);
    doThrow(new IOException("connection lost")).when(dying).basicAck(anyLong(), anyBoolean());

    stopping.receive(batch(dying, ids(3)));

    verify(dying, never()).basicNack(anyLong(), anyBoolean(), anyBoolean());
  }

  @Test
  void aFailedAckOfAnIgnoredEventRequeuesAndDeadLettersOnlyTheUnreadableMessage() throws Exception {
    byte[] unreadable = "not json".getBytes(StandardCharsets.UTF_8);
    byte[] ignored =
        AuditEvents.json(UUID.randomUUID())
            .replace(AuditIntake.TYPE, "org.shp.other.happened.v1")
            .getBytes(StandardCharsets.UTF_8);
    Channel channel = mock(Channel.class);
    doThrow(new IOException("connection lost")).when(channel).basicAck(2, false);

    consumer.receive(
        batchOf(
            channel,
            List.of(
                unreadable,
                AuditEvents.bytes(UUID.randomUUID()),
                ignored,
                AuditEvents.bytes(UUID.randomUUID()))));

    verify(channel).basicNack(0, false, false);
    verify(channel).basicAck(2, false);
    // As for any failed ack: every delivery not yet settled goes back to the queue.
    for (long tag = 1; tag < 4; tag++) {
      verify(channel).basicNack(tag, false, true);
    }
    verifyNoMoreInteractions(channel);
    assertThat(count("audit_spool")).isZero();
  }

  @Test
  void aCrashBetweenWriteAndAckLosesAndRepeatsNothing() throws Exception {
    List<UUID> ids = ids(5);
    Channel dying = mock(Channel.class);
    doThrow(new IOException("connection lost")).when(dying).basicAck(anyLong(), anyBoolean());

    consumer.receive(batch(dying, ids));
    assertThat(count("audit_spool")).isEqualTo(5);
    // Every delivery requeued, none dead-lettered.
    for (long tag = 0; tag < 5; tag++) {
      verify(dying).basicNack(tag, false, true);
    }
    verify(dying, times(5)).basicNack(anyLong(), anyBoolean(), anyBoolean());

    Channel channel = mock(Channel.class);
    consumer.receive(batch(channel, ids)); // the broker delivers them again

    assertThat(count("audit_spool")).isEqualTo(5);
    assertThat(count("inbox")).isEqualTo(5);
    for (long tag = 0; tag < 5; tag++) {
      verify(channel).basicAck(tag, false);
    }
  }

  @Test
  void nothingIsAcknowledgedBeforeTheCommitAndADuplicateIsWrittenOnce() throws Exception {
    UUID id = UUID.randomUUID();
    Channel channel = mock(Channel.class);
    List<Long> spooledAtAck = new ArrayList<>();
    doAnswer(i -> spooledAtAck.add(count("audit_spool")))
        .when(channel)
        .basicAck(anyLong(), anyBoolean());

    consumer.receive(batch(channel, List.of(id, id)));

    assertThat(count("audit_spool")).isEqualTo(1);
    assertThat(spooledAtAck).containsExactly(1L, 1L);
  }

  @Test
  void aCommitWithUnknownResultIsRetriedAndWritesOnce() throws Exception {
    AtomicBoolean lost = new AtomicBoolean(true);
    var losingReply =
        new MongoTransactionManager(mongo.getMongoDatabaseFactory()) {
          @Override
          protected void doCommit(MongoTransactionObject transaction) throws Exception {
            super.doCommit(transaction);
            if (lost.getAndSet(false)) {
              throw new MongoSocketReadException("reply lost", new ServerAddress());
            }
          }
        };
    var retrying =
        new AuditBatchConsumer(
            OpenTelemetry.noop(),
            mongo,
            new TransactionTemplate(losingReply),
            clock,
            intake,
            2,
            Duration.ofMillis(10));
    Channel channel = mock(Channel.class);

    retrying.receive(batch(channel, ids(3)));

    assertThat(lost).isFalse();
    for (long tag = 0; tag < 3; tag++) {
      verify(channel).basicAck(tag, false);
    }
    verifyNoMoreInteractions(channel);
    assertThat(count("audit_spool")).isEqualTo(3);
    assertThat(count(MongoMessaging.INBOX)).isEqualTo(3);
    assertThat(count(MongoPatientAccessLogStore.COLLECTION)).isEqualTo(3);
    assertThat(count(MongoPatientAccessLogStore.PENDING_COLLECTION)).isZero();
  }

  @Test
  void anEventThatCannotBeWrittenIsDeadLetteredAloneAfterTheAttempts() throws Exception {
    List<UUID> ids = ids(3);
    String bad = ids.get(1).toString();
    doAnswer(
            i -> {
              List<CloudEvent> events = i.getArgument(0);
              if (events.stream().anyMatch(e -> e.id().equals(bad))) {
                throw new IllegalStateException("cannot be written");
              }
              return i.callRealMethod();
            })
        .when(intake)
        .recordAll(anyList());
    Channel channel = mock(Channel.class);

    consumer.receive(batch(channel, ids));

    verify(channel).basicAck(0, false);
    verify(channel).basicNack(1, false, false);
    verify(channel).basicAck(2, false);
    // The batch, event 0, the bad event twice (default max-attempts=2) and event 2.
    verify(intake, times(5)).recordAll(anyList());
    // Nothing is requeued, so healthy messages do not use up the quorum queue delivery limit.
    verifyNoMoreInteractions(channel);
    // The failed transaction left no inbox marker behind.
    assertThat(mongo.findById("audit|" + bad, Document.class, "inbox")).isNull();
    assertThat(count("inbox")).isEqualTo(2);
  }

  @Test
  void failureAfterSpoolReviewOutboxAndPendingRollsBackAndRedeliveryWritesOnce() throws Exception {
    List<UUID> ids = ids(3);
    List<byte[]> bodies = ids.stream().map(this::breakGlassBytes).toList();
    AtomicBoolean failBatch = new AtomicBoolean(true);
    doAnswer(
            i -> {
              // Run the real intake first so spool, review, DPO alert outbox and pending rows are
              // all written inside the transaction before the failure triggers rollback.
              i.callRealMethod();
              if (failBatch.get()) {
                throw new DataAccessResourceFailureException("failure after all writes");
              }
              return null;
            })
        .when(intake)
        .recordAll(anyList());

    // A time limit that is already over at the first failure: requeue instead of retrying.
    var noTimeToRetry =
        new AuditBatchConsumer(
            OpenTelemetry.noop(),
            mongo,
            tx,
            clock,
            intake,
            2,
            Duration.ofMillis(10),
            Duration.ofMillis(1));
    Channel first = mock(Channel.class);
    noTimeToRetry.receive(batchOf(first, bodies));

    // Every transactional collection rolled back cleanly; nothing projected.
    assertThat(count(MongoMessaging.INBOX)).isZero();
    assertThat(count("audit_spool")).isZero();
    assertThat(count(MongoBreakGlassReviewStore.COLLECTION)).isZero();
    assertThat(countDpoAlerts()).isZero();
    assertThat(count(MongoPatientAccessLogStore.PENDING_COLLECTION)).isZero();
    assertThat(count(MongoPatientAccessLogStore.COLLECTION)).isZero();
    for (long tag = 0; tag < 3; tag++) {
      verify(first).basicNack(tag, false, true);
    }

    // Redeliver the same batch once storage is healthy: every collection has exact count 3.
    failBatch.set(false);
    Channel redelivered = mock(Channel.class);
    consumer.receive(batchOf(redelivered, bodies));

    assertThat(count(MongoMessaging.INBOX)).isEqualTo(3);
    assertThat(count("audit_spool")).isEqualTo(3);
    assertThat(count(MongoBreakGlassReviewStore.COLLECTION)).isEqualTo(3);
    assertThat(countDpoAlerts()).isEqualTo(3);
    assertThat(count(MongoPatientAccessLogStore.COLLECTION)).isEqualTo(3);
    assertThat(count(MongoPatientAccessLogStore.PENDING_COLLECTION)).isZero();
    for (long tag = 0; tag < 3; tag++) {
      verify(redelivered).basicAck(tag, false);
    }
  }

  @Test
  void singleEventFailureAfterAllWritesRollsBackOnlyThatEventAndRedeliveryWritesOnce()
      throws Exception {
    List<UUID> ids = ids(3);
    String bad = ids.get(1).toString();
    List<byte[]> bodies = ids.stream().map(this::breakGlassBytes).toList();
    AtomicBoolean failBad = new AtomicBoolean(true);
    doAnswer(
            i -> {
              i.callRealMethod();
              List<CloudEvent> events = i.getArgument(0);
              if (failBad.get() && events.stream().anyMatch(e -> e.id().equals(bad))) {
                throw new IllegalStateException("single-event failure after all writes");
              }
              return null;
            })
        .when(intake)
        .recordAll(anyList());

    Channel first = mock(Channel.class);
    consumer.receive(batchOf(first, bodies));

    verify(first).basicAck(0, false);
    verify(first).basicNack(1, false, false);
    verify(first).basicAck(2, false);
    verifyNoMoreInteractions(first);
    assertThat(count(MongoMessaging.INBOX)).isEqualTo(2);
    assertThat(count("audit_spool")).isEqualTo(2);
    assertThat(count(MongoBreakGlassReviewStore.COLLECTION)).isEqualTo(2);
    assertThat(countDpoAlerts()).isEqualTo(2);
    assertThat(count(MongoPatientAccessLogStore.COLLECTION)).isEqualTo(2);
    assertThat(count(MongoPatientAccessLogStore.PENDING_COLLECTION)).isZero();
    assertThat(mongo.findById(bad, Document.class, "audit_spool")).isNull();
    assertThat(mongo.findById(bad, Document.class, MongoBreakGlassReviewStore.COLLECTION)).isNull();
    assertThat(mongo.findById(bad, Document.class, MongoPatientAccessLogStore.COLLECTION)).isNull();

    // Replay the bad event once fixed: now every collection holds all 3, with no DPO alert dupes.
    failBad.set(false);
    Channel replay = mock(Channel.class);
    consumer.receive(batchOf(replay, List.of(bodies.get(1))));

    verify(replay).basicAck(0, false);
    assertThat(count(MongoMessaging.INBOX)).isEqualTo(3);
    assertThat(count("audit_spool")).isEqualTo(3);
    assertThat(count(MongoBreakGlassReviewStore.COLLECTION)).isEqualTo(3);
    assertThat(countDpoAlerts()).isEqualTo(3);
    assertThat(count(MongoPatientAccessLogStore.COLLECTION)).isEqualTo(3);
    assertThat(count(MongoPatientAccessLogStore.PENDING_COLLECTION)).isZero();
  }

  @Test
  void theSameEventIdWithOtherDataDoesNotReplaceTheStoredRecordOrProjectWrongPatient()
      throws Exception {
    // 1) Denied first, then success for another patient (same batch + later batch): never shown.
    UUID deniedId = UUID.randomUUID();
    byte[] denied = bytesFor(deniedId, "denied", PATIENT_1);
    byte[] fakeSuccess = bytesFor(deniedId, "success", PATIENT_2);
    Channel ch1 = mock(Channel.class);
    consumer.receive(batchOf(ch1, List.of(denied, fakeSuccess)));
    consumer.receive(batchOf(mock(Channel.class), List.of(fakeSuccess)));

    assertThat(mongo.findById(deniedId.toString(), Document.class, "audit_spool").getString("line"))
        .contains("\"denied\"")
        .doesNotContain("\"success\"");
    assertThat(
            mongo.findById(
                deniedId.toString(), Document.class, MongoPatientAccessLogStore.COLLECTION))
        .isNull();
    assertThat(count(MongoPatientAccessLogStore.PENDING_COLLECTION)).isZero();

    // 2) Success for PATIENT_1 first, then success for PATIENT_2 (same batch + later batch):
    // patient_access_log must keep PATIENT_1 only.
    UUID p1Id = UUID.randomUUID();
    byte[] forP1 = bytesFor(p1Id, "success", PATIENT_1);
    byte[] forP2 = bytesFor(p1Id, "success", PATIENT_2);
    consumer.receive(batchOf(mock(Channel.class), List.of(forP1, forP2)));
    consumer.receive(batchOf(mock(Channel.class), List.of(forP2)));

    assertThat(mongo.findById(p1Id.toString(), Document.class, "audit_spool").getString("line"))
        .contains(PATIENT_1.toString())
        .doesNotContain(PATIENT_2.toString());
    Document projected =
        mongo.findById(p1Id.toString(), Document.class, MongoPatientAccessLogStore.COLLECTION);
    assertThat(projected).isNotNull();
    assertThat(projected.getString("patientId")).isEqualTo(PATIENT_1.toString());
    assertThat(count(MongoPatientAccessLogStore.PENDING_COLLECTION)).isZero();

    // 3) Committed pending row for PATIENT_1 (simulated crash before projection), then redelivered
    // duplicate carrying PATIENT_2: projection must use the committed pending row (PATIENT_1).
    UUID crashId = UUID.randomUUID();
    byte[] crashP1 = bytesFor(crashId, "success", PATIENT_1);
    byte[] crashP2 = bytesFor(crashId, "success", PATIENT_2);
    // Simulate a crash between commit and projection by suppressing projectPending on the first
    // delivery, leaving the committed pending row for PATIENT_1 in patient_access_log_pending.
    doAnswer(i -> null).when(intake).projectPending(anyList());
    consumer.receive(batchOf(mock(Channel.class), List.of(crashP1)));
    assertThat(
            mongo.findById(
                crashId.toString(), Document.class, MongoPatientAccessLogStore.COLLECTION))
        .isNull();
    assertThat(
            mongo.findById(
                crashId.toString(), Document.class, MongoPatientAccessLogStore.PENDING_COLLECTION))
        .isNotNull();

    reset(intake);
    consumer.receive(batchOf(mock(Channel.class), List.of(crashP2)));

    Document repaired =
        mongo.findById(crashId.toString(), Document.class, MongoPatientAccessLogStore.COLLECTION);
    assertThat(repaired).isNotNull();
    assertThat(repaired.getString("patientId")).isEqualTo(PATIENT_1.toString());
    assertThat(count(MongoPatientAccessLogStore.PENDING_COLLECTION)).isZero();
  }

  @Test
  void mongoOutagePastTheTimeLimitRequeuesAllAndDeadLettersNothing() throws Exception {
    int unusedPort;
    try (ServerSocket socket = new ServerSocket(0)) {
      unusedPort = socket.getLocalPort();
    }
    var settings =
        MongoClientSettings.builder()
            .applyConnectionString(
                new ConnectionString(
                    "mongodb://127.0.0.1:" + unusedPort + "/?directConnection=true"))
            .applyToClusterSettings(b -> b.serverSelectionTimeout(500, TimeUnit.MILLISECONDS))
            .applyToSocketSettings(b ->
                b.connectTimeout(500, TimeUnit.MILLISECONDS)
                    .readTimeout(500, TimeUnit.MILLISECONDS))
            .build();
    try (var deadClient = MongoClients.create(settings)) {
      var deadFactory = new SimpleMongoClientDatabaseFactory(deadClient, "audit-down-test");
      var deadMongo = new MongoTemplate(deadFactory);
      var deadTx = new TransactionTemplate(new MongoTransactionManager(deadFactory));
      var outageConsumer =
          new AuditBatchConsumer(
              OpenTelemetry.noop(),
              deadMongo,
              deadTx,
              clock,
              intake,
              5,
              Duration.ofMillis(100),
              Duration.ofSeconds(5));

      List<UUID> fullBatch = ids(100);
      Channel channel = mock(Channel.class);
      long start = System.nanoTime();
      outageConsumer.receive(batch(channel, fullBatch));
      Duration elapsed = Duration.ofNanos(System.nanoTime() - start);

      // Retried in process up to the 5 s limit. The last attempt may start at the limit and takes
      // the transaction helper's up to eight tries, each with its own driver timeout.
      assertThat(elapsed).isBetween(Duration.ofSeconds(5), Duration.ofSeconds(15));
      verify(channel, never()).basicAck(anyLong(), anyBoolean());
      verify(channel, never()).basicNack(anyLong(), anyBoolean(), eq(false));
      for (long tag = 0; tag < 100; tag++) {
        verify(channel).basicNack(tag, false, true);
      }
    }
  }

  @Test
  void batchTimeLimitStopsFallbackRetriesAndRequeuesRemaining() throws Exception {
    var boundedConsumer =
        new AuditBatchConsumer(
            OpenTelemetry.noop(),
            mongo,
            tx,
            clock,
            intake,
            5,
            Duration.ofMillis(120),
            Duration.ofMillis(200));
    doThrow(new IllegalStateException("slow per-event fault")).when(intake).recordAll(anyList());

    List<UUID> ids = ids(5);
    Channel channel = mock(Channel.class);
    long start = System.nanoTime();
    boundedConsumer.receive(batch(channel, ids));
    Duration elapsed = Duration.ofNanos(System.nanoTime() - start);

    assertThat(elapsed).isLessThan(Duration.ofSeconds(2));
    verify(channel, never()).basicAck(anyLong(), anyBoolean());
    verify(channel, never()).basicNack(anyLong(), anyBoolean(), eq(false));
    for (long tag = 0; tag < 5; tag++) {
      verify(channel).basicNack(tag, false, true);
    }
  }

  @Test
  void consumeSpanContinuesTheTraceOfTheEvent() throws Exception {
    OpenTelemetry otel = mock(OpenTelemetry.class);
    Tracer tracer = mock(Tracer.class);
    SpanBuilder builder = mock(SpanBuilder.class);
    Span span = mock(Span.class);
    when(otel.getTracer("org.shp.messaging")).thenReturn(tracer);
    when(tracer.spanBuilder("event.consume")).thenReturn(builder);
    when(builder.setParent(any())).thenReturn(builder);
    when(builder.setSpanKind(any())).thenReturn(builder);
    when(builder.startSpan()).thenReturn(span);
    when(span.makeCurrent()).thenReturn(mock(Scope.class));
    var tracedConsumer =
        new AuditBatchConsumer(
            otel, mongo, tx, clock, intake, 1, Duration.ofMillis(10), Duration.ofSeconds(5));
    String traceId = "4bf92f3577b34da6a3ce929d0e0e4736";
    String parentSpanId = "00f067aa0ba902b7";
    var envelope = (ObjectNode) CloudEvents.JSON.readTree(AuditEvents.json(UUID.randomUUID()));
    envelope.put("traceparent", "00-" + traceId + "-" + parentSpanId + "-01");

    tracedConsumer.receive(
        batchOf(
            mock(Channel.class), List.of(envelope.toString().getBytes(StandardCharsets.UTF_8))));

    ArgumentCaptor<Context> parent = ArgumentCaptor.forClass(Context.class);
    verify(builder).setParent(parent.capture());
    var parentSpan = Span.fromContext(parent.getValue()).getSpanContext();
    assertThat(parentSpan.getTraceId()).isEqualTo(traceId);
    assertThat(parentSpan.getSpanId()).isEqualTo(parentSpanId);
  }

  @Test
  void consumeSpanEndsOnOutcomeWithErrorStatusAndUnvalidatedEventIdIsNeverLogged()
      throws Exception {
    // 1) Span stays open during store(), ends cleanly after ack, and marks ERROR on failure.
    List<Span> startedSpans = new ArrayList<>();
    OpenTelemetry otel = mock(OpenTelemetry.class);
    Tracer tracer = mock(Tracer.class);
    SpanBuilder builder = mock(SpanBuilder.class);
    when(otel.getTracer("org.shp.messaging")).thenReturn(tracer);
    when(tracer.spanBuilder("event.consume")).thenReturn(builder);
    when(builder.setParent(any())).thenReturn(builder);
    when(builder.setSpanKind(any())).thenReturn(builder);
    when(builder.startSpan())
        .thenAnswer(inv -> {
          Span span = mock(Span.class);
          when(span.makeCurrent()).thenReturn(mock(Scope.class));
          startedSpans.add(span);
          return span;
        });

    var tracedConsumer =
        new AuditBatchConsumer(
            otel, mongo, tx, clock, intake, 1, Duration.ofMillis(10), Duration.ofSeconds(5));

    // Verify span is NOT ended yet while intake.recordAll executes, then ends cleanly after commit.
    AtomicBoolean endedDuringRecord = new AtomicBoolean(false);
    doAnswer(
            inv -> {
              for (Span s : startedSpans) {
                if (org.mockito.Mockito.mockingDetails(s).getInvocations().stream()
                    .anyMatch(call -> call.getMethod().getName().equals("end"))) {
                  endedDuringRecord.set(true);
                }
              }
              return inv.callRealMethod();
            })
        .when(intake)
        .recordAll(anyList());

    Channel okChannel = mock(Channel.class);
    tracedConsumer.receive(batch(okChannel, ids(2)));
    assertThat(endedDuringRecord).isFalse();
    assertThat(startedSpans).hasSize(2);
    for (Span span : startedSpans) {
      verify(span, never()).setStatus(StatusCode.ERROR);
      verify(span).end();
    }

    // Verify span IS marked StatusCode.ERROR and ended when an event fails and is dead-lettered.
    startedSpans.clear();
    doThrow(new IllegalStateException("broken event")).when(intake).recordAll(anyList());
    Channel failChannel = mock(Channel.class);
    tracedConsumer.receive(batch(failChannel, ids(1)));
    assertThat(startedSpans).hasSize(1);
    verify(startedSpans.getFirst()).setStatus(StatusCode.ERROR);
    verify(startedSpans.getFirst()).end();
    verify(failChannel).basicNack(0, false, false);

    // 2) Unvalidated event id containing PII must never reach logs or PoisonEventException text.
    Logger logger = (Logger) LoggerFactory.getLogger(AuditBatchConsumer.class);
    ListAppender<ILoggingEvent> appender = new ListAppender<>();
    appender.start();
    logger.addAppender(appender);
    try {
      String piiId = "Nguyen Van A";
      String badJson =
          AuditEvents.json(UUID.randomUUID())
              .replaceAll("\"id\":\"[^\"]+\"", "\"id\":\"" + piiId + "\"")
              .replaceAll("\"eventId\":\"[^\"]+\"", "\"eventId\":\"" + piiId + "\"");
      Channel poisonChannel = mock(Channel.class);
      consumer.receive(batchOf(poisonChannel, List.of(badJson.getBytes(StandardCharsets.UTF_8))));

      verify(poisonChannel).basicNack(0, false, false);
      assertThat(appender.list)
          .anySatisfy(ev -> {
            assertThat(ev.getFormattedMessage()).contains("<invalid>").contains("envelope /id");
            assertThat(ev.getFormattedMessage()).doesNotContain(piiId);
          });

      // Also directly on AuditIntake.verify with a non-UUID id.
      CloudEvent badEvent =
          new CloudEvent(
              "1.0",
              piiId,
              "/services/clinical",
              AuditIntake.TYPE,
              "Audit/1",
              clock.instant(),
              "application/json",
              null,
              null,
              CloudEvents.JSON.readTree("{\"eventId\":\"other\"}"));
      assertThatThrownBy(() -> intake.verify(badEvent))
          .isInstanceOf(PoisonEventException.class)
          .hasMessageContaining("<invalid>")
          .hasMessageNotContaining(piiId);
    } finally {
      logger.detachAppender(appender);
    }
  }

  @Test
  void shutdownInTheMiddleOfABatchLeavesTheRestUnacknowledged() throws Exception {
    List<UUID> ids = ids(3);
    String bad = ids.get(1).toString();
    doAnswer(
            i -> {
              List<CloudEvent> events = i.getArgument(0);
              if (events.stream().anyMatch(e -> e.id().equals(bad))) {
                if (events.size() == 1) {
                  Thread.currentThread().interrupt();
                }
                throw new IllegalStateException("cannot be written");
              }
              return i.callRealMethod();
            })
        .when(intake)
        .recordAll(anyList());
    Channel channel = mock(Channel.class);

    try {
      consumer.receive(batch(channel, ids));
    } finally {
      Thread.interrupted();
    }

    // Only the committed one: the broker delivers the other two again.
    verify(channel).basicAck(0, false);
    verifyNoMoreInteractions(channel);
    assertThat(count("inbox")).isEqualTo(1);
  }

  private byte[] breakGlassBytes(UUID id) {
    Instant now = clock.instant().minusSeconds(30);
    AuditRecord record =
        new AuditRecord(
            id,
            now,
            "clinical",
            "break-glass-start",
            "success",
            new AuditRecord.Actor("kc-doctor-demo", "doctor", "Practitioner/kc-doctor-demo"),
            null,
            null,
            PATIENT_1,
            "BreakGlass",
            "ETREAT",
            "Synthetic emergency access.",
            null,
            new AuditRecord.Client("10.1.2.x", "test-agent"));
    return CloudEvents.toJson(record.toCloudEvent(Clock.fixed(now, ZoneOffset.UTC)))
        .getBytes(StandardCharsets.UTF_8);
  }

  private byte[] bytesFor(UUID id, String outcome, UUID patientId) {
    Instant now = clock.instant().minusSeconds(30);
    AuditRecord record =
        new AuditRecord(
            id,
            now,
            "clinical",
            "read",
            outcome,
            new AuditRecord.Actor("kc-doctor-demo", "doctor", "Practitioner/kc-doctor-demo"),
            null,
            null,
            patientId,
            "Encounter/0192f8a4-6c1e-7b2a-9f00-1a2b3c4d5e06",
            "TREAT",
            null,
            "4bf92f3577b34da6a3ce929d0e0e4736",
            new AuditRecord.Client("10.1.2.x", "test-agent"));
    return CloudEvents.toJson(record.toCloudEvent(Clock.fixed(now, ZoneOffset.UTC)))
        .getBytes(StandardCharsets.UTF_8);
  }

  private long countDpoAlerts() {
    return mongo.count(
        Query.query(Criteria.where("eventType").is(OutboxBreakGlassAlertPublisher.EVENT_TYPE)),
        MongoMessaging.OUTBOX);
  }

  private static Message<Object> batch(Channel channel, List<UUID> ids) {
    return batchOf(channel, ids.stream().map(AuditEvents::bytes).toList());
  }

  private static Message<Object> batchOf(Channel channel, List<byte[]> bodies) {
    List<Object> payloads = new ArrayList<>();
    List<Map<String, Object>> headers = new ArrayList<>();
    for (int i = 0; i < bodies.size(); i++) {
      payloads.add(bodies.get(i));
      headers.add(Map.of(AmqpHeaders.DELIVERY_TAG, (long) i));
    }
    return org.springframework.messaging.support.MessageBuilder.<Object>withPayload(payloads)
        .setHeader(AmqpHeaders.CHANNEL, channel)
        .setHeader("amqp_batchedHeaders", headers)
        .build();
  }

  private static List<UUID> ids(int n) {
    List<UUID> ids = new ArrayList<>();
    for (int i = 0; i < n; i++) {
      ids.add(UUID.randomUUID());
    }
    return ids;
  }

  private long count(String collection) {
    return mongo.getCollection(collection).countDocuments();
  }

  private List<String> spooledInOrder() {
    List<String> ids = new ArrayList<>();
    mongo
        .getCollection("audit_spool")
        .find()
        .sort(new Document("seq", 1).append("receivedAt", 1).append("_id", 1))
        .forEach(d -> ids.add(d.getString("_id")));
    return ids;
  }
}
