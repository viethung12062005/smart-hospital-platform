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
import java.util.function.Function;
import org.bson.Document;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.shp.notification.app.NotificationChannel;
import org.shp.notification.app.NotificationMessage;
import org.shp.notification.app.NotificationResult;
import org.shp.notification.app.ReminderSender;
import org.shp.notification.app.ReminderWorkLoop;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.mail.MailAuthenticationException;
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
  private final FcmStub fcm = new FcmStub();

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
    fcm.close();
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

  private static NotificationChannel definiteFailures(NotificationChannel delegate) {
    return new NotificationChannel() {
      public String channelName() {
        return delegate.channelName();
      }

      public NotificationResult send(NotificationMessage message) {
        NotificationResult result = delegate.send(message);
        return result.successful()
            ? result
            : NotificationResult.definiteFailure(result.errorCode());
      }
    };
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
        fcm.channel(() -> {
          pushCalls.incrementAndGet();
          throw new IllegalStateException("Simulated FCM outage");
        });

    JavaMailSender transport = mailTransport();

    SmtpEmailChannel email = new SmtpEmailChannel(transport, "noreply@example.test");

    ReminderSender sender =
        new ReminderSender(
            queue,
            List.of(definiteFailures(push), definiteFailures(email)),
            metrics,
            Clock.systemUTC());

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
    assertEquals("failed-transient", deliveries().get(0).getString("outcome"));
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
        fcm.channel(() -> {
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
        new ReminderSender(
            queue,
            List.of(definiteFailures(push), definiteFailures(email)),
            metrics,
            Clock.systemUTC());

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
        fcm.channel(() -> {
          throw new IllegalStateException("Simulated FCM outage");
        });

    JavaMailSender transport = mailTransport();

    doThrow(new MailSendException("Simulated SMTP outage"))
        .when(transport)
        .send(any(MimeMessage.class));

    SmtpEmailChannel email = new SmtpEmailChannel(transport, "noreply@example.test");

    ReminderSender sender =
        new ReminderSender(
            queue,
            List.of(definiteFailures(push), definiteFailures(email)),
            metrics,
            Clock.systemUTC());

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
        fcm.channel(() -> {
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
    assertEquals(1, storedReminder().getInteger("attempts"));
    assertEquals(1, storedReminder().getInteger("preSendInterruptions"));
    assertEquals(1, successfulSends.get());
    assertEquals(1L, acceptedDeliveries());

    assertNotDispatchedAgain(replacementWorker);
  }

  /** Stops after the provider call and before the result is persisted. */
  private static final class StoppingQueue extends MongoReminderWorkQueue {

    private StoppingQueue(MongoTemplate template) {
      super(template);
    }

    @Override
    public boolean finishAttempt(
        Document claimed,
        List<Document> deliveries,
        Instant finishedAt,
        boolean sent,
        boolean permanentFailure) {
      throw new IllegalStateException("Simulated interruption after provider acceptance");
    }
  }

  private FcmPushChannel acceptingPush(AtomicInteger acceptances) {
    return fcm.channel(() -> "synthetic-message-" + acceptances.incrementAndGet());
  }

  private void runInterruptedAfterAcceptance(NotificationChannel channel) {
    MongoReminderWorkQueue stopping = new StoppingQueue(mongo);
    ReminderSender sender =
        new ReminderSender(stopping, List.of(channel), metrics, Clock.systemUTC());

    assertThrows(
        IllegalStateException.class,
        () ->
            new ReminderWorkLoop(stopping)
                .runBatch(claimed ->
                    sender.sendClaimed(
                        claimed, List.of("push"), ReminderFailureIntegrationTest::message)));
  }

  private void runInterruptedBeforeSend() {
    assertThrows(
        IllegalStateException.class,
        () ->
            loop.runBatch(claimed -> {
              throw new IllegalStateException("Simulated interruption before the send");
            }));
  }

  private void expireAndRecover() {
    expireWorkerLock();
    assertEquals(1L, loop.recoverStuckReminders());
  }

  private void sendSuccessfully(NotificationChannel channel) {
    ReminderSender sender = new ReminderSender(queue, List.of(channel), metrics, Clock.systemUTC());

    assertEquals(
        1,
        loop.runBatch(claimed ->
            assertTrue(
                sender.sendClaimed(
                    claimed, List.of("push"), ReminderFailureIntegrationTest::message))));
  }

  @Test
  void repeatedDefiniteFailuresRetryFiveTimes() {
    AtomicInteger calls = new AtomicInteger();
    NotificationChannel push =
        new NotificationChannel() {
          public String channelName() {
            return "push";
          }

          public NotificationResult send(NotificationMessage message) {
            calls.incrementAndGet();
            return NotificationResult.definiteFailure("provider-unavailable");
          }
        };
    ReminderSender sender = new ReminderSender(queue, List.of(push), metrics, Clock.systemUTC());
    for (int attempt = 1; attempt <= 5; attempt++) {
      assertEquals(
          1,
          loop.runBatch(claimed ->
              assertTrue(
                  sender.sendClaimed(
                      claimed, List.of("push"), ReminderFailureIntegrationTest::message))));
      if (attempt < 5) {
        assertEquals("scheduled", storedReminder().getString("status"));
        makeRetryDue();
      }
    }
    assertEquals(5, calls.get());
    assertNull(storedReminder().get("unknownOutcomes"));
    assertEquals("dead-lettered", storedReminder().getString("status"));
    assertNotDispatchedAgain(loop);
  }

  @Test
  void repeatedUnknownProviderOutcomesAllowOnlyOneResend() {
    AtomicInteger acceptances = new AtomicInteger();
    NotificationChannel push =
        new NotificationChannel() {
          public String channelName() {
            return "push";
          }

          public NotificationResult send(NotificationMessage message) {
            acceptances.incrementAndGet();
            return NotificationResult.failure("provider-timeout");
          }
        };
    ReminderSender sender = new ReminderSender(queue, List.of(push), metrics, Clock.systemUTC());
    for (int attempt = 1; attempt <= 2; attempt++) {
      assertEquals(
          1,
          loop.runBatch(claimed ->
              assertTrue(
                  sender.sendClaimed(
                      claimed, List.of("push"), ReminderFailureIntegrationTest::message))));
      if (attempt == 1) {
        assertEquals("scheduled", storedReminder().getString("status"));
        makeRetryDue();
      }
    }
    assertEquals(2, acceptances.get());
    assertEquals(2, storedReminder().getInteger("unknownOutcomes"));
    assertEquals("dead-lettered", storedReminder().getString("status"));
    assertEquals(1.0, metrics.get("shp.notification.deadletter.pending").gauge().value());
    assertNotDispatchedAgain(loop);
  }

  @Test
  void crashAfterProviderAcceptanceResendsOnce() {
    AtomicInteger providerAcceptances = new AtomicInteger();
    FcmPushChannel push = acceptingPush(providerAcceptances);

    runInterruptedAfterAcceptance(push);

    assertEquals(1, providerAcceptances.get());
    assertEquals("sending", storedReminder().getString("status"));
    assertTrue(deliveries().isEmpty());

    expireAndRecover();
    sendSuccessfully(push);

    assertNotLost();
    assertEquals("sent", storedReminder().getString("status"));

    // One duplicate at the provider; MongoDB records one accepted delivery.
    assertEquals(1L, acceptedDeliveries());
    assertEquals(2, providerAcceptances.get());

    assertNotDispatchedAgain(loop);
  }

  @Test
  void repeatedInterruptionsAfterAcceptanceDeadLetterAfterOneDuplicate() {
    AtomicInteger providerAcceptances = new AtomicInteger();
    FcmPushChannel push = acceptingPush(providerAcceptances);

    runInterruptedAfterAcceptance(push);
    expireAndRecover();
    assertEquals("scheduled", storedReminder().getString("status"));

    // An interruption before the send in between does not use up the bound.
    runInterruptedBeforeSend();
    expireAndRecover();
    assertEquals("scheduled", storedReminder().getString("status"));

    runInterruptedAfterAcceptance(push);
    expireAndRecover();

    Document stored = storedReminder();
    assertNotLost();
    assertEquals("dead-lettered", stored.getString("status"));
    assertEquals(2, stored.getInteger("attempts"));
    assertEquals(1, stored.getInteger("preSendInterruptions"));
    assertEquals(2, stored.getInteger("unknownOutcomes"));
    assertNull(stored.get("lockedUntil"));
    assertNull(stored.get("sendStartedAt"));
    assertNotNull(stored.getDate("completedAt"));
    assertEquals(2, providerAcceptances.get());
    assertEquals(1.0, metrics.get("shp.notification.deadletter.pending").gauge().value());

    assertNotDispatchedAgain(loop);
    assertEquals(0L, loop.recoverStuckReminders());
  }

  @Test
  void repeatedInterruptionsBeforeSendDoNotLoseTheReminder() {
    AtomicInteger providerAcceptances = new AtomicInteger();

    for (int interruption = 1; interruption <= 5; interruption++) {
      runInterruptedBeforeSend();
      expireAndRecover();
      assertEquals("scheduled", storedReminder().getString("status"));
      assertEquals(0, storedReminder().getInteger("attempts"));
    }

    sendSuccessfully(acceptingPush(providerAcceptances));

    assertNotLost();
    assertEquals("sent", storedReminder().getString("status"));
    assertEquals(1, storedReminder().getInteger("attempts"));
    assertEquals(5, storedReminder().getInteger("preSendInterruptions"));
    assertEquals(1, providerAcceptances.get());
  }

  @Test
  void interruptionBeforeSendOnTheFifthAttemptKeepsTheAttempt() {
    mongo.updateFirst(
        Query.query(Criteria.where("_id").is(ID)), new Update().set("attempts", 4), COLLECTION);

    runInterruptedBeforeSend();
    assertEquals(5, storedReminder().getInteger("attempts"));
    expireAndRecover();

    assertEquals("scheduled", storedReminder().getString("status"));
    AtomicInteger providerAcceptances = new AtomicInteger();
    sendSuccessfully(acceptingPush(providerAcceptances));
    assertEquals("sent", storedReminder().getString("status"));
    assertEquals(1, providerAcceptances.get());
  }

  @Test
  void endlessInterruptionsBeforeSendAreStoppedByTheGuard() {
    for (int interruption = 1; interruption <= 19; interruption++) {
      runInterruptedBeforeSend();
      expireAndRecover();
      assertEquals("scheduled", storedReminder().getString("status"));
    }

    runInterruptedBeforeSend();
    expireAndRecover();

    assertNotLost();
    assertEquals("dead-lettered", storedReminder().getString("status"));
    assertEquals(20, storedReminder().getInteger("preSendInterruptions"));
    assertNotNull(storedReminder().getDate("completedAt"));
    assertNotDispatchedAgain(loop);

    assertTrue(new MongoReminderManagementStore(mongo).retryDeadLetter(ID, Instant.now()));
    assertEquals(0, storedReminder().getInteger("preSendInterruptions"));
  }

  /** A push channel whose every request is answered with HTTP 503, an unknown outcome. */
  private FcmPushChannel unavailablePush(AtomicInteger requests) {
    return fcm.channel(() -> {
      requests.incrementAndGet();
      throw new IllegalStateException("Simulated FCM outage");
    });
  }

  private static SmtpEmailChannel emailOver(JavaMailSender transport) {
    return new SmtpEmailChannel(transport, "noreply@example.test");
  }

  private void runClaim(
      List<NotificationChannel> adapters,
      List<String> priority,
      Function<String, NotificationMessage> messages) {
    ReminderSender sender = new ReminderSender(queue, adapters, metrics, Clock.systemUTC());

    assertEquals(
        1, loop.runBatch(claimed -> assertTrue(sender.sendClaimed(claimed, priority, messages))));
  }

  private static NotificationMessage messageWithoutEmail(String channel) {
    return "email".equals(channel) ? null : message(channel);
  }

  @Test
  void unknownPushOutcomeFallsBackToEmailInTheSameClaim() {
    AtomicInteger pushCalls = new AtomicInteger();
    JavaMailSender transport = mailTransport();

    runClaim(
        List.of(unavailablePush(pushCalls), emailOver(transport)),
        List.of("push", "email"),
        ReminderFailureIntegrationTest::message);

    assertEquals("sent", storedReminder().getString("status"));
    assertEquals(1, storedReminder().getInteger("attempts"));
    assertEquals(1, storedReminder().getInteger("unknownOutcomes"));
    assertEquals(1, pushCalls.get());
    verify(transport, times(1)).send(any(MimeMessage.class));
    assertEquals(2, deliveries().size());
    assertNotDispatchedAgain(loop);
  }

  @Test
  void unknownPushThenUnknownEmailDeadLetters() {
    AtomicInteger pushCalls = new AtomicInteger();
    JavaMailSender transport = mailTransport();
    doThrow(new MailSendException("Simulated SMTP timeout"))
        .when(transport)
        .send(any(MimeMessage.class));

    runClaim(
        List.of(unavailablePush(pushCalls), emailOver(transport)),
        List.of("push", "email"),
        ReminderFailureIntegrationTest::message);

    assertNotLost();
    assertEquals("dead-lettered", storedReminder().getString("status"));
    assertEquals(2, storedReminder().getInteger("unknownOutcomes"));
    assertEquals(1, pushCalls.get());
    verify(transport, times(1)).send(any(MimeMessage.class));
    assertEquals(1.0, metrics.get("shp.notification.deadletter.total").counter().count());
    assertNotDispatchedAgain(loop);
  }

  private void assertPushIsRetriedOnceThenDeadLettered(
      List<NotificationChannel> adapters,
      AtomicInteger pushCalls,
      List<String> priority,
      Function<String, NotificationMessage> messages) {
    runClaim(adapters, priority, messages);
    assertEquals("scheduled", storedReminder().getString("status"));
    assertEquals(1, storedReminder().getInteger("unknownOutcomes"));
    makeRetryDue();

    runClaim(adapters, priority, messages);

    assertNotLost();
    assertEquals("dead-lettered", storedReminder().getString("status"));
    assertEquals(2, storedReminder().getInteger("unknownOutcomes"));
    assertEquals(2, pushCalls.get());
    assertNotDispatchedAgain(loop);
  }

  @Test
  void unknownPushWithoutAnEmailAddressRetriesPush() {
    AtomicInteger pushCalls = new AtomicInteger();
    JavaMailSender transport = mailTransport();

    assertPushIsRetriedOnceThenDeadLettered(
        List.of(unavailablePush(pushCalls), emailOver(transport)),
        pushCalls,
        List.of("push", "email"),
        ReminderFailureIntegrationTest::messageWithoutEmail);

    verify(transport, never()).send(any(MimeMessage.class));
  }

  @Test
  void unknownPushWithoutAnEmailPreferenceRetriesPush() {
    AtomicInteger pushCalls = new AtomicInteger();
    JavaMailSender transport = mailTransport();

    assertPushIsRetriedOnceThenDeadLettered(
        List.of(unavailablePush(pushCalls), emailOver(transport)),
        pushCalls,
        List.of("push"),
        ReminderFailureIntegrationTest::message);

    verify(transport, never()).send(any(MimeMessage.class));
  }

  @Test
  void rejectedEmailAfterUnknownPushIsRetriedOnEmailOnly() {
    AtomicInteger pushCalls = new AtomicInteger();
    JavaMailSender transport = mailTransport();
    doThrow(new MailAuthenticationException("Simulated refusal"))
        .doNothing()
        .when(transport)
        .send(any(MimeMessage.class));
    List<NotificationChannel> adapters = List.of(unavailablePush(pushCalls), emailOver(transport));

    runClaim(adapters, List.of("push", "email"), ReminderFailureIntegrationTest::message);
    assertEquals("scheduled", storedReminder().getString("status"));
    makeRetryDue();
    runClaim(adapters, List.of("push", "email"), ReminderFailureIntegrationTest::message);

    assertEquals("sent", storedReminder().getString("status"));
    assertEquals(1, pushCalls.get());
    verify(transport, times(2)).send(any(MimeMessage.class));
  }

  @Test
  void permanentlyRejectedEmailAfterUnknownPushLeavesThePushRetry() {
    AtomicInteger pushCalls = new AtomicInteger();
    AtomicInteger emailCalls = new AtomicInteger();
    NotificationChannel email =
        new NotificationChannel() {
          public String channelName() {
            return "email";
          }

          public NotificationResult send(NotificationMessage message) {
            emailCalls.incrementAndGet();
            return NotificationResult.definiteFailure("invalid-recipient");
          }
        };
    List<NotificationChannel> adapters = List.of(unavailablePush(pushCalls), email);

    assertPushIsRetriedOnceThenDeadLettered(
        adapters, pushCalls, List.of("push", "email"), ReminderFailureIntegrationTest::message);

    assertEquals(1, emailCalls.get());
  }

  @Test
  void interruptedPushIsResentByEmail() {
    AtomicInteger pushAcceptances = new AtomicInteger();
    JavaMailSender transport = mailTransport();

    runInterruptedAfterAcceptance(acceptingPush(pushAcceptances));
    expireAndRecover();
    runClaim(
        List.of(acceptingPush(pushAcceptances), emailOver(transport)),
        List.of("push", "email"),
        ReminderFailureIntegrationTest::message);

    assertEquals("sent", storedReminder().getString("status"));
    assertEquals(1, pushAcceptances.get());
    verify(transport, times(1)).send(any(MimeMessage.class));
  }

  @Test
  void interruptionBetweenUnknownPushAndEmailStillSendsTheEmail() {
    AtomicInteger pushCalls = new AtomicInteger();
    JavaMailSender transport = mailTransport();
    MongoReminderWorkQueue stopping =
        new MongoReminderWorkQueue(mongo) {
          @Override
          public boolean beginSend(Document claimed, String channel) {
            if ("email".equals(channel)) {
              throw new IllegalStateException("Simulated interruption before the email");
            }
            return super.beginSend(claimed, channel);
          }
        };
    List<NotificationChannel> adapters = List.of(unavailablePush(pushCalls), emailOver(transport));
    ReminderSender sender = new ReminderSender(stopping, adapters, metrics, Clock.systemUTC());

    assertThrows(
        IllegalStateException.class,
        () ->
            loop.runBatch(claimed ->
                sender.sendClaimed(
                    claimed, List.of("push", "email"), ReminderFailureIntegrationTest::message)));
    expireAndRecover();
    assertEquals(1, storedReminder().getInteger("unknownOutcomes"));

    runClaim(adapters, List.of("push", "email"), ReminderFailureIntegrationTest::message);

    assertEquals("sent", storedReminder().getString("status"));
    assertEquals(1, pushCalls.get());
    verify(transport, times(1)).send(any(MimeMessage.class));
  }

  @Test
  void interruptedEmailFallbackAfterUnknownPushDeadLetters() {
    AtomicInteger pushCalls = new AtomicInteger();
    JavaMailSender transport = mailTransport();
    List<NotificationChannel> adapters = List.of(unavailablePush(pushCalls), emailOver(transport));
    MongoReminderWorkQueue stopping = new StoppingQueue(mongo);
    ReminderSender sender = new ReminderSender(stopping, adapters, metrics, Clock.systemUTC());

    assertThrows(
        IllegalStateException.class,
        () ->
            loop.runBatch(claimed ->
                sender.sendClaimed(
                    claimed, List.of("push", "email"), ReminderFailureIntegrationTest::message)));
    expireAndRecover();

    assertEquals("dead-lettered", storedReminder().getString("status"));
    assertEquals(2, storedReminder().getInteger("unknownOutcomes"));
    assertEquals(1, pushCalls.get());
    verify(transport, times(1)).send(any(MimeMessage.class));
    assertNotDispatchedAgain(loop);
  }

  @Test
  void interruptionAfterAKnownFailureIsNotCountedAsUnknown() {
    FcmPushChannel push =
        fcm.channel(() -> {
          throw new IllegalStateException("Simulated FCM outage");
        });
    SmtpEmailChannel email = new SmtpEmailChannel(mailTransport(), "noreply@example.test");
    ReminderSender sender =
        new ReminderSender(
            queue,
            List.of(definiteFailures(push), definiteFailures(email)),
            metrics,
            Clock.systemUTC());

    assertThrows(
        IllegalStateException.class,
        () ->
            loop.runBatch(claimed ->
                sender.sendClaimed(
                    claimed,
                    List.of("push", "email"),
                    channel -> {
                      if ("email".equals(channel)) {
                        throw new IllegalStateException("Simulated contact lookup failure");
                      }
                      return message(channel);
                    })));

    expireAndRecover();

    assertEquals("scheduled", storedReminder().getString("status"));
    assertNull(storedReminder().get("unknownOutcomes"));
  }

  @Test
  void interruptionsDuringTokenRefreshNeverCountAsPossiblySent() {
    AtomicBoolean refreshInterrupted = new AtomicBoolean(true);
    AtomicInteger requests = new AtomicInteger();
    FcmPushChannel push =
        fcm.channel(
            () -> {
              assertNull(storedReminder().get("sendStartedAt"));
              if (refreshInterrupted.get()) {
                throw new SimulatedWorkerStop();
              }
              return "synthetic-access-token";
            },
            () -> {
              requests.incrementAndGet();
              return "synthetic-provider-message";
            });
    ReminderSender sender = new ReminderSender(queue, List.of(push), metrics, Clock.systemUTC());

    for (int interruption = 1; interruption <= 2; interruption++) {
      assertThrows(
          SimulatedWorkerStop.class,
          () ->
              loop.runBatch(claimed ->
                  sender.sendClaimed(
                      claimed, List.of("push"), ReminderFailureIntegrationTest::message)));
      expireAndRecover();
      assertEquals("scheduled", storedReminder().getString("status"));
      assertEquals(0, storedReminder().getInteger("attempts"));
      assertNull(storedReminder().get("unknownOutcomes"));
    }
    assertEquals(0, requests.get());

    refreshInterrupted.set(false);
    sendSuccessfully(push);

    assertEquals("sent", storedReminder().getString("status"));
    assertEquals(2, storedReminder().getInteger("preSendInterruptions"));
    assertEquals(1, requests.get());
  }

  /** An Error, so that no adapter handles it: the worker simply stops. */
  private static final class SimulatedWorkerStop extends Error {}

  @Test
  void smtpRejectionsOfAnEmailOnlyReminderDoNotUseTheUnknownBound() {
    try (SmtpStub smtp = new SmtpStub()) {
      smtp.reply(SmtpStub.Stage.END, "451 synthetic local error");
      List<NotificationChannel> adapters =
          List.of(new SmtpEmailChannel(smtp.sender(), "noreply@example.test"));

      for (int attempt = 1; attempt <= 2; attempt++) {
        runClaim(adapters, List.of("email"), ReminderFailureIntegrationTest::message);
        assertEquals("scheduled", storedReminder().getString("status"));
        assertNull(storedReminder().get("unknownOutcomes"));
        makeRetryDue();
      }

      smtp.acceptEverything();
      runClaim(adapters, List.of("email"), ReminderFailureIntegrationTest::message);

      assertEquals("sent", storedReminder().getString("status"));
      assertEquals(3, smtp.receivedMessages());
    }
  }

  @Test
  void smtpRejectionAfterUnknownPushKeepsTheRemainingSend() {
    AtomicInteger pushCalls = new AtomicInteger();
    try (SmtpStub smtp = new SmtpStub()) {
      smtp.reply(SmtpStub.Stage.END, "451 synthetic local error");
      List<NotificationChannel> adapters =
          List.of(
              unavailablePush(pushCalls),
              new SmtpEmailChannel(smtp.sender(), "noreply@example.test"));

      runClaim(adapters, List.of("push", "email"), ReminderFailureIntegrationTest::message);
      assertEquals("scheduled", storedReminder().getString("status"));
      assertEquals(1, storedReminder().getInteger("unknownOutcomes"));
      makeRetryDue();

      smtp.acceptEverything();
      runClaim(adapters, List.of("push", "email"), ReminderFailureIntegrationTest::message);

      assertEquals("sent", storedReminder().getString("status"));
      assertEquals(1, storedReminder().getInteger("unknownOutcomes"));
      assertEquals(1, pushCalls.get());
      assertEquals(2, smtp.receivedMessages());
    }
  }

  @Test
  void workerWithAnExpiredClaimDoesNotSend() {
    AtomicInteger providerAcceptances = new AtomicInteger();
    ReminderSender sender =
        new ReminderSender(
            queue, List.of(acceptingPush(providerAcceptances)), metrics, Clock.systemUTC());

    Document claimed = queue.claimNext().orElseThrow();
    expireWorkerLock();

    assertFalse(
        sender.sendClaimed(claimed, List.of("push"), ReminderFailureIntegrationTest::message));
    assertEquals(0, providerAcceptances.get());
    assertEquals(1L, loop.recoverStuckReminders());
    assertEquals("scheduled", storedReminder().getString("status"));
  }
}
