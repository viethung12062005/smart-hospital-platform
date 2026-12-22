package org.shp.notification.infra;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.bson.Document;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.shp.events.CloudEvent;
import org.shp.events.CloudEvents;
import org.shp.events.Uuids;
import org.shp.notification.app.NotificationChannel;
import org.shp.notification.app.NotificationMessage;
import org.shp.notification.app.NotificationResult;
import org.shp.notification.app.NotificationTemplateRenderer;
import org.shp.notification.app.ReminderDispatcher;
import org.shp.notification.app.ReminderManagementService;
import org.shp.notification.app.ReminderSender;
import org.shp.notification.app.ReminderService;
import org.shp.notification.app.ReminderWorkLoop;
import org.shp.notification.config.NotificationChannelSettings;
import org.shp.notification.config.ReminderDispatchProperties;
import org.shp.notification.domain.QuietHoursPolicy;
import org.shp.web.errors.ShpException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.mongodb.MongoTransactionManager;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.SimpleMongoClientDatabaseFactory;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.Container.ExecResult;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mongodb.MongoDBContainer;
import org.testcontainers.utility.DockerImageName;
import org.testcontainers.utility.MountableFile;

/**
 * Regression tests for second-review findings 2, 3, 4, 6, 7, 10 and residual coverage gaps against
 * a real Testcontainers MongoDB replica set initialized with {@code
 * contracts/db/mongo-notification-ml.js} (strict {@code $jsonSchema} validation active).
 */
@Testcontainers
class ReminderSecondReviewFindingsTest {

  private static final String COLLECTION = "reminders";

  @Container
  static final MongoDBContainer MONGO =
      new MongoDBContainer(
              DockerImageName.parse(System.getenv().getOrDefault("SHP_TEST_MONGO_IMAGE", "mongo:8"))
                  .asCompatibleSubstituteFor("mongo"))
          .withEnv("GLIBC_TUNABLES", "glibc.pthread.rseq=1")
          .withReplicaSet();

  private static MongoClient client;
  private static MongoTemplate mongo;
  private static TransactionTemplate tx;

  private SimpleMeterRegistry registry;
  private ReminderSlaMetrics slaMetrics;

  @BeforeAll
  static void applyContractSchemaScriptTwiceToProveIdempotency() throws Exception {
    Path scriptPath = resolveContractScript();
    MONGO.copyFileToContainer(
        MountableFile.forHostPath(scriptPath), "/tmp/mongo-notification-ml.js");

    ExecResult first =
        MONGO.execInContainer(
            "mongosh",
            "--quiet",
            "mongodb://localhost:27017/admin",
            "/tmp/mongo-notification-ml.js");
    assertThat(first.getExitCode())
        .as(
            "First run of mongo-notification-ml.js failed: %s %s",
            first.getStdout(), first.getStderr())
        .isZero();

    ExecResult second =
        MONGO.execInContainer(
            "mongosh",
            "--quiet",
            "mongodb://localhost:27017/admin",
            "/tmp/mongo-notification-ml.js");
    assertThat(second.getExitCode())
        .as("Second (idempotent) run failed: %s %s", second.getStdout(), second.getStderr())
        .isZero();

    client = MongoClients.create(MONGO.getReplicaSetUrl("notification"));
    var factory = new SimpleMongoClientDatabaseFactory(client, "notification");
    mongo = new MongoTemplate(factory);
    tx = new TransactionTemplate(new MongoTransactionManager(factory));
  }

  @AfterAll
  static void closeClient() {
    if (client != null) {
      client.close();
    }
  }

  @BeforeEach
  void cleanCollections() {
    // Delete documents rather than dropping collections so the strict $jsonSchema validator stays
    // active for every test!
    mongo.remove(new Query(), COLLECTION);
    mongo.remove(new Query(), ReminderService.APPOINTMENT_STATES);
    mongo.remove(new Query(), ReminderService.PREFERENCES);
    mongo.remove(new Query(), ReminderService.DEVICE_TOKENS);
    registry = new SimpleMeterRegistry();
    slaMetrics = new ReminderSlaMetrics(registry);
  }

  @AfterEach
  void closeMetrics() {
    registry.close();
  }

  private static Path resolveContractScript() {
    for (Path candidate :
        List.of(
            Path.of("contracts/db/mongo-notification-ml.js"),
            Path.of("../../contracts/db/mongo-notification-ml.js"))) {
      if (Files.isRegularFile(candidate)) {
        return candidate.toAbsolutePath().normalize();
      }
    }
    throw new IllegalStateException("Could not locate contracts/db/mongo-notification-ml.js");
  }

  private static Document validReminder(
      String id, String kind, Instant appointmentStart, Instant scheduledAt, Instant dueAt) {
    return new Document("_id", id)
        .append("subjectRef", "Appointment/" + UUID.randomUUID())
        .append("patientId", UUID.randomUUID().toString())
        .append("kind", kind)
        .append("appointmentStart", appointmentStart == null ? null : Date.from(appointmentStart))
        .append("scheduledAt", Date.from(scheduledAt))
        .append("dueAt", Date.from(dueAt))
        .append("status", "scheduled")
        .append("attempts", 0)
        .append("lockedUntil", null)
        .append("deliveries", List.of())
        .append("createdAt", Date.from(scheduledAt))
        .append("updatedAt", Date.from(scheduledAt))
        .append("completedAt", null);
  }

  private static NotificationMessage dummyMessage(String channel) {
    return new NotificationMessage("patient@example.test", "Reminder", "Synthetic content");
  }

  // ---------- Finding 2: strict Mongo $jsonSchema validation ----------

  @Test
  void strictMongoSchemaRejectsLegacyFailedOutcomeAndAcceptsAllReminderOutcomes() {
    Instant now = Instant.parse("2026-12-01T10:00:00Z");
    Clock clock = Clock.fixed(now, ZoneOffset.UTC);
    MongoReminderWorkQueue queue = new MongoReminderWorkQueue(mongo, clock);

    // 1. Prove the strict validator is genuinely active: legacy outcome="failed" must be rejected.
    Document invalidDoc =
        validReminder(UUID.randomUUID().toString(), "t-24h", now.plusSeconds(86_400), now, now);
    invalidDoc.put(
        "deliveries",
        List.of(
            new Document("attemptNo", 1)
                .append("channel", "email")
                .append("outcome", "failed")
                .append("attemptedAt", Date.from(now))));
    assertThatThrownBy(() -> mongo.insert(invalidDoc, COLLECTION))
        .isInstanceOf(DataIntegrityViolationException.class);

    // 2. Transient send failure -> outcome="failed-transient" passes strict validation.
    String transientId = UUID.randomUUID().toString();
    mongo.insert(
        validReminder(
            transientId,
            "t-24h",
            now.plusSeconds(86_400),
            now.minusSeconds(10),
            now.minusSeconds(10)),
        COLLECTION);
    NotificationChannel failingTransient =
        new NotificationChannel() {
          @Override
          public String channelName() {
            return "email";
          }

          @Override
          public NotificationResult send(NotificationMessage message) {
            return NotificationResult.definiteFailure("provider-timeout");
          }
        };
    ReminderSender transientSender =
        new ReminderSender(
            queue,
            List.of(failingTransient),
            registry,
            clock,
            slaMetrics,
            SendRateLimiter.unlimited(),
            true);
    Document claimedTransient = queue.claimNext().orElseThrow();
    assertThat(
            transientSender.sendClaimed(
                claimedTransient, List.of("email"), ReminderSecondReviewFindingsTest::dummyMessage))
        .isTrue();
    Document storedTransient = mongo.findById(transientId, Document.class, COLLECTION);
    assertThat(storedTransient.getString("status")).isEqualTo("scheduled");
    assertThat(storedTransient.getList("deliveries", Document.class).get(0).getString("outcome"))
        .isEqualTo("failed-transient");

    // 3. recordContactUnavailable (clinical 503) -> outcome="failed-transient" passes validation.
    String contactId = UUID.randomUUID().toString();
    mongo.insert(
        validReminder(
            contactId, "t-24h", now.plusSeconds(86_400), now.minusSeconds(5), now.minusSeconds(5)),
        COLLECTION);
    Document claimedContact = queue.claimNext().orElseThrow();
    assertThat(transientSender.recordContactUnavailable(claimedContact, "email")).isTrue();
    Document storedContact = mongo.findById(contactId, Document.class, COLLECTION);
    assertThat(storedContact.getString("status")).isEqualTo("scheduled");
    assertThat(storedContact.getList("deliveries", Document.class).get(0).getString("outcome"))
        .isEqualTo("failed-transient");

    // 4. Permanent error -> outcome="failed-permanent" & status="dead-lettered" passes validation.
    String permId = UUID.randomUUID().toString();
    mongo.insert(
        validReminder(
            permId, "t-24h", now.plusSeconds(86_400), now.minusSeconds(2), now.minusSeconds(2)),
        COLLECTION);
    NotificationChannel failingPermanent =
        new NotificationChannel() {
          @Override
          public String channelName() {
            return "email";
          }

          @Override
          public NotificationResult send(NotificationMessage message) {
            return NotificationResult.definiteFailure("invalid-recipient");
          }
        };
    ReminderSender permSender =
        new ReminderSender(
            queue,
            List.of(failingPermanent),
            registry,
            clock,
            slaMetrics,
            SendRateLimiter.unlimited(),
            true);
    Document claimedPerm = queue.claimNext().orElseThrow();
    assertThat(
            permSender.sendClaimed(
                claimedPerm, List.of("email"), ReminderSecondReviewFindingsTest::dummyMessage))
        .isTrue();
    Document storedPerm = mongo.findById(permId, Document.class, COLLECTION);
    assertThat(storedPerm.getString("status")).isEqualTo("dead-lettered");
    assertThat(storedPerm.getList("deliveries", Document.class).get(0).getString("outcome"))
        .isEqualTo("failed-permanent");

    // 5. not-deliverable status passes strict validation.
    String undelivId = UUID.randomUUID().toString();
    mongo.insert(
        validReminder(
            undelivId, "t-2h", now.plusSeconds(7_200), now.minusSeconds(1), now.minusSeconds(1)),
        COLLECTION);
    Document claimedUndeliv = queue.claimNext().orElseThrow();
    assertThat(queue.markNotDeliverable(claimedUndeliv, "missing-email", now)).isTrue();
    assertThat(mongo.findById(undelivId, Document.class, COLLECTION).getString("status"))
        .isEqualTo("not-deliverable");
  }

  // ---------- Finding 7: channel-disabled is permanent (no 5 futile retries) ----------

  @Test
  void simulatedChannelDefenseInDepthIsPermanentFailureWithoutRetries() {
    Instant now = Instant.parse("2026-12-01T10:00:00Z");
    Clock clock = Clock.fixed(now, ZoneOffset.UTC);
    MongoReminderWorkQueue queue = new MongoReminderWorkQueue(mongo, clock);

    String id = UUID.randomUUID().toString();
    mongo.insert(
        validReminder(
            id, "t-24h", now.plusSeconds(86_400), now.minusSeconds(10), now.minusSeconds(10)),
        COLLECTION);

    NotificationChannel simulated =
        new NotificationChannel() {
          @Override
          public String channelName() {
            return "email";
          }

          @Override
          public boolean simulated() {
            return true;
          }

          @Override
          public NotificationResult send(NotificationMessage message) {
            throw new AssertionError("Simulated channel must not be invoked when disallowed");
          }
        };

    ReminderSender prodSender =
        new ReminderSender(
            queue,
            List.of(simulated),
            registry,
            clock,
            slaMetrics,
            SendRateLimiter.unlimited(),
            false);

    Document claimed = queue.claimNext().orElseThrow();
    assertThat(
            prodSender.sendClaimed(
                claimed, List.of("email"), ReminderSecondReviewFindingsTest::dummyMessage))
        .isTrue();

    Document stored = mongo.findById(id, Document.class, COLLECTION);
    assertThat(stored.getString("status")).isEqualTo("dead-lettered");
    assertThat(stored.getInteger("attempts")).isEqualTo(1);
    Document delivery = stored.getList("deliveries", Document.class).get(0);
    assertThat(delivery.getString("outcome")).isEqualTo("failed-permanent");
    assertThat(delivery.getString("errorCode")).isEqualTo("channel-disabled");
    assertThat(stored.getString("slaOutcome")).isEqualTo("missed");
  }

  // ---------- Finding 3: late reminder cancelled afterwards counts as missed exactly once
  // ----------

  @Test
  void overdueReminderCancelledViaEventCountsAsMissedOnceAndPreDeadlineIsExcluded() {
    Instant dueAt = Instant.parse("2026-12-01T10:00:00Z");
    Instant afterDeadline = Instant.parse("2026-12-01T10:05:30Z");
    Instant beforeDeadline = Instant.parse("2026-12-01T10:04:00Z");

    // Case A: overdue reminder cancelled via ReminderService.onCancelled BEFORE evaluateOverdueSla.
    String overdueApptId = UUID.randomUUID().toString();
    String overdueId = UUID.randomUUID().toString();
    Document overdueDoc =
        validReminder(overdueId, "t-24h", dueAt.plusSeconds(86_400), dueAt, dueAt);
    overdueDoc.put("subjectRef", "Appointment/" + overdueApptId);
    mongo.insert(overdueDoc, COLLECTION);

    // Case B: overdue reminder swept by evaluateOverdueSla FIRST, then cancelled via event.
    String sweptApptId = UUID.randomUUID().toString();
    String sweptId = UUID.randomUUID().toString();
    Document sweptDoc = validReminder(sweptId, "t-24h", dueAt.plusSeconds(86_400), dueAt, dueAt);
    sweptDoc.put("subjectRef", "Appointment/" + sweptApptId);
    mongo.insert(sweptDoc, COLLECTION);

    Clock lateClock = Clock.fixed(afterDeadline, ZoneOffset.UTC);
    MongoReminderWorkQueue lateQueue = new MongoReminderWorkQueue(mongo, lateClock);
    ReminderService lateService = new ReminderService(mongo, tx, lateClock, slaMetrics);

    double missedBefore = slaCount("t-24h", "missed");

    // Cancel overdueApptId first (before evaluateOverdueSla).
    lateService.onCancelled(cancelEvent(overdueApptId, dueAt.plusSeconds(86_400), lateClock));

    Document afterCancel = mongo.findById(overdueId, Document.class, COLLECTION);
    assertThat(afterCancel.getString("status")).isEqualTo("cancelled");
    assertThat(afterCancel.getString("slaOutcome")).isEqualTo("missed");
    assertThat(slaCount("t-24h", "missed")).isEqualTo(missedBefore + 1.0);

    // Now run evaluateOverdueSla: should classify sweptId (+1), and NOT double-count overdueId!
    int sweptCount = lateQueue.evaluateOverdueSla(slaMetrics);
    assertThat(sweptCount).isEqualTo(1);
    assertThat(slaCount("t-24h", "missed")).isEqualTo(missedBefore + 2.0);

    // Now cancel sweptApptId after evaluateOverdueSla: must NOT double-count!
    lateService.onCancelled(cancelEvent(sweptApptId, dueAt.plusSeconds(86_400), lateClock));
    assertThat(mongo.findById(sweptId, Document.class, COLLECTION).getString("status"))
        .isEqualTo("cancelled");
    assertThat(mongo.findById(sweptId, Document.class, COLLECTION).getString("slaOutcome"))
        .isEqualTo("missed");
    assertThat(slaCount("t-24h", "missed")).isEqualTo(missedBefore + 2.0);

    // Case C: pre-deadline cancellation is excluded (0 missed).
    String earlyApptId = UUID.randomUUID().toString();
    String earlyId = UUID.randomUUID().toString();
    Document earlyDoc = validReminder(earlyId, "t-24h", dueAt.plusSeconds(86_400), dueAt, dueAt);
    earlyDoc.put("subjectRef", "Appointment/" + earlyApptId);
    mongo.insert(earlyDoc, COLLECTION);

    Clock earlyClock = Clock.fixed(beforeDeadline, ZoneOffset.UTC);
    ReminderService earlyService = new ReminderService(mongo, tx, earlyClock, slaMetrics);
    earlyService.onCancelled(cancelEvent(earlyApptId, dueAt.plusSeconds(86_400), earlyClock));

    Document earlyAfter = mongo.findById(earlyId, Document.class, COLLECTION);
    assertThat(earlyAfter.getString("status")).isEqualTo("cancelled");
    assertThat(earlyAfter.getString("slaOutcome")).isEqualTo("excluded");
    assertThat(slaCount("t-24h", "missed")).isEqualTo(missedBefore + 2.0);
  }

  @Test
  void overdueCancelledViaClosedRevalidationInFlightCancelAndClaimRecoveryCountsMissedOnce() {
    Instant dueAt = Instant.parse("2026-12-01T10:00:00Z");
    Instant afterDeadline = Instant.parse("2026-12-01T10:05:30Z");
    Clock clock = Clock.fixed(afterDeadline, ZoneOffset.UTC);
    MongoReminderWorkQueue queue = new MongoReminderWorkQueue(mongo, clock);
    double missedBefore = slaCount("t-2h", "missed");

    // 1. cancelClaimForClosedAppointment via ReminderDispatcher
    String closedApptRef = "Appointment/" + UUID.randomUUID();
    mongo.insert(
        new Document("_id", closedApptRef)
            .append("state", "cancelled")
            .append("updatedAt", Date.from(afterDeadline)),
        ReminderService.APPOINTMENT_STATES);
    String closedRemId = UUID.randomUUID().toString();
    Document closedDoc = validReminder(closedRemId, "t-2h", dueAt.plusSeconds(7_200), dueAt, dueAt);
    closedDoc.put("subjectRef", closedApptRef);
    mongo.insert(closedDoc, COLLECTION);

    ReminderSender dummySender =
        new ReminderSender(
            queue, List.of(), registry, clock, slaMetrics, SendRateLimiter.unlimited(), true);
    ReminderDispatcher dispatcher =
        new ReminderDispatcher(
            queue,
            dummySender,
            patientId -> Optional.empty(),
            new MongoPreferenceStore(mongo),
            new MongoDeviceTokenStore(mongo),
            new NotificationTemplateRenderer(),
            new QuietHoursPolicy(),
            clock,
            new ReminderDispatchProperties(),
            NotificationChannelSettings.emailOnly(),
            slaMetrics);

    dispatcher.dispatch(queue.claimNext().orElseThrow());
    Document closedAfter = mongo.findById(closedRemId, Document.class, COLLECTION);
    assertThat(closedAfter.getString("status")).isEqualTo("cancelled");
    assertThat(closedAfter.getString("slaOutcome")).isEqualTo("missed");
    assertThat(slaCount("t-2h", "missed")).isEqualTo(missedBefore + 1.0);

    // 2. finishAttempt with !sent && cancelRequestedAt != null on attempt 5 (also checks Finding
    // 10a:
    //    must NOT increment deadletter.total or send.failed!).
    String inFlightId = UUID.randomUUID().toString();
    Document inFlightDoc =
        validReminder(inFlightId, "t-2h", dueAt.plusSeconds(7_200), dueAt, dueAt);
    inFlightDoc.put("attempts", 4);
    mongo.insert(inFlightDoc, COLLECTION);

    Document inFlightClaim = queue.claimNext().orElseThrow();
    assertThat(inFlightClaim.getInteger("attempts")).isEqualTo(5);

    double deadLetterBefore = registry.counter("shp.notification.deadletter.total").count();
    double sendFailedBefore =
        registry
            .counter("shp.notification.send.failed", "channel", "email", "kind", "t-2h")
            .count();

    NotificationChannel failAfterCancel =
        new NotificationChannel() {
          @Override
          public String channelName() {
            return "email";
          }

          @Override
          public NotificationResult send(NotificationMessage message) {
            // Simulate cancellation arriving while SMTP send was in flight.
            mongo.updateFirst(
                Query.query(Criteria.where("_id").is(inFlightId)),
                new Update().set("cancelRequestedAt", Date.from(afterDeadline)),
                COLLECTION);
            return NotificationResult.definiteFailure("invalid-recipient");
          }
        };
    ReminderSender sender =
        new ReminderSender(
            queue,
            List.of(failAfterCancel),
            registry,
            clock,
            slaMetrics,
            SendRateLimiter.unlimited(),
            true);

    assertThat(
            sender.sendClaimed(
                inFlightClaim, List.of("email"), ReminderSecondReviewFindingsTest::dummyMessage))
        .isTrue();

    Document inFlightAfter = mongo.findById(inFlightId, Document.class, COLLECTION);
    assertThat(inFlightAfter.getString("status")).isEqualTo("cancelled");
    assertThat(inFlightAfter.getString("slaOutcome")).isEqualTo("missed");
    assertThat(slaCount("t-2h", "missed")).isEqualTo(missedBefore + 2.0);
    // Finding 10a: cancelled in-flight must NOT be counted as dead-lettered / terminal send
    // failure.
    assertThat(registry.counter("shp.notification.deadletter.total").count())
        .isEqualTo(deadLetterBefore);
    assertThat(
            registry
                .counter("shp.notification.send.failed", "channel", "email", "kind", "t-2h")
                .count())
        .isEqualTo(sendFailedBefore);

    // 3. recoverExpiredClaims for cancelledInFlight when overdue vs pre-deadline.
    String recoverOverdueId = UUID.randomUUID().toString();
    Document recoverOverdue =
        validReminder(recoverOverdueId, "t-2h", dueAt.plusSeconds(7_200), dueAt, dueAt);
    recoverOverdue.put("status", "sending");
    recoverOverdue.put("attempts", 1);
    recoverOverdue.put("lockedUntil", Date.from(afterDeadline.minusSeconds(10)));
    recoverOverdue.put("sendStartedAt", Date.from(afterDeadline.minusSeconds(130)));
    recoverOverdue.put("cancelRequestedAt", Date.from(afterDeadline.minusSeconds(5)));
    mongo.insert(recoverOverdue, COLLECTION);

    String recoverEarlyId = UUID.randomUUID().toString();
    Instant recentDue = afterDeadline.minusSeconds(60);
    Document recoverEarly =
        validReminder(
            recoverEarlyId, "t-2h", afterDeadline.plusSeconds(7_200), recentDue, recentDue);
    recoverEarly.put("status", "sending");
    recoverEarly.put("attempts", 1);
    recoverEarly.put("lockedUntil", Date.from(afterDeadline.minusSeconds(10)));
    recoverEarly.put("sendStartedAt", Date.from(afterDeadline.minusSeconds(20)));
    recoverEarly.put("cancelRequestedAt", Date.from(afterDeadline.minusSeconds(5)));
    mongo.insert(recoverEarly, COLLECTION);

    assertThat(queue.recoverExpiredClaims(slaMetrics)).isEqualTo(2);
    assertThat(mongo.findById(recoverOverdueId, Document.class, COLLECTION).getString("slaOutcome"))
        .isEqualTo("missed");
    assertThat(mongo.findById(recoverEarlyId, Document.class, COLLECTION).getString("slaOutcome"))
        .isEqualTo("excluded");
    assertThat(slaCount("t-2h", "missed")).isEqualTo(missedBefore + 3.0);

    // Subsequent evaluateOverdueSla finds nothing left to count.
    assertThat(queue.evaluateOverdueSla(slaMetrics)).isZero();
    assertThat(slaCount("t-2h", "missed")).isEqualTo(missedBefore + 3.0);
  }

  // ---------- Finding 4: clean shutdown within pod termination time ----------

  @Test
  void shutdownWaitsForInFlightSendToPersistAndStopsClaimingMore() throws Exception {
    Instant now = Instant.now();
    MongoReminderWorkQueue queue = new MongoReminderWorkQueue(mongo, Clock.systemUTC());
    ReminderDispatchProperties props = new ReminderDispatchProperties();
    props.setConcurrency(2);
    props.setShutdownTimeout(Duration.ofSeconds(5));
    ReminderWorkLoop workLoop = new ReminderWorkLoop(queue, props, slaMetrics, Clock.systemUTC());

    // Insert 10 due reminders.
    for (int i = 0; i < 10; i++) {
      mongo.insert(
          validReminder(
              UUID.randomUUID().toString(),
              "t-24h",
              now.plusSeconds(86_400),
              now.minusSeconds(60 - i),
              now.minusSeconds(60 - i)),
          COLLECTION);
    }

    CountDownLatch inFlightStarted = new CountDownLatch(1);
    AtomicInteger completedInFlight = new AtomicInteger(0);
    AtomicInteger interruptedCount = new AtomicInteger(0);

    ExecutorService caller = Executors.newSingleThreadExecutor();
    try {
      Future<Integer> drainFuture =
          caller.submit(() ->
              workLoop.drainDue(claimed -> {
                inFlightStarted.countDown();
                try {
                  // Simulate SMTP + finishAttempt taking 250ms.
                  Thread.sleep(250);
                } catch (InterruptedException e) {
                  interruptedCount.incrementAndGet();
                  Thread.currentThread().interrupt();
                  return;
                }
                if (queue.finishAttempt(claimed, List.of(), Instant.now(), true, false)) {
                  completedInFlight.incrementAndGet();
                }
              }));

      assertThat(inFlightStarted.await(5, TimeUnit.SECONDS)).isTrue();
      long shutdownStart = System.nanoTime();
      workLoop.shutdown();
      long shutdownMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - shutdownStart);

      assertThat(drainFuture.get(5, TimeUnit.SECONDS)).isGreaterThanOrEqualTo(1);
      // Must finish cleanly without interrupting the active SMTP/DB worker, and stop claiming new
      // ones.
      assertThat(interruptedCount.get()).isZero();
      assertThat(completedInFlight.get()).isBetween(1, 2);
      assertThat(shutdownMs).isLessThan(3_000L);

      long sentCount = mongo.count(Query.query(Criteria.where("status").is("sent")), COLLECTION);
      long scheduledCount =
          mongo.count(Query.query(Criteria.where("status").is("scheduled")), COLLECTION);
      long sendingCount =
          mongo.count(Query.query(Criteria.where("status").is("sending")), COLLECTION);
      assertThat(sentCount).isEqualTo(completedInFlight.get());
      assertThat(sendingCount).isZero();
      assertThat(scheduledCount).isEqualTo(10 - sentCount);
    } finally {
      caller.shutdownNow();
    }
  }

  @Test
  void shutdownInterruptsStuckWorkersAfterBoundedTimeout() throws Exception {
    Instant now = Instant.now();
    MongoReminderWorkQueue queue = new MongoReminderWorkQueue(mongo, Clock.systemUTC());
    ReminderDispatchProperties props = new ReminderDispatchProperties();
    props.setConcurrency(2);
    props.setShutdownTimeout(Duration.ofMillis(300));
    ReminderWorkLoop workLoop = new ReminderWorkLoop(queue, props, slaMetrics, Clock.systemUTC());

    mongo.insert(
        validReminder(
            UUID.randomUUID().toString(),
            "t-24h",
            now.plusSeconds(86_400),
            now.minusSeconds(10),
            now.minusSeconds(10)),
        COLLECTION);

    CountDownLatch stuckStarted = new CountDownLatch(1);
    CountDownLatch stuckInterrupted = new CountDownLatch(1);

    ExecutorService caller = Executors.newSingleThreadExecutor();
    try {
      Future<Integer> drainFuture =
          caller.submit(() ->
              workLoop.drainDue(claimed -> {
                stuckStarted.countDown();
                try {
                  Thread.sleep(60_000);
                } catch (InterruptedException e) {
                  stuckInterrupted.countDown();
                  Thread.currentThread().interrupt();
                }
              }));

      assertThat(stuckStarted.await(5, TimeUnit.SECONDS)).isTrue();
      long start = System.nanoTime();
      workLoop.shutdown();
      long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);

      assertThat(stuckInterrupted.await(2, TimeUnit.SECONDS)).isTrue();
      assertThat(elapsedMs).isLessThan(2_500L);
      drainFuture.get(2, TimeUnit.SECONDS);
    } finally {
      caller.shutdownNow();
    }
  }

  // ---------- Finding 6: N7 retryDeadLetter rejects closed appointment with 409 ----------

  @Test
  void n7RejectsAppointmentReminderForClosedAppointmentButAllowsCancellationNotice() {
    Instant now = Instant.parse("2026-12-01T10:00:00Z");
    Clock clock = Clock.fixed(now, ZoneOffset.UTC);
    ReminderManagementService management =
        new ReminderManagementService(new MongoReminderManagementStore(mongo));

    String closedSubject = "Appointment/" + UUID.randomUUID();
    mongo.insert(
        new Document("_id", closedSubject)
            .append("state", "cancelled")
            .append("updatedAt", Date.from(now)),
        ReminderService.APPOINTMENT_STATES);

    String deadApptId = UUID.randomUUID().toString();
    Document deadAppt =
        validReminder(
            deadApptId,
            "t-24h",
            now.plusSeconds(86_400),
            now.minusSeconds(60),
            now.minusSeconds(60));
    deadAppt.put("subjectRef", closedSubject);
    deadAppt.put("status", "dead-lettered");
    deadAppt.put("attempts", 5);
    mongo.insert(deadAppt, COLLECTION);

    assertThatThrownBy(() -> management.retryDeadLetter(deadApptId, clock))
        .isInstanceOf(ShpException.class)
        .satisfies(ex ->
            assertThat(((ShpException) ex).info().code()).isEqualTo("invalid-state-transition"));
    assertThat(mongo.findById(deadApptId, Document.class, COLLECTION).getString("status"))
        .isEqualTo("dead-lettered");

    // Cancellation notice for the same closed appointment CAN still be retried.
    String deadCancelId = UUID.randomUUID().toString();
    Document deadCancel =
        validReminder(
            deadCancelId,
            "cancellation",
            now.plusSeconds(86_400),
            now.minusSeconds(60),
            now.minusSeconds(60));
    deadCancel.put("subjectRef", closedSubject);
    deadCancel.put("status", "dead-lettered");
    deadCancel.put("attempts", 5);
    mongo.insert(deadCancel, COLLECTION);

    management.retryDeadLetter(deadCancelId, clock);
    assertThat(mongo.findById(deadCancelId, Document.class, COLLECTION).getString("status"))
        .isEqualTo("scheduled");
  }

  // ---------- Finding 10b: reconcileExpiredBacklog cap ----------

  @Test
  void reconcileExpiredBacklogCapsWorkPerCycleSoFreshRemindersAreNotStarved() {
    Instant now = Instant.parse("2026-12-01T10:00:00Z");
    Clock clock = Clock.fixed(now, ZoneOffset.UTC);
    MongoReminderWorkQueue queue = new MongoReminderWorkQueue(mongo, clock);

    // 12 expired reminders (appointment already started) + 1 fresh due reminder.
    for (int i = 0; i < 12; i++) {
      mongo.insert(
          validReminder(
              UUID.randomUUID().toString(),
              "t-24h",
              now.minusSeconds(60),
              now.minusSeconds(3_600),
              now.minusSeconds(3_600)),
          COLLECTION);
    }
    String freshId = UUID.randomUUID().toString();
    mongo.insert(
        validReminder(
            freshId, "t-2h", now.plusSeconds(7_200), now.minusSeconds(5), now.minusSeconds(5)),
        COLLECTION);

    long firstBatch = queue.reconcileExpiredBacklog(Duration.ofHours(2), slaMetrics, 5);
    assertThat(firstBatch).isEqualTo(5L);
    assertThat(slaCount("t-24h", "missed")).isEqualTo(5.0);

    long secondBatch = queue.reconcileExpiredBacklog(Duration.ofHours(2), slaMetrics, 5);
    assertThat(secondBatch).isEqualTo(5L);
    assertThat(slaCount("t-24h", "missed")).isEqualTo(10.0);

    long thirdBatch = queue.reconcileExpiredBacklog(Duration.ofHours(2), slaMetrics, 5);
    assertThat(thirdBatch).isEqualTo(2L);
    assertThat(slaCount("t-24h", "missed")).isEqualTo(12.0);

    // Fresh reminder remained untouched and claimable.
    Document claimedFresh = queue.claimNext().orElseThrow();
    assertThat(claimedFresh.getString("_id")).isEqualTo(freshId);
  }

  // ---------- Finding 10c + Residual Finding 7: rate-limiter interrupt & releaseClaimBeforeSend
  // ----------

  @Test
  void rateLimiterInterruptReleasesClaimImmediatelyInsteadOfHoldingLock() throws Exception {
    Instant now = Instant.parse("2026-12-01T10:00:00Z");
    Clock clock = Clock.fixed(now, ZoneOffset.UTC);
    MongoReminderWorkQueue queue = new MongoReminderWorkQueue(mongo, clock);

    // Exhaust first permit with slow limiter (0.2/sec -> 5s wait for second permit).
    SendRateLimiter slowLimiter = new SendRateLimiter(0.2);
    assertThat(slowLimiter.acquire()).isTrue();

    String id = UUID.randomUUID().toString();
    mongo.insert(
        validReminder(
            id, "t-24h", now.plusSeconds(86_400), now.minusSeconds(10), now.minusSeconds(10)),
        COLLECTION);

    NotificationChannel okChannel =
        new NotificationChannel() {
          @Override
          public String channelName() {
            return "email";
          }

          @Override
          public NotificationResult send(NotificationMessage message) {
            return NotificationResult.success("msg-1");
          }
        };
    ReminderSender sender =
        new ReminderSender(
            queue, List.of(okChannel), registry, clock, slaMetrics, slowLimiter, true);

    Document claimed = queue.claimNext().orElseThrow();
    assertThat(claimed.getInteger("attempts")).isEqualTo(1);

    CountDownLatch started = new CountDownLatch(1);
    CountDownLatch finished = new CountDownLatch(1);
    java.util.concurrent.atomic.AtomicBoolean interruptedPreserved =
        new java.util.concurrent.atomic.AtomicBoolean(false);
    Thread worker =
        new Thread(() -> {
          try {
            started.countDown();
            sender.sendClaimed(
                claimed, List.of("email"), ReminderSecondReviewFindingsTest::dummyMessage);
            interruptedPreserved.set(Thread.currentThread().isInterrupted());
          } finally {
            finished.countDown();
          }
        });
    worker.start();
    assertThat(started.await(2, TimeUnit.SECONDS)).isTrue();
    Thread.sleep(40);
    worker.interrupt();
    assertThat(finished.await(2, TimeUnit.SECONDS)).isTrue();
    assertThat(interruptedPreserved.get()).isTrue();

    // Claim must be released promptly back to scheduled with attempts=0 and lockedUntil=null!
    Document released = mongo.findById(id, Document.class, COLLECTION);
    assertThat(released.getString("status")).isEqualTo("scheduled");
    assertThat(released.getInteger("attempts")).isZero();
    assertThat(released.get("lockedUntil")).isNull();
    assertThat(released.getInteger("preSendInterruptions")).isEqualTo(1);
  }

  @Test
  void releaseClaimBeforeSendRestoresAttemptGuardsSendStartedAtAndDeadLettersAtLimit() {
    Instant now = Instant.parse("2026-12-01T10:00:00Z");
    Clock clock = Clock.fixed(now, ZoneOffset.UTC);
    MongoReminderWorkQueue queue = new MongoReminderWorkQueue(mongo, clock);
    ReminderWorkLoop workLoop =
        new ReminderWorkLoop(queue, new ReminderDispatchProperties(), slaMetrics, clock);

    // 1. Legacy reminder without scheduledAt: releaseClaimBeforeSend restores attempt, preserves
    //    scheduledAt, and increments preSendInterruptions.
    String id = UUID.randomUUID().toString();
    Document legacy =
        validReminder(
            id, "t-24h", now.plusSeconds(86_400), now.minusSeconds(30), now.minusSeconds(30));
    legacy.remove("scheduledAt");
    mongo.insert(legacy, COLLECTION);

    Document claimed = queue.claimNext().orElseThrow();
    workLoop.releaseClaimBeforeSend(claimed);

    Document afterRelease = mongo.findById(id, Document.class, COLLECTION);
    assertThat(afterRelease.getString("status")).isEqualTo("scheduled");
    assertThat(afterRelease.getInteger("attempts")).isZero();
    assertThat(afterRelease.getInteger("preSendInterruptions")).isEqualTo(1);
    assertThat(afterRelease.getDate("scheduledAt")).isEqualTo(Date.from(now.minusSeconds(30)));
    assertThat(afterRelease.getDate("dueAt")).isEqualTo(Date.from(now.plusSeconds(5)));

    // 2. Claim with sendStartedAt != null MUST NOT be released by releaseClaimBeforeSend.
    String inSendId = UUID.randomUUID().toString();
    mongo.insert(
        validReminder(
            inSendId, "t-24h", now.plusSeconds(86_400), now.minusSeconds(10), now.minusSeconds(10)),
        COLLECTION);
    Document inSendClaim = queue.claimNext().orElseThrow();
    assertThat(queue.beginSend(inSendClaim, "email")).isTrue();
    workLoop.releaseClaimBeforeSend(inSendClaim);
    assertThat(mongo.findById(inSendId, Document.class, COLLECTION).getString("status"))
        .isEqualTo("sending");

    // 3. 20th pre-send interruption dead-letters the reminder and records SLA missed once.
    String limitId = UUID.randomUUID().toString();
    Document atLimit =
        validReminder(
            limitId, "t-24h", now.plusSeconds(86_400), now.minusSeconds(10), now.minusSeconds(10));
    atLimit.put("preSendInterruptions", 19);
    mongo.insert(atLimit, COLLECTION);

    double missedBefore = slaCount("t-24h", "missed");
    Document limitClaim = queue.claimNext().orElseThrow();
    workLoop.releaseClaimBeforeSend(limitClaim);

    Document deadLettered = mongo.findById(limitId, Document.class, COLLECTION);
    assertThat(deadLettered.getString("status")).isEqualTo("dead-lettered");
    assertThat(deadLettered.getInteger("preSendInterruptions")).isEqualTo(20);
    assertThat(deadLettered.getString("slaOutcome")).isEqualTo("missed");
    assertThat(slaCount("t-24h", "missed")).isEqualTo(missedBefore + 1.0);
  }

  private static CloudEvent cancelEvent(String appointmentId, Instant start, Clock clock) {
    return CloudEvents.create(
        "scheduling",
        ReminderService.CANCELLED_TYPE,
        "Appointment/" + appointmentId,
        Map.of(
            "appointmentId",
            appointmentId,
            "version",
            2,
            "patientId",
            UUID.randomUUID().toString(),
            "start",
            start.toString(),
            "reason",
            "patient-request",
            "cancelledAt",
            clock.instant().toString()),
        clock,
        Uuids.v7(clock));
  }

  private double slaCount(String kind, String outcome) {
    return registry
        .counter(ReminderSlaMetrics.SLA_METRIC, "kind", kind, "outcome", outcome)
        .count();
  }
}
