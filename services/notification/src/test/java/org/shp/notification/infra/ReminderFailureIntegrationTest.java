package org.shp.notification.infra;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.mail.Session;
import jakarta.mail.internet.MimeMessage;
import java.time.Clock;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.bson.Document;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.shp.notification.app.NotificationMessage;
import org.shp.notification.app.ReminderSender;
import org.shp.notification.app.ReminderWorkLoop;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.mail.MailSendException;
import org.springframework.mail.javamail.JavaMailSender;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mongodb.MongoDBContainer;
import org.testcontainers.utility.DockerImageName;

@Testcontainers
class ReminderFailureIntegrationTest {

  private static final String COLLECTION = "reminders";
  private static final String ID = "synthetic-failure-reminder";

  @Container
  static final MongoDBContainer MONGO =
      new MongoDBContainer(
              DockerImageName.parse(
                  System.getenv().getOrDefault("SHP_TEST_MONGO_IMAGE", "mongo:8")))
          .withEnv("GLIBC_TUNABLES", "glibc.pthread.rseq=1")
          .withReplicaSet();

  private static MongoClient client;

  private MongoTemplate mongo;
  private MongoReminderWorkQueue queue;
  private ReminderWorkLoop loop;
  private SimpleMeterRegistry metrics;

  @BeforeEach
  void setUp() {
    if (client == null) {
      client = MongoClients.create(MONGO.getReplicaSetUrl());
    }

    mongo = new MongoTemplate(client, "notification_ntf15_test");
    mongo.dropCollection(COLLECTION);

    queue = new MongoReminderWorkQueue(mongo);
    loop = new ReminderWorkLoop(queue);
    metrics = new SimpleMeterRegistry();

    new ReminderDeadLetterMetrics(mongo, metrics);

    insertReminder();
  }

  @AfterEach
  void closeMetrics() {
    metrics.close();
  }

  @AfterAll
  static void closeClient() {
    if (client != null) {
      client.close();
    }
  }

  private void insertReminder() {
    Instant now = Instant.now();

    mongo.insert(
        new Document("_id", ID)
            .append("subjectRef", "Appointment/" + ID)
            .append("patientId", "synthetic-patient")
            .append("kind", "t-24h")
            .append("appointmentStart", Date.from(now.plusSeconds(86400)))
            .append("dueAt", Date.from(now.minusSeconds(60)))
            .append("scheduledAt", Date.from(now.minusSeconds(60)))
            .append("status", "scheduled")
            .append("attempts", 0)
            .append("lockedUntil", null)
            .append("deliveries", List.of())
            .append("createdAt", Date.from(now))
            .append("updatedAt", Date.from(now)),
        COLLECTION);
  }

  private Document storedReminder() {
    Document stored = mongo.findById(ID, Document.class, COLLECTION);
    assertNotNull(stored);
    return stored;
  }

  private List<Document> deliveries() {
    return storedReminder().getList("deliveries", Document.class);
  }

  private long acceptedDeliveries() {
    return deliveries().stream()
        .filter(delivery -> "accepted".equals(delivery.getString("outcome")))
        .count();
  }

  private void makeRetryDue() {
    mongo.updateFirst(
        Query.query(Criteria.where("_id").is(ID)),
        new Update().set("dueAt", Date.from(Instant.now().minusSeconds(1))),
        COLLECTION);
  }

  private void expireWorkerLock() {
    mongo.updateFirst(
        Query.query(Criteria.where("_id").is(ID)),
        new Update().set("lockedUntil", Date.from(Instant.now().minusSeconds(1))),
        COLLECTION);
  }

  private static NotificationMessage message(String channel) {
    String recipient =
        "email".equals(channel) ? "synthetic@example.test" : "synthetic-device-token";

    return new NotificationMessage(recipient, "Reminder", "Synthetic appointment reminder");
  }

  private static JavaMailSender mailTransport() {
    JavaMailSender transport = mock(JavaMailSender.class);

    when(transport.createMimeMessage())
        .thenAnswer(invocation -> new MimeMessage(Session.getInstance(new Properties())));

    return transport;
  }

  private void assertNotLost() {
    assertEquals(1L, mongo.count(new Query(), COLLECTION));
    assertEquals(ID, storedReminder().getString("_id"));
  }

  private void assertNotDispatchedAgain(ReminderWorkLoop worker) {
    assertEquals(
        0, worker.runBatch(claimed -> fail("Completed reminder must not be dispatched again")));
  }

  @Test
  void fcmOutageFallsBackToSmtpWithoutDuplicateSend() {
    AtomicInteger pushCalls = new AtomicInteger();

    FcmPushChannel push =
        new FcmPushChannel((token, title, body) -> {
          pushCalls.incrementAndGet();
          throw new IllegalStateException("Simulated FCM outage");
        });

    JavaMailSender transport = mailTransport();

    SmtpEmailChannel email = new SmtpEmailChannel(transport, "noreply@example.test");

    ReminderSender sender =
        new ReminderSender(queue, List.of(push, email), metrics, Clock.systemUTC());

    assertEquals(
        1,
        loop.runBatch(claimed ->
            assertTrue(
                sender.sendClaimed(
                    claimed, List.of("push", "email"), ReminderFailureIntegrationTest::message))));

    assertNotLost();
    assertEquals("sent", storedReminder().getString("status"));
    assertEquals(1, storedReminder().getInteger("attempts"));
    assertEquals(1, pushCalls.get());

    verify(transport, times(1)).send(any(MimeMessage.class));

    assertEquals(2, deliveries().size());
    assertEquals("failed", deliveries().get(0).getString("outcome"));
    assertEquals("accepted", deliveries().get(1).getString("outcome"));
    assertEquals(1L, acceptedDeliveries());

    assertNotDispatchedAgain(loop);
  }

  @Test
  void providerOutagePreservesReminderUntilRecovery() {
    AtomicBoolean providerAvailable = new AtomicBoolean(false);
    AtomicInteger pushCalls = new AtomicInteger();
    AtomicInteger successfulSends = new AtomicInteger();

    FcmPushChannel push =
        new FcmPushChannel((token, title, body) -> {
          pushCalls.incrementAndGet();

          if (!providerAvailable.get()) {
            throw new IllegalStateException("Simulated FCM outage");
          }

          successfulSends.incrementAndGet();
          return "synthetic-provider-message";
        });

    JavaMailSender transport = mailTransport();

    doThrow(new MailSendException("Simulated SMTP outage"))
        .when(transport)
        .send(any(MimeMessage.class));

    SmtpEmailChannel email = new SmtpEmailChannel(transport, "noreply@example.test");

    ReminderSender sender =
        new ReminderSender(queue, List.of(push, email), metrics, Clock.systemUTC());

    for (int attempt = 1; attempt <= 3; attempt++) {
      if (attempt == 3) {
        providerAvailable.set(true);
      }

      assertEquals(
          1,
          loop.runBatch(claimed ->
              assertTrue(
                  sender.sendClaimed(
                      claimed,
                      List.of("push", "email"),
                      ReminderFailureIntegrationTest::message))));

      assertNotLost();
      assertEquals(attempt, storedReminder().getInteger("attempts"));

      if (attempt < 3) {
        assertEquals("scheduled", storedReminder().getString("status"));
        assertEquals(0L, acceptedDeliveries());

        assertTrue(queue.claimNext().isEmpty());

        makeRetryDue();
      }
    }

    assertEquals("sent", storedReminder().getString("status"));
    assertNotNull(storedReminder().getDate("completedAt"));
    assertEquals(3, pushCalls.get());
    assertEquals(1, successfulSends.get());

    verify(transport, times(2)).send(any(MimeMessage.class));

    assertEquals(5, deliveries().size());
    assertEquals(1L, acceptedDeliveries());

    assertNotDispatchedAgain(loop);
  }

  @Test
  void sustainedProviderOutageDeadLettersWithoutDataLoss() {
    FcmPushChannel push =
        new FcmPushChannel((token, title, body) -> {
          throw new IllegalStateException("Simulated FCM outage");
        });

    JavaMailSender transport = mailTransport();

    doThrow(new MailSendException("Simulated SMTP outage"))
        .when(transport)
        .send(any(MimeMessage.class));

    SmtpEmailChannel email = new SmtpEmailChannel(transport, "noreply@example.test");

    ReminderSender sender =
        new ReminderSender(queue, List.of(push, email), metrics, Clock.systemUTC());

    for (int attempt = 1; attempt <= 5; attempt++) {
      assertEquals(
          1,
          loop.runBatch(claimed ->
              assertTrue(
                  sender.sendClaimed(
                      claimed,
                      List.of("push", "email"),
                      ReminderFailureIntegrationTest::message))));

      assertNotLost();
      assertEquals(attempt, storedReminder().getInteger("attempts"));

      if (attempt < 5) {
        assertEquals("scheduled", storedReminder().getString("status"));
        makeRetryDue();
      }
    }

    Document stored = storedReminder();

    assertEquals("dead-lettered", stored.getString("status"));
    assertEquals(5, stored.getInteger("attempts"));
    assertNull(stored.get("lockedUntil"));
    assertNotNull(stored.getDate("completedAt"));
    assertEquals(10, deliveries().size());
    assertEquals(0L, acceptedDeliveries());

    assertEquals(1.0, metrics.get("shp.notification.deadletter.total").counter().count());

    assertEquals(1.0, metrics.get("shp.notification.deadletter.pending").gauge().value());

    assertNotDispatchedAgain(loop);
  }

  @Test
  void workerInterruptedBeforeSendIsRecoveredAndSentOnce() {
    AtomicInteger successfulSends = new AtomicInteger();

    FcmPushChannel push =
        new FcmPushChannel((token, title, body) -> {
          successfulSends.incrementAndGet();
          return "synthetic-provider-message";
        });

    assertThrows(
        IllegalStateException.class,
        () ->
            loop.runBatch(claimed -> {
              throw new IllegalStateException("Simulated worker interruption");
            }));

    assertNotLost();
    assertEquals("sending", storedReminder().getString("status"));
    assertEquals(1, storedReminder().getInteger("attempts"));
    assertEquals(0, successfulSends.get());

    assertEquals(0L, loop.recoverStuckReminders());

    expireWorkerLock();

    MongoReminderWorkQueue replacementQueue = new MongoReminderWorkQueue(mongo);

    ReminderWorkLoop replacementWorker = new ReminderWorkLoop(replacementQueue);

    assertEquals(1L, replacementWorker.recoverStuckReminders());
    assertEquals("scheduled", storedReminder().getString("status"));

    ReminderSender replacementSender =
        new ReminderSender(replacementQueue, List.of(push), metrics, Clock.systemUTC());

    assertEquals(
        1,
        replacementWorker.runBatch(claimed ->
            assertTrue(
                replacementSender.sendClaimed(
                    claimed, List.of("push"), ReminderFailureIntegrationTest::message))));

    assertNotLost();
    assertEquals("sent", storedReminder().getString("status"));
    assertEquals(2, storedReminder().getInteger("attempts"));
    assertEquals(1, successfulSends.get());
    assertEquals(1L, acceptedDeliveries());

    assertNotDispatchedAgain(replacementWorker);
  }

  @Test
  void crashAfterProviderAcceptanceExposesDeduplicationGap() {
    // Characterization test: this documents the current limitation.
    // It does not establish exactly-once provider delivery.

    AtomicInteger providerAcceptances = new AtomicInteger();

    FcmPushChannel push =
        new FcmPushChannel(
            (token, title, body) -> "synthetic-message-" + providerAcceptances.incrementAndGet());

    assertThrows(
        IllegalStateException.class,
        () ->
            loop.runBatch(claimed -> {
              assertTrue(push.send(message("push")).successful());

              // Provider accepted the message, but the worker stopped
              // before finishAttempt could persist the result.
              throw new IllegalStateException("Simulated interruption after provider acceptance");
            }));

    assertEquals(1, providerAcceptances.get());
    assertEquals("sending", storedReminder().getString("status"));
    assertTrue(deliveries().isEmpty());

    expireWorkerLock();

    assertEquals(1L, loop.recoverStuckReminders());

    MongoReminderWorkQueue replacementQueue = new MongoReminderWorkQueue(mongo);

    ReminderWorkLoop replacementWorker = new ReminderWorkLoop(replacementQueue);

    ReminderSender replacementSender =
        new ReminderSender(replacementQueue, List.of(push), metrics, Clock.systemUTC());

    assertEquals(
        1,
        replacementWorker.runBatch(claimed ->
            assertTrue(
                replacementSender.sendClaimed(
                    claimed, List.of("push"), ReminderFailureIntegrationTest::message))));

    assertNotLost();
    assertEquals("sent", storedReminder().getString("status"));

    // MongoDB records one accepted delivery, although the provider
    // received two sends. Provider-level deduplication is still missing.
    assertEquals(1L, acceptedDeliveries());
    assertEquals(2, providerAcceptances.get());

    assertNotDispatchedAgain(replacementWorker);
  }
}
