package org.shp.notification.infra;

import static org.assertj.core.api.Assertions.assertThat;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.bson.Document;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.shp.data.mongo.MongoInbox;
import org.shp.events.CloudEvent;
import org.shp.events.CloudEvents;
import org.shp.notification.app.AppointmentStatusClient;
import org.shp.notification.app.ContactClient;
import org.shp.notification.app.NotificationChannel;
import org.shp.notification.app.NotificationMessage;
import org.shp.notification.app.NotificationResult;
import org.shp.notification.app.NotificationTemplateRenderer;
import org.shp.notification.app.ReminderDispatcher;
import org.shp.notification.app.ReminderSender;
import org.shp.notification.app.ReminderService;
import org.shp.notification.app.ReminderWorkLoop;
import org.shp.notification.config.NotificationChannelSettings;
import org.shp.notification.config.ReminderDispatchProperties;
import org.shp.notification.domain.NotificationPreferences;
import org.shp.notification.domain.QuietHoursPolicy;
import org.springframework.data.mongodb.MongoDatabaseFactory;
import org.springframework.data.mongodb.MongoTransactionManager;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.SimpleMongoClientDatabaseFactory;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mongodb.MongoDBContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * Regression tests for the fourth-review findings (Findings 1, 2, 5, 6, 7, 8, 9) against real
 * Testcontainers MongoDB (replica set). Synthetic data only.
 */
@Testcontainers
class ReminderFourthReviewFindingsTest {

  @Container
  static final MongoDBContainer MONGO =
      new MongoDBContainer(
              DockerImageName.parse(System.getenv().getOrDefault("SHP_TEST_MONGO_IMAGE", "mongo:8"))
                  .asCompatibleSubstituteFor("mongo"))
          .withEnv("GLIBC_TUNABLES", "glibc.pthread.rseq=1")
          .withReplicaSet();

  static MongoTemplate mongo;
  static TransactionTemplate tx;

  static final class MutableClock extends Clock {
    private Instant now;

    MutableClock(Instant initial) {
      this.now = initial;
    }

    void set(Instant next) {
      this.now = next;
    }

    @Override
    public ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
      return this;
    }

    @Override
    public Instant instant() {
      return now;
    }
  }

  @BeforeAll
  static void setUpAll() {
    MongoDatabaseFactory factory =
        new SimpleMongoClientDatabaseFactory(MONGO.getConnectionString() + "/ntf_fourth_review");
    mongo = new MongoTemplate(factory);
    tx = new TransactionTemplate(new MongoTransactionManager(factory));
  }

  @BeforeEach
  void clean() {
    mongo.dropCollection("reminders");
    mongo.dropCollection("reminder_appointment_states");
    mongo.dropCollection("preferences");
    mongo.dropCollection("device_tokens");
    mongo.dropCollection("inbox");
  }

  // Finding 1: Consent — saved preferences naming only disabled channels must return empty list
  // (not-deliverable), no fallback to email; absent preferences keep enabled channels as default.
  @Test
  void finding1_savedDisabledOnlyPreferencesDoNotFallBackToEmail() {
    NotificationChannelSettings settings = NotificationChannelSettings.emailOnly();
    NotificationPreferences pushOnly =
        new NotificationPreferences(List.of("push"), "vi", null, null);

    assertThat(settings.resolveReminderPriority(Optional.of(pushOnly))).isEmpty();
    assertThat(settings.resolveReminderPriority(Optional.empty())).containsExactly("email");

    MutableClock clock = new MutableClock(Instant.parse("2026-12-23T08:00:00Z"));
    UUID patientId = UUID.randomUUID();
    String appointmentId = UUID.randomUUID().toString();
    mongo.insert(
        new Document("_id", patientId.toString())
            .append("channels", List.of("push"))
            .append("locale", "vi")
            .append("version", 1L)
            .append("updatedAt", Date.from(clock.instant())),
        "preferences");

    AtomicBoolean emailSent = new AtomicBoolean(false);
    NotificationChannel emailChannel =
        new NotificationChannel() {
          @Override
          public String channelName() {
            return "email";
          }

          @Override
          public NotificationResult send(NotificationMessage message) {
            emailSent.set(true);
            return NotificationResult.success("msg-1");
          }
        };

    MongoReminderWorkQueue queue = new MongoReminderWorkQueue(mongo, clock);
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    ReminderSlaMetrics slaMetrics = new ReminderSlaMetrics(registry);
    ReminderSender sender =
        new ReminderSender(
            queue,
            List.of(emailChannel),
            registry,
            clock,
            slaMetrics,
            SendRateLimiter.unlimited(),
            true);
    ReminderDispatchProperties props = new ReminderDispatchProperties();
    props.setManageBaseUrl("https://app.shp.example.org/appointments");
    ReminderDispatcher dispatcher =
        new ReminderDispatcher(
            queue,
            sender,
            id -> Optional.of(new ContactClient.Contact("+84900000001", "pat@example.test", "vi")),
            new MongoPreferenceStore(mongo),
            new MongoDeviceTokenStore(mongo),
            new NotificationTemplateRenderer(),
            new QuietHoursPolicy(),
            clock,
            props,
            settings,
            slaMetrics);

    String reminderId = UUID.randomUUID().toString();
    insertReminder(
        reminderId,
        patientId.toString(),
        "Appointment/" + appointmentId,
        "t-24h",
        clock.instant().plus(Duration.ofHours(24)),
        clock.instant().minusSeconds(10),
        clock.instant().minusSeconds(10));

    Document claimed = queue.claimNext().orElseThrow();
    dispatcher.dispatch(claimed);

    assertThat(emailSent.get()).isFalse();
    Document stored = mongo.findById(reminderId, Document.class, "reminders");
    assertThat(stored.getString("status")).isEqualTo("not-deliverable");
    assertThat(stored.getString("undeliverableReason")).isEqualTo("channel-disabled");
  }

  // Finding 2: Quiet hours — T-24h deferred from 22:00 to 07:00 ICT must not expire after 2h
  // maxLateness; it must be sent at 07:00, and a technical retry must not extend expiry past 09:00.
  @Test
  void finding2_quietHoursDeferredReminderSentAt0700AndTechnicalRetryDoesNotExtendExpiry() {
    // 22:00 ICT (Asia/Ho_Chi_Minh, UTC+7) = 15:00 UTC
    Instant tenPmIct = Instant.parse("2026-12-23T15:00:00Z");
    Instant nextDay0030Ict = Instant.parse("2026-12-23T17:30:00Z");
    Instant nextDay0700Ict = Instant.parse("2026-12-24T00:00:00Z");
    Instant appointmentStart = tenPmIct.plus(Duration.ofHours(24));

    MutableClock clock = new MutableClock(tenPmIct);
    UUID patientId = UUID.randomUUID();
    mongo.insert(
        new Document("_id", patientId.toString())
            .append("channels", List.of("email"))
            .append("locale", "vi")
            .append("quietStart", "22:00")
            .append("quietEnd", "07:00")
            .append("version", 1L)
            .append("updatedAt", Date.from(tenPmIct)),
        "preferences");

    AtomicReference<NotificationMessage> sentMessage = new AtomicReference<>();
    NotificationChannel emailChannel =
        new NotificationChannel() {
          @Override
          public String channelName() {
            return "email";
          }

          @Override
          public NotificationResult send(NotificationMessage message) {
            sentMessage.set(message);
            return NotificationResult.success("msg-quiet");
          }
        };

    MongoReminderWorkQueue queue = new MongoReminderWorkQueue(mongo, clock);
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    ReminderSlaMetrics slaMetrics = new ReminderSlaMetrics(registry);
    ReminderSender sender =
        new ReminderSender(
            queue,
            List.of(emailChannel),
            registry,
            clock,
            slaMetrics,
            SendRateLimiter.unlimited(),
            true);
    ReminderDispatchProperties props = new ReminderDispatchProperties();
    props.setMaxLateness(Duration.ofHours(2));
    props.setManageBaseUrl("https://app.shp.example.org/appointments");
    ReminderDispatcher dispatcher =
        new ReminderDispatcher(
            queue,
            sender,
            id -> Optional.of(new ContactClient.Contact("+84900000002", "pat@example.test", "vi")),
            new MongoPreferenceStore(mongo),
            new MongoDeviceTokenStore(mongo),
            new NotificationTemplateRenderer(),
            new QuietHoursPolicy(),
            clock,
            props,
            NotificationChannelSettings.emailOnly(),
            slaMetrics);

    String reminderId = UUID.randomUUID().toString();
    insertReminder(
        reminderId,
        patientId.toString(),
        "Appointment/" + UUID.randomUUID(),
        "t-24h",
        appointmentStart,
        tenPmIct,
        tenPmIct);

    // At 22:00 ICT: claimed and deferred to 07:00 ICT.
    Document firstClaim = queue.claimNext().orElseThrow();
    dispatcher.dispatch(firstClaim);
    Document deferred = mongo.findById(reminderId, Document.class, "reminders");
    assertThat(deferred.getString("status")).isEqualTo("scheduled");
    assertThat(deferred.getDate("dueAt").toInstant()).isEqualTo(nextDay0700Ict);
    assertThat(deferred.getDate("slaScheduledAt").toInstant()).isEqualTo(nextDay0700Ict);

    // At 00:30 ICT (2.5h after 22:00): backlog reconciliation MUST NOT expire it.
    clock.set(nextDay0030Ict);
    long expired = queue.reconcileExpiredBacklog(Duration.ofHours(2), slaMetrics);
    assertThat(expired).isZero();
    assertThat(mongo.findById(reminderId, Document.class, "reminders").getString("status"))
        .isEqualTo("scheduled");

    // At 07:00 ICT: claimed and sent on time (not expired).
    clock.set(nextDay0700Ict);
    Document secondClaim = queue.claimNext().orElseThrow();
    dispatcher.dispatch(secondClaim);
    Document sent = mongo.findById(reminderId, Document.class, "reminders");
    assertThat(sent.getString("status")).isEqualTo("sent");
    assertThat(sent.getString("slaOutcome")).isEqualTo("met");
    assertThat(sentMessage.get()).isNotNull();

    // Technical retry must NOT extend expiry beyond 07:00 + 2h (09:00 ICT).
    String retryId = UUID.randomUUID().toString();
    mongo.insert(
        new Document("_id", retryId)
            .append("subjectRef", "Appointment/" + UUID.randomUUID())
            .append("patientId", patientId.toString())
            .append("kind", "t-24h")
            .append("appointmentStart", Date.from(appointmentStart))
            .append("scheduledAt", Date.from(tenPmIct))
            .append("slaScheduledAt", Date.from(nextDay0700Ict))
            // Technical retry pushed dueAt to 09:05 ICT, past 07:00 + 2h.
            .append("dueAt", Date.from(nextDay0700Ict.plus(Duration.ofMinutes(125))))
            .append("status", "scheduled")
            .append("attempts", 2)
            .append("deliveries", List.of())
            .append("createdAt", Date.from(tenPmIct))
            .append("updatedAt", Date.from(nextDay0700Ict)),
        "reminders");
    clock.set(nextDay0700Ict.plus(Duration.ofMinutes(125)));
    long expiredRetry = queue.reconcileExpiredBacklog(Duration.ofHours(2), slaMetrics);
    assertThat(expiredRetry).isEqualTo(1L);
    assertThat(mongo.findById(retryId, Document.class, "reminders").getString("cancelReason"))
        .isEqualTo("expired");
  }

  // Finding 4: Cancellation race — check authoritative scheduling status immediately before
  // transmission: closed or moved -> do not send; unavailable -> transient failure retry within
  // expiry; open at same start -> send.
  @Test
  void finding4_authoritativeSchedulingCheckBlocksClosedMovedAndRetriesOnUnavailable() {
    Instant now = Instant.parse("2026-12-23T08:00:00Z");
    Instant appointmentStart = now.plus(Duration.ofHours(24));
    MutableClock clock = new MutableClock(now);
    UUID patientId = UUID.randomUUID();

    AtomicBoolean emailSent = new AtomicBoolean(false);
    NotificationChannel emailChannel =
        new NotificationChannel() {
          @Override
          public String channelName() {
            return "email";
          }

          @Override
          public NotificationResult send(NotificationMessage message) {
            emailSent.set(true);
            return NotificationResult.success("msg-auth");
          }
        };

    MongoReminderWorkQueue queue = new MongoReminderWorkQueue(mongo, clock);
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    ReminderSlaMetrics slaMetrics = new ReminderSlaMetrics(registry);
    ReminderSender sender =
        new ReminderSender(
            queue,
            List.of(emailChannel),
            registry,
            clock,
            slaMetrics,
            SendRateLimiter.unlimited(),
            true);
    ReminderDispatchProperties props = new ReminderDispatchProperties();
    props.setManageBaseUrl("https://app.shp.example.org/appointments");

    AtomicReference<
            java.util.function.Supplier<Optional<AppointmentStatusClient.AppointmentStatus>>>
        schedulingBehavior = new AtomicReference<>();
    AppointmentStatusClient statusClient = id -> schedulingBehavior.get().get();

    ReminderDispatcher dispatcher =
        new ReminderDispatcher(
            queue,
            sender,
            id -> Optional.of(new ContactClient.Contact("+84900000004", "pat@example.test", "vi")),
            new MongoPreferenceStore(mongo),
            new MongoDeviceTokenStore(mongo),
            new NotificationTemplateRenderer(),
            new QuietHoursPolicy(),
            clock,
            props,
            NotificationChannelSettings.emailOnly(),
            slaMetrics,
            statusClient);

    // 1. Cancelled in scheduling (not yet in local appointment states) -> cancelled, NOT sent.
    String closedId = UUID.randomUUID().toString();
    insertReminder(
        closedId,
        patientId.toString(),
        "Appointment/" + UUID.randomUUID(),
        "t-24h",
        appointmentStart,
        now.minusSeconds(10),
        now.minusSeconds(10));
    schedulingBehavior.set(() ->
        Optional.of(new AppointmentStatusClient.AppointmentStatus("cancelled", appointmentStart)));
    dispatcher.dispatch(queue.claimNext().orElseThrow());
    assertThat(emailSent.get()).isFalse();
    Document closedDoc = mongo.findById(closedId, Document.class, "reminders");
    assertThat(closedDoc.getString("status")).isEqualTo("cancelled");
    assertThat(closedDoc.getString("cancelReason")).isEqualTo("appointment-closed");

    // 2. Moved to a different start time in scheduling -> cancelled (appointment-moved), NOT sent.
    String movedId = UUID.randomUUID().toString();
    insertReminder(
        movedId,
        patientId.toString(),
        "Appointment/" + UUID.randomUUID(),
        "t-24h",
        appointmentStart,
        now.minusSeconds(10),
        now.minusSeconds(10));
    schedulingBehavior.set(() ->
        Optional.of(
            new AppointmentStatusClient.AppointmentStatus(
                "booked", appointmentStart.plus(Duration.ofHours(2)))));
    dispatcher.dispatch(queue.claimNext().orElseThrow());
    assertThat(emailSent.get()).isFalse();
    Document movedDoc = mongo.findById(movedId, Document.class, "reminders");
    assertThat(movedDoc.getString("status")).isEqualTo("cancelled");
    assertThat(movedDoc.getString("cancelReason")).isEqualTo("appointment-moved");

    // 3. Scheduling service unavailable -> NOT sent blindly; recorded as transient failure for
    //    retry, and succeeds once scheduling recovers within expiry.
    String retryId = UUID.randomUUID().toString();
    insertReminder(
        retryId,
        patientId.toString(),
        "Appointment/" + UUID.randomUUID(),
        "t-24h",
        appointmentStart,
        now.minusSeconds(10),
        now.minusSeconds(10));
    schedulingBehavior.set(() -> {
      throw new org.shp.web.errors.ShpException("dependency-unavailable");
    });
    dispatcher.dispatch(queue.claimNext().orElseThrow());
    assertThat(emailSent.get()).isFalse();
    Document transientDoc = mongo.findById(retryId, Document.class, "reminders");
    assertThat(transientDoc.getString("status")).isEqualTo("scheduled");
    assertThat(transientDoc.getInteger("attempts")).isEqualTo(1);
    assertThat(transientDoc.getList("deliveries", Document.class).get(0).getString("errorCode"))
        .isEqualTo("scheduling-unavailable");

    // Scheduling recovers -> next retry succeeds.
    clock.set(now.plus(Duration.ofMinutes(2)));
    schedulingBehavior.set(() ->
        Optional.of(new AppointmentStatusClient.AppointmentStatus("booked", appointmentStart)));
    dispatcher.dispatch(queue.claimNext().orElseThrow());
    assertThat(emailSent.get()).isTrue();
    assertThat(mongo.findById(retryId, Document.class, "reminders").getString("status"))
        .isEqualTo("sent");
  }

  // Finding 5: SLA on cancellation — classify with cancelRequestedAt (10:04:59), not attempt end
  // (10:05:01); also persist cancelRequestedAt when missing.
  @Test
  void finding5_cancellationSlaUsesCancelRequestedAtNotFinishTime() {
    Instant scheduledAt = Instant.parse("2026-12-23T10:00:00Z");
    Instant cancelRequestedAt = Instant.parse("2026-12-23T10:04:59Z");
    Instant attemptFinishedAt = Instant.parse("2026-12-23T10:05:01Z");

    MutableClock clock = new MutableClock(Instant.parse("2026-12-23T10:04:50Z"));
    MongoReminderWorkQueue queue = new MongoReminderWorkQueue(mongo, clock);

    String id1 = UUID.randomUUID().toString();
    insertReminder(
        id1,
        UUID.randomUUID().toString(),
        "Appointment/" + UUID.randomUUID(),
        "t-24h",
        scheduledAt.plus(Duration.ofHours(24)),
        scheduledAt,
        scheduledAt);

    Document claimed = queue.claimNext().orElseThrow();
    assertThat(queue.beginSend(claimed, "email")).isTrue();

    // Cancellation arrives at 10:04:59 (before 10:05:00 SLA deadline).
    mongo.updateFirst(
        Query.query(Criteria.where("_id").is(id1)),
        new org.springframework.data.mongodb.core.query.Update()
            .set("cancelRequestedAt", Date.from(cancelRequestedAt))
            .set("cancelReason", "appointment-cancelled"),
        "reminders");

    // Failed send attempt finishes at 10:05:01 (after 10:05:00 deadline).
    clock.set(attemptFinishedAt);
    Document delivery =
        new Document("attemptNo", 1)
            .append("channel", "email")
            .append("outcome", "failed-transient")
            .append("errorCode", "provider-timeout")
            .append("attemptedAt", Date.from(attemptFinishedAt));
    assertThat(queue.finishAttempt(claimed, List.of(delivery), attemptFinishedAt, false, false))
        .isTrue();

    Document stored = mongo.findById(id1, Document.class, "reminders");
    assertThat(stored.getString("status")).isEqualTo("cancelled");
    assertThat(stored.getString("slaOutcome")).isEqualTo("excluded");
    assertThat(MongoReminderWorkQueue.recordedSlaOutcome(claimed)).isEqualTo("excluded");

    // Also verify cancelClaimForClosedAppointment persists cancelRequestedAt when missing.
    String id2 = UUID.randomUUID().toString();
    clock.set(Instant.parse("2026-12-23T10:03:00Z"));
    insertReminder(
        id2,
        UUID.randomUUID().toString(),
        "Appointment/" + UUID.randomUUID(),
        "t-2h",
        scheduledAt.plus(Duration.ofHours(2)),
        scheduledAt,
        scheduledAt);
    Document claimed2 = queue.claimNext().orElseThrow();
    assertThat(
            queue.cancelClaimForClosedAppointment(claimed2, "appointment-closed", clock.instant()))
        .isTrue();
    Document stored2 = mongo.findById(id2, Document.class, "reminders");
    assertThat(stored2.getDate("cancelRequestedAt")).isNotNull();
    assertThat(stored2.getString("slaOutcome")).isEqualTo("excluded");
  }

  // Finding 6: SLA counters increment only after outer transaction commits; rolled-back & retried
  // event counts once.
  @Test
  void finding6_slaCounterIncrementsOnlyAfterOuterTransactionCommits() {
    Instant scheduledAt = Instant.parse("2026-12-23T10:00:00Z");
    Instant cancelTime = Instant.parse("2026-12-23T10:10:00Z"); // past 5-minute SLA
    MutableClock clock = new MutableClock(cancelTime);

    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    ReminderSlaMetrics slaMetrics = new ReminderSlaMetrics(registry);
    ReminderService service = new ReminderService(mongo, tx, clock, slaMetrics);
    MongoInbox inbox = new MongoInbox(mongo, tx, clock);

    UUID appointmentId = UUID.randomUUID();
    UUID patientId = UUID.randomUUID();
    String reminderId = UUID.randomUUID().toString();
    insertReminder(
        reminderId,
        patientId.toString(),
        "Appointment/" + appointmentId,
        "t-24h",
        scheduledAt.plus(Duration.ofHours(24)),
        scheduledAt,
        scheduledAt);

    CloudEvent cancelEvent =
        CloudEvents.create(
            "scheduling",
            ReminderService.CANCELLED_TYPE,
            "Appointment/" + appointmentId,
            Map.of(
                "appointmentId", appointmentId.toString(),
                "patientId", patientId.toString(),
                "start", scheduledAt.plus(Duration.ofHours(24)).toString()));

    // Attempt 1: outer MongoInbox transaction rolls back after ReminderService.onCancelled ran.
    try {
      inbox.handleOnce(
          ReminderService.CONSUMER,
          cancelEvent,
          () -> {
            service.onCancelled(cancelEvent);
            throw new IllegalStateException("simulated outer tx rollback");
          });
    } catch (IllegalStateException expected) {
      // expected rollback
    }

    // Counter MUST still be 0 because the outer transaction rolled back.
    double countAfterRollback =
        registry
                    .find("shp.notification.reminder.sla.total")
                    .tag("kind", "t-24h")
                    .tag("outcome", "missed")
                    .counter()
                == null
            ? 0.0
            : registry
                .find("shp.notification.reminder.sla.total")
                .tag("kind", "t-24h")
                .tag("outcome", "missed")
                .counter()
                .count();
    assertThat(countAfterRollback).isZero();

    // Attempt 2: retried event commits cleanly -> counter increments ONCE.
    assertThat(
            inbox.handleOnce(
                ReminderService.CONSUMER, cancelEvent, () -> service.onCancelled(cancelEvent)))
        .isTrue();

    double countAfterCommit =
        registry
            .find("shp.notification.reminder.sla.total")
            .tag("kind", "t-24h")
            .tag("outcome", "missed")
            .counter()
            .count();
    assertThat(countAfterCommit).isEqualTo(1.0);
  }

  // Finding 7: Shutdown — concurrency=1 must run through the executor that shutdown waits for.
  @Test
  void finding7_concurrencyOneRunsThroughExecutorAndShutdownWaitsForIt() throws Exception {
    MutableClock clock = new MutableClock(Instant.parse("2026-12-23T08:00:00Z"));
    MongoReminderWorkQueue queue = new MongoReminderWorkQueue(mongo, clock);
    insertReminder(
        UUID.randomUUID().toString(),
        UUID.randomUUID().toString(),
        "Appointment/" + UUID.randomUUID(),
        "t-24h",
        clock.instant().plus(Duration.ofHours(24)),
        clock.instant().minusSeconds(10),
        clock.instant().minusSeconds(10));

    ReminderDispatchProperties props = new ReminderDispatchProperties();
    props.setConcurrency(1);
    props.setShutdownTimeout(Duration.ofSeconds(5));
    ReminderWorkLoop loop = new ReminderWorkLoop(queue, props, null, clock);

    CountDownLatch started = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    AtomicBoolean completed = new AtomicBoolean(false);
    AtomicReference<String> workerThreadName = new AtomicReference<>();

    Thread caller =
        new Thread(
            () ->
                loop.drainDue(doc -> {
                  workerThreadName.set(Thread.currentThread().getName());
                  started.countDown();
                  try {
                    release.await(5, TimeUnit.SECONDS);
                  } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                  }
                  completed.set(true);
                }),
            "scheduler-caller");
    caller.start();

    assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
    // Must execute on a reminder-worker thread, NOT on the scheduler-caller thread.
    assertThat(workerThreadName.get()).startsWith("reminder-worker-");

    // Start shutdown in another thread; it must block until the in-flight worker finishes.
    CountDownLatch shutdownFinished = new CountDownLatch(1);
    Thread stopper =
        new Thread(() -> {
          loop.shutdown();
          shutdownFinished.countDown();
        });
    stopper.start();

    assertThat(shutdownFinished.await(200, TimeUnit.MILLISECONDS)).isFalse();
    release.countDown();
    assertThat(shutdownFinished.await(5, TimeUnit.SECONDS)).isTrue();
    assertThat(completed.get()).isTrue();
    caller.join(5000);
  }

  // Finding 8: Delivery history — capped at last 15 entries with real MongoDB validator across >15
  // attempts (repeated N7 retries); attempt numbers and duplicate protection do not depend on
  // dropped entries.
  @Test
  void finding8_deliveryHistoryCappedAt15UnderRealMongoValidatorAcrossRepeatedRetries() {
    // Apply the exact reminders validator from contracts/db/mongo-notification-ml.js.
    Document validator =
        Document.parse(
            """
            {
              "$jsonSchema": {
                "bsonType": "object",
                "required": ["_id", "subjectRef", "patientId", "kind", "dueAt", "status", "attempts", "createdAt", "updatedAt"],
                "properties": {
                  "subjectRef": { "bsonType": "string", "pattern": "^(Appointment|DocumentReference)/[0-9a-f-]{36}$" },
                  "kind": { "enum": ["booking-confirmation", "t-24h", "t-6h-risk", "t-2h", "cancellation", "result-available"] },
                  "status": { "enum": ["scheduled", "sending", "sent", "cancelled", "dead-lettered", "not-deliverable"] },
                  "attempts": { "bsonType": "int", "minimum": 0, "maximum": 5 },
                  "dueAt": { "bsonType": "date" },
                  "deliveries": {
                    "bsonType": "array",
                    "maxItems": 15,
                    "items": {
                      "bsonType": "object",
                      "required": ["attemptNo", "channel", "outcome", "attemptedAt"],
                      "properties": {
                        "channel": { "enum": ["push", "sms", "email"] },
                        "outcome": { "enum": ["accepted", "failed-transient", "failed-permanent"] }
                      }
                    }
                  }
                }
              }
            }
            """);
    mongo.executeCommand(
        new Document("create", "reminders")
            .append("validator", validator)
            .append("validationLevel", "strict"));

    Instant start = Instant.parse("2026-12-23T08:00:00Z");
    MutableClock clock = new MutableClock(start);
    MongoReminderWorkQueue queue = new MongoReminderWorkQueue(mongo, clock);
    MongoReminderManagementStore management = new MongoReminderManagementStore(mongo);

    String reminderId = UUID.randomUUID().toString();
    insertReminder(
        reminderId,
        UUID.randomUUID().toString(),
        "Appointment/" + UUID.randomUUID(),
        "t-24h",
        start.plus(Duration.ofDays(7)),
        start,
        start);

    // Run 4 rounds of 5 failed attempts (20 total attempts > 15 maxItems), retrying via N7 between
    // rounds.
    int totalAttempts = 0;
    for (int round = 0; round < 4; round++) {
      for (int attempt = 1; attempt <= 5; attempt++) {
        Document claimed = queue.claimNext().orElseThrow();
        assertThat(claimed.getInteger("attempts")).isEqualTo(attempt);
        totalAttempts++;
        Document delivery =
            new Document("attemptNo", attempt)
                .append("channel", "email")
                .append("outcome", "failed-transient")
                .append("errorCode", "err-" + totalAttempts)
                .append("attemptedAt", Date.from(clock.instant()));
        assertThat(queue.finishAttempt(claimed, List.of(delivery), clock.instant(), false, false))
            .isTrue();
        clock.set(clock.instant().plus(Duration.ofHours(2)));
      }
      Document dl = mongo.findById(reminderId, Document.class, "reminders");
      assertThat(dl.getString("status")).isEqualTo("dead-lettered");
      if (round < 3) {
        assertThat(management.retryDeadLetter(reminderId, clock.instant())).isTrue();
      }
    }

    Document stored = mongo.findById(reminderId, Document.class, "reminders");
    List<Document> deliveries = stored.getList("deliveries", Document.class);
    assertThat(deliveries).hasSize(15);
    assertThat(deliveries.get(0).getString("errorCode")).isEqualTo("err-6");
    assertThat(deliveries.get(14).getString("errorCode")).isEqualTo("err-20");

    // Retry once more and verify duplicate protection (unknownOutcomes) still dead-letters on 2nd
    // unknown outcome independently of dropped delivery history.
    assertThat(management.retryDeadLetter(reminderId, clock.instant())).isTrue();
    Document u1 = queue.claimNext().orElseThrow();
    assertThat(
            queue.finishUnknownAttempt(
                u1,
                List.of(
                    new Document("attemptNo", 1)
                        .append("channel", "email")
                        .append("outcome", "failed-transient")
                        .append("errorCode", "unknown-1")
                        .append("attemptedAt", Date.from(clock.instant()))),
                clock.instant()))
        .isTrue();
    clock.set(clock.instant().plus(Duration.ofMinutes(2)));
    Document u2 = queue.claimNext().orElseThrow();
    assertThat(
            queue.finishUnknownAttempt(
                u2,
                List.of(
                    new Document("attemptNo", 2)
                        .append("channel", "email")
                        .append("outcome", "failed-transient")
                        .append("errorCode", "unknown-2")
                        .append("attemptedAt", Date.from(clock.instant()))),
                clock.instant()))
        .isTrue();
    Document afterUnknown = mongo.findById(reminderId, Document.class, "reminders");
    assertThat(afterUnknown.getString("status")).isEqualTo("dead-lettered");
    assertThat(afterUnknown.getList("deliveries", Document.class)).hasSize(15);
  }

  // Finding 9: Links — email links to /appointments without an appointment id.
  @Test
  void finding9_emailManageLinkPointsToAppointmentsWithoutId() {
    MutableClock clock = new MutableClock(Instant.parse("2026-12-23T08:00:00Z"));
    UUID patientId = UUID.randomUUID();
    String appointmentId = UUID.randomUUID().toString();

    AtomicReference<NotificationMessage> captured = new AtomicReference<>();
    NotificationChannel emailChannel =
        new NotificationChannel() {
          @Override
          public String channelName() {
            return "email";
          }

          @Override
          public NotificationResult send(NotificationMessage message) {
            captured.set(message);
            return NotificationResult.success("msg-link");
          }
        };

    MongoReminderWorkQueue queue = new MongoReminderWorkQueue(mongo, clock);
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    ReminderSender sender =
        new ReminderSender(
            queue,
            List.of(emailChannel),
            registry,
            clock,
            new ReminderSlaMetrics(registry),
            SendRateLimiter.unlimited(),
            true);
    ReminderDispatchProperties props = new ReminderDispatchProperties();
    props.setManageBaseUrl("https://app.shp.example.org/appointments/");
    ReminderDispatcher dispatcher =
        new ReminderDispatcher(
            queue,
            sender,
            id -> Optional.of(new ContactClient.Contact("+84900000009", "pat@example.test", "en")),
            new MongoPreferenceStore(mongo),
            new MongoDeviceTokenStore(mongo),
            new NotificationTemplateRenderer(),
            new QuietHoursPolicy(),
            clock,
            props,
            NotificationChannelSettings.emailOnly(),
            new ReminderSlaMetrics(registry));

    String reminderId = UUID.randomUUID().toString();
    insertReminder(
        reminderId,
        patientId.toString(),
        "Appointment/" + appointmentId,
        "t-24h",
        clock.instant().plus(Duration.ofHours(24)),
        clock.instant().minusSeconds(10),
        clock.instant().minusSeconds(10));

    dispatcher.dispatch(queue.claimNext().orElseThrow());

    assertThat(captured.get()).isNotNull();
    assertThat(captured.get().content()).contains("https://app.shp.example.org/appointments");
    assertThat(captured.get().content()).doesNotContain(appointmentId);
  }

  private void insertReminder(
      String id,
      String patientId,
      String subjectRef,
      String kind,
      Instant appointmentStart,
      Instant scheduledAt,
      Instant dueAt) {
    mongo.insert(
        new Document("_id", id)
            .append("subjectRef", subjectRef)
            .append("patientId", patientId)
            .append("kind", kind)
            .append("appointmentStart", Date.from(appointmentStart))
            .append("scheduledAt", Date.from(scheduledAt))
            .append("dueAt", Date.from(dueAt))
            .append("status", "scheduled")
            .append("attempts", 0)
            .append("deliveries", List.of())
            .append("createdAt", Date.from(scheduledAt))
            .append("updatedAt", Date.from(scheduledAt)),
        "reminders");
  }
}
