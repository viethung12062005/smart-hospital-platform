package org.shp.notification.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.DoubleSupplier;
import org.bson.Document;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.shp.events.CloudEvent;
import org.shp.events.CloudEvents;
import org.shp.notification.domain.NotificationPreferences;
import org.shp.notification.infra.MongoDeviceTokenStore;
import org.shp.notification.infra.MongoDpoAlertQueue;
import org.shp.notification.infra.MongoPreferenceStore;
import org.shp.notification.infra.MongoReminderWorkQueue;
import org.shp.notification.infra.ReminderSlaMetrics;
import org.shp.web.errors.ShpException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mongodb.MongoDBContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * End-to-end integration tests through real Spring Boot scheduling, real SmtpEmailChannel over TCP
 * sockets, and Testcontainers MongoDB covering the email-only decision and findings 1-13.
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {
      "shp.auth.authority=https://idp.test/realms/shp",
      "shp.auth.audience=shp-api",
      "shp.notification.enabled-channels=email",
      "shp.notification.channel.email.mode=real",
      "shp.notification.channel.email.from=noreply@shp.example.test",
      "shp.otp.email.mode=real",
      "shp.notification.reminders.poll-interval-ms=100",
      "shp.notification.reminders.max-sends-per-second=0",
      "shp.notification.reminders.manage-base-url=https://app.shp.example.org/appointments"
    })
@Testcontainers
class ReminderEmailOnlyAndFindingsIntegrationTest {

  private static final ZoneId BUSINESS_ZONE = ZoneId.of("Asia/Ho_Chi_Minh");
  private static final DateTimeFormatter HH_MM = DateTimeFormatter.ofPattern("HH:mm");

  @Container @ServiceConnection
  static final MongoDBContainer MONGO =
      new MongoDBContainer(
              DockerImageName.parse(System.getenv().getOrDefault("SHP_TEST_MONGO_IMAGE", "mongo:8"))
                  .asCompatibleSubstituteFor("mongo"))
          .withEnv("GLIBC_TUNABLES", "glibc.pthread.rseq=1")
          .withReplicaSet();

  static final ConcurrentDelayedSmtpServer SMTP = new ConcurrentDelayedSmtpServer();

  @DynamicPropertySource
  static void smtpProps(DynamicPropertyRegistry registry) {
    registry.add("spring.mail.host", () -> "127.0.0.1");
    registry.add("spring.mail.port", SMTP::port);
  }

  @AfterAll
  static void shutdownSmtp() {
    SMTP.close();
  }

  @Autowired MongoTemplate mongo;
  @Autowired MongoPreferenceStore preferenceStore;
  @Autowired MongoDeviceTokenStore deviceTokenStore;
  @Autowired MongoReminderWorkQueue workQueue;
  @Autowired ReminderWorkLoop workLoop;
  @Autowired ReminderService reminderService;
  @Autowired ReminderManagementService managementService;
  @Autowired DpoAlertService dpoAlertService;
  @Autowired DpoAlertWorkLoop dpoAlertWorkLoop;
  @Autowired MongoDpoAlertQueue dpoAlertQueue;
  @Autowired OtpService otpService;
  @Autowired MeterRegistry meterRegistry;
  @Autowired StubContactClient contactClient;

  @BeforeEach
  void reset() {
    mongo.dropCollection("reminders");
    mongo.dropCollection("reminder_appointment_states");
    mongo.dropCollection("preferences");
    mongo.dropCollection("device_tokens");
    mongo.dropCollection("dpo_alert_deliveries");
    mongo.dropCollection("otp_challenges");
    mongo.dropCollection("otp_send_log");
    dpoAlertQueue.ensureCollections();
    SMTP.reset();
    contactClient.clear();
  }

  @Test
  void dueReminderWithNoSavedPreferencesReachesRealEmailAndPushOnlyPreferenceIsNotDeliverable()
      throws Exception {
    // 1. Saved preference naming ONLY disabled "push" must NOT fall back to email (Finding 1).
    UUID pushOnlyPatient = UUID.randomUUID();
    contactClient.put(
        pushOnlyPatient, new ContactClient.Contact("+84900000010", "push-only@example.test", "en"));
    deviceTokenStore.upsert(
        "fcm-token-ignored", "android", "Patient/" + pushOnlyPatient, Instant.now());
    mongo.insert(
        new Document("_id", pushOnlyPatient.toString())
            .append("channels", List.of("push"))
            .append("locale", "en")
            .append("version", 1L)
            .append("updatedAt", Date.from(Instant.now())),
        "preferences");

    Instant now = Instant.now();
    String pushOnlyId =
        insertReminder(
            pushOnlyPatient.toString(),
            "Appointment/" + UUID.randomUUID(),
            "t-24h",
            now.plusSeconds(86_400),
            now.minusSeconds(5),
            now.minusSeconds(5),
            "scheduled");

    Document pushOnlyStored = awaitStatus(pushOnlyId, "not-deliverable");
    assertThat(pushOnlyStored.getString("undeliverableReason")).isEqualTo("channel-disabled");
    assertThat(SMTP.count()).isZero();
    // Stored preference document MUST NOT be rewritten.
    Document prefsAfter = mongo.findById(pushOnlyPatient.toString(), Document.class, "preferences");
    assertThat(prefsAfter.getList("channels", String.class)).containsExactly("push");

    // 2. Without saved preferences, enabled channels (email) stay the default and link to
    //    /appointments without an appointment id (Findings 1 & 9).
    UUID defaultPatient = UUID.randomUUID();
    contactClient.put(
        defaultPatient,
        new ContactClient.Contact("+84900000011", "patient-email@example.test", "en"));
    double metBefore = slaCount("t-24h", "met");
    CountDownLatch latch = SMTP.expectMessages(1);

    String appointmentId = UUID.randomUUID().toString();
    String id =
        insertReminder(
            defaultPatient.toString(),
            "Appointment/" + appointmentId,
            "t-24h",
            now.plusSeconds(86_400),
            now.minusSeconds(5),
            now.minusSeconds(5),
            "scheduled");

    assertThat(latch.await(10, TimeUnit.SECONDS)).isTrue();
    Document stored = awaitStatus(id, "sent");
    assertThat(stored.getString("status")).isEqualTo("sent");
    assertThat(stored.getString("slaOutcome")).isEqualTo("met");
    assertThat(SMTP.messages().get(0).rcptTo()).contains("patient-email@example.test");
    assertThat(SMTP.messages().get(0).rawData())
        .contains("https://app.shp.example.org/appointments");
    assertThat(SMTP.messages().get(0).rawData()).doesNotContain(appointmentId);
    // Finding 12: neutral placeholder instead of assumed hospital/specialty names.
    assertThat(SMTP.messages().get(0).rawData()).doesNotContain("Smart Hospital");
    assertThat(SMTP.messages().get(0).rawData()).doesNotContain("N/A");

    // Finding 2: SLA met counted exactly once.
    awaitCount(() -> slaCount("t-24h", "met"), metBefore + 1.0);
  }

  @Test
  void patientWithoutEmailIsMarkedNotDeliverableAndCountedWithoutSilentSuccess() throws Exception {
    UUID patientId = UUID.randomUUID();
    // Patient has phone only, NO email.
    contactClient.put(patientId, new ContactClient.Contact("+84900000012", null, "vi"));

    double undeliverableBefore = undeliverableCount("t-2h", "missing-email");
    double missedBefore = slaCount("t-2h", "missed");

    Instant now = Instant.now();
    String id =
        insertReminder(
            patientId.toString(),
            "Appointment/" + UUID.randomUUID(),
            "t-2h",
            now.plusSeconds(7_200),
            now.minusSeconds(5),
            now.minusSeconds(5),
            "scheduled");

    Document stored = awaitStatus(id, "not-deliverable");
    assertThat(stored.getString("status")).isEqualTo("not-deliverable");
    assertThat(stored.getString("undeliverableReason")).isEqualTo("missing-email");
    assertThat(stored.getInteger("attempts")).isEqualTo(1);
    assertThat(stored.getString("slaOutcome")).isEqualTo("missed");
    assertThat(SMTP.count()).isZero();
    awaitCount(() -> undeliverableCount("t-2h", "missing-email"), undeliverableBefore + 1.0);
    awaitCount(() -> slaCount("t-2h", "missed"), missedBefore + 1.0);
  }

  @Test
  void clinical404IsNotDeliverableImmediatelyAndTransient503RetriesAndSucceedsAfterRecovery()
      throws Exception {
    // 1. Clinical 404 -> immediate not-deliverable (contact-not-found)
    UUID missingPatient = UUID.randomUUID();
    Instant now = Instant.now();
    double notFoundBefore = undeliverableCount("t-24h", "contact-not-found");
    String missingId =
        insertReminder(
            missingPatient.toString(),
            "Appointment/" + UUID.randomUUID(),
            "t-24h",
            now.plusSeconds(86_400),
            now.minusSeconds(5),
            now.minusSeconds(5),
            "scheduled");
    Document missingStored = awaitStatus(missingId, "not-deliverable");
    assertThat(missingStored.getString("undeliverableReason")).isEqualTo("contact-not-found");
    assertThat(missingStored.getInteger("attempts")).isEqualTo(1);
    awaitCount(() -> undeliverableCount("t-24h", "contact-not-found"), notFoundBefore + 1.0);

    // 2. Temporary clinical 503 -> requeues with contact-unavailable, then sends when clinical
    // recovers
    UUID recoveringPatient = UUID.randomUUID();
    AtomicInteger failOnce = new AtomicInteger(1);
    contactClient.putDynamic(
        recoveringPatient,
        () -> {
          if (failOnce.getAndDecrement() > 0) {
            throw new ShpException("dependency-unavailable");
          }
          return Optional.of(
              new ContactClient.Contact("+84900000013", "recovered@example.test", "en"));
        });

    String recoverId =
        insertReminder(
            recoveringPatient.toString(),
            "Appointment/" + UUID.randomUUID(),
            "t-24h",
            now.plusSeconds(86_400),
            now.minusSeconds(5),
            now.minusSeconds(5),
            "scheduled");

    Document requeued = awaitAttempts(recoverId, 1, "scheduled");
    assertThat(requeued.getList("deliveries", Document.class))
        .extracting(d -> d.getString("errorCode"))
        .contains("contact-unavailable");

    // Bring dueAt to now so scheduler picks up the retry immediately after recovery.
    CountDownLatch sentLatch = SMTP.expectMessages(1);
    mongo.updateFirst(
        Query.query(Criteria.where("_id").is(recoverId)),
        new Update().set("dueAt", Date.from(Instant.now().minusSeconds(1))),
        "reminders");

    assertThat(sentLatch.await(10, TimeUnit.SECONDS)).isTrue();
    Document delivered = awaitStatus(recoverId, "sent");
    assertThat(delivered.getInteger("attempts")).isEqualTo(2);
    assertThat(SMTP.messages().get(0).rcptTo()).contains("recovered@example.test");
  }

  @Test
  void cancellationAndResultNoticesNeverExpireSilentlyAndCountLateDeliveryAsSlaMissed()
      throws Exception {
    UUID patientId = UUID.randomUUID();
    contactClient.put(
        patientId, new ContactClient.Contact("+84900000014", "late-notice@example.test", "en"));

    double cancelMissedBefore = slaCount("cancellation", "missed");
    double resultMissedBefore = slaCount("result-available", "missed");

    CountDownLatch latch = SMTP.expectMessages(2);
    Instant fourHoursAgo = Instant.now().minusSeconds(4 * 3600);
    String cancelId =
        insertReminder(
            patientId.toString(),
            "Appointment/" + UUID.randomUUID(),
            "cancellation",
            fourHoursAgo.plusSeconds(3600),
            fourHoursAgo,
            fourHoursAgo,
            "scheduled");
    String resultId =
        insertReminder(
            patientId.toString(),
            "DocumentReference/" + UUID.randomUUID(),
            "result-available",
            null,
            fourHoursAgo,
            fourHoursAgo,
            "scheduled");

    assertThat(latch.await(10, TimeUnit.SECONDS)).isTrue();
    Document cancelDoc = awaitStatus(cancelId, "sent");
    Document resultDoc = awaitStatus(resultId, "sent");
    assertThat(cancelDoc.getString("slaOutcome")).isEqualTo("missed");
    assertThat(resultDoc.getString("slaOutcome")).isEqualTo("missed");
    awaitCount(() -> slaCount("cancellation", "missed"), cancelMissedBefore + 1.0);
    awaitCount(() -> slaCount("result-available", "missed"), resultMissedBefore + 1.0);
  }

  @Test
  void deadLetteredResultNoticeAndOldAppointmentReminderCanBeRetriedManually() throws Exception {
    UUID patientId = UUID.randomUUID();
    contactClient.put(
        patientId, new ContactClient.Contact("+84900000015", "retry-manual@example.test", "en"));

    Instant fourHoursAgo = Instant.now().minusSeconds(4 * 3600);
    String resultId =
        insertReminder(
            patientId.toString(),
            "DocumentReference/" + UUID.randomUUID(),
            "result-available",
            null,
            fourHoursAgo,
            fourHoursAgo,
            "dead-lettered");
    String apptId =
        insertReminder(
            patientId.toString(),
            "Appointment/" + UUID.randomUUID(),
            "t-24h",
            Instant.now().plusSeconds(36_000),
            fourHoursAgo,
            fourHoursAgo,
            "dead-lettered");

    CountDownLatch latch = SMTP.expectMessages(2);
    managementService.retryDeadLetter(resultId, Clock.systemUTC());
    managementService.retryDeadLetter(apptId, Clock.systemUTC());

    assertThat(latch.await(10, TimeUnit.SECONDS)).isTrue();
    assertThat(awaitStatus(resultId, "sent").getString("status")).isEqualTo("sent");
    assertThat(awaitStatus(apptId, "sent").getString("status")).isEqualTo("sent");
  }

  @Test
  void expiredT24hReminderDoesNotSuppressLaterT6hRiskReminder() {
    String appointmentId = UUID.randomUUID().toString();
    String patientId = UUID.randomUUID().toString();
    Instant start = Instant.now().plusSeconds(12 * 3600);

    // Insert an expired T-24h reminder for an active appointment (NOT in appointment_states).
    mongo.insert(
        new Document("_id", UUID.randomUUID().toString())
            .append("subjectRef", "Appointment/" + appointmentId)
            .append("patientId", patientId)
            .append("kind", "t-24h")
            .append("appointmentStart", Date.from(start))
            .append("dueAt", Date.from(Instant.now().minusSeconds(3 * 3600)))
            .append("scheduledAt", Date.from(Instant.now().minusSeconds(3 * 3600)))
            .append("status", "cancelled")
            .append("cancelReason", "expired")
            .append("attempts", 1)
            .append("deliveries", List.of())
            .append("createdAt", Date.from(Instant.now().minusSeconds(4 * 3600)))
            .append("updatedAt", Date.from(Instant.now().minusSeconds(3600)))
            .append("completedAt", Date.from(Instant.now().minusSeconds(3600))),
        "reminders");

    CloudEvent riskEvent =
        CloudEvents.create(
            "ml",
            ReminderService.NO_SHOW_SCORED_TYPE,
            "Appointment/" + appointmentId,
            Map.of(
                "appointmentId",
                appointmentId,
                "patientId",
                patientId,
                "start",
                start.toString(),
                "highRisk",
                true),
            Clock.systemUTC(),
            UUID.randomUUID());

    reminderService.onNoShowScored(riskEvent);

    Document t6h =
        mongo.findOne(
            Query.query(
                Criteria.where("subjectRef")
                    .is("Appointment/" + appointmentId)
                    .and("kind")
                    .is("t-6h-risk")),
            Document.class,
            "reminders");
    assertThat(t6h).isNotNull();
    assertThat(t6h.getString("status")).isEqualTo("scheduled");
  }

  @Test
  void concurrentSlaSweepsAcrossTwoReplicasCountOverdueReminderExactlyOnce() throws Exception {
    Instant tenMinutesAgo = Instant.now().minusSeconds(600);
    String id =
        insertReminder(
            UUID.randomUUID().toString(),
            "Appointment/" + UUID.randomUUID(),
            "t-6h-risk",
            Instant.now().plusSeconds(20_000),
            Instant.now().plusSeconds(3600), // not due yet for dispatch, but scheduledAt > 5m ago
            tenMinutesAgo,
            "scheduled");

    double missedBefore = slaCount("t-6h-risk", "missed");
    CountDownLatch start = new CountDownLatch(1);
    try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
      Future<Integer> replica1 =
          pool.submit(() -> {
            start.await();
            return workLoop.evaluateOverdueSla();
          });
      Future<Integer> replica2 =
          pool.submit(() -> {
            start.await();
            return workLoop.evaluateOverdueSla();
          });
      start.countDown();
      assertThat(replica1.get() + replica2.get()).isEqualTo(1);
    }

    // Re-running after a simulated restart does not count it again.
    assertThat(workLoop.evaluateOverdueSla()).isZero();
    awaitCount(() -> slaCount("t-6h-risk", "missed"), missedBefore + 1.0);
    Document doc = mongo.findById(id, Document.class, "reminders");
    assertThat(doc.getString("slaOutcome")).isEqualTo("missed");
  }

  @Test
  void cancellationDuringInFlightSendPreservesSentOutcomeWithoutOverwritingToCancelled()
      throws Exception {
    UUID patientId = UUID.randomUUID();
    String appointmentId = UUID.randomUUID().toString();
    contactClient.put(
        patientId, new ContactClient.Contact("+84900000016", "inflight@example.test", "en"));

    Instant start = Instant.now().plusSeconds(86_400);
    CountDownLatch cancelDone = new CountDownLatch(1);
    SMTP.setOnDataHook(() -> {
      // Appointment cancellation arrives WHILE SMTP transmission is in flight!
      CloudEvent cancelled =
          CloudEvents.create(
              "scheduling",
              ReminderService.CANCELLED_TYPE,
              "Appointment/" + appointmentId,
              Map.of(
                  "appointmentId",
                  appointmentId,
                  "patientId",
                  patientId.toString(),
                  "start",
                  start.toString()),
              Clock.systemUTC(),
              UUID.randomUUID());
      reminderService.onCancelled(cancelled);
      cancelDone.countDown();
    });

    String id =
        insertReminder(
            patientId.toString(),
            "Appointment/" + appointmentId,
            "t-24h",
            start,
            Instant.now().minusSeconds(5),
            Instant.now().minusSeconds(5),
            "scheduled");

    assertThat(cancelDone.await(10, TimeUnit.SECONDS)).isTrue();
    Document stored = awaitStatus(id, "sent");
    assertThat(stored.getString("status")).isEqualTo("sent");
    assertThat(stored.getDate("cancelRequestedAt")).isNotNull();
    assertThat(stored.getList("deliveries", Document.class)).hasSize(1);
  }

  @Test
  void quietHoursDeferralWhenDelayedIntoQuietHoursDoesNotResetSlaBaseline() throws Exception {
    UUID patientId = UUID.randomUUID();
    contactClient.put(
        patientId, new ContactClient.Contact("+84900000017", "quiet@example.test", "vi"));

    // Configure quiet hours starting 15 minutes ago and ending 2 hours from now.
    ZonedDateTime vnNow = ZonedDateTime.now(BUSINESS_ZONE);
    String startHhMm = HH_MM.format(vnNow.minusMinutes(15));
    String endHhMm = HH_MM.format(vnNow.plusHours(2));
    preferenceStore.save(
        patientId.toString(),
        new NotificationPreferences(List.of("email"), "vi", startHhMm, endHhMm),
        0L,
        Instant.now());

    // Original scheduledAt was 30 minutes ago (OUTSIDE quiet hours!).
    Instant originalScheduled = Instant.now().minusSeconds(1800);
    String id =
        insertReminder(
            patientId.toString(),
            "Appointment/" + UUID.randomUUID(),
            "t-24h",
            Instant.now().plusSeconds(86_400),
            Instant.now().minusSeconds(5),
            originalScheduled,
            "scheduled");

    Document deferred = awaitField(id, "quietHoursDeferrals");
    assertThat(deferred.getString("status")).isEqualTo("scheduled");
    // dueAt moved to quiet-hours end, but slaScheduledAt stays at the original pre-quiet-hours
    // time!
    assertThat(deferred.getDate("dueAt").toInstant()).isAfter(Instant.now().plusSeconds(3600));
    assertThat(deferred.getDate("slaScheduledAt").toInstant())
        .isBeforeOrEqualTo(originalScheduled.plusSeconds(1));
  }

  @Test
  void legacyReminderWithoutScheduledAtPreservesOriginalDueAtBeforeFirstRetry() throws Exception {
    UUID patientId = UUID.randomUUID();
    contactClient.putDynamic(
        patientId,
        () -> {
          throw new ShpException("dependency-unavailable");
        });

    Instant originalDue = Instant.now().minusSeconds(120);
    String id = UUID.randomUUID().toString();
    mongo.insert(
        new Document("_id", id)
            .append("subjectRef", "Appointment/" + UUID.randomUUID())
            .append("patientId", patientId.toString())
            .append("kind", "t-24h")
            .append("appointmentStart", Date.from(Instant.now().plusSeconds(86_400)))
            .append("dueAt", Date.from(originalDue))
            // Deliberately NO scheduledAt (legacy document)
            .append("status", "scheduled")
            .append("attempts", 0)
            .append("deliveries", List.of())
            .append("createdAt", Date.from(originalDue.minusSeconds(60)))
            .append("updatedAt", Date.from(originalDue.minusSeconds(60))),
        "reminders");

    Document retried = awaitAttempts(id, 1, "scheduled");
    assertThat(retried.getDate("scheduledAt")).isNotNull();
    assertThat(retried.getDate("scheduledAt").toInstant().toEpochMilli())
        .isEqualTo(originalDue.toEpochMilli());
    assertThat(retried.getDate("dueAt").toInstant()).isAfter(originalDue.plusSeconds(60));
  }

  @Test
  void dpoAlertsEnqueueEmailOnlyAndPreExistingPushJobIsMarkedNotDeliverable() throws Exception {
    String reviewId = UUID.randomUUID().toString();
    dpoAlertService.enqueueAlert(reviewId, Instant.now(), () -> List.of("dpo-ref-1"));

    List<Document> jobs = mongo.findAll(Document.class, MongoDpoAlertQueue.COLLECTION);
    assertThat(jobs).hasSize(1);
    assertThat(jobs.get(0).getString("channel")).isEqualTo("email");

    // Simulate a legacy already-queued push DPO alert job from before the email-only switch.
    String legacyPushId = UUID.randomUUID().toString();
    mongo.insert(
        new Document("_id", legacyPushId)
            .append("reviewId", reviewId)
            .append("recipientRef", "dpo-ref-1")
            .append("channel", "push")
            .append("status", "scheduled")
            .append("attempts", 0)
            .append("unknownOutcomes", 0)
            .append("occurredAt", Date.from(Instant.now()))
            .append("deadlineAt", Date.from(Instant.now().plusSeconds(300)))
            .append("dueAt", Date.from(Instant.now().minusSeconds(1)))
            .append("createdAt", Date.from(Instant.now()))
            .append("updatedAt", Date.from(Instant.now()))
            .append("deliveries", List.of()),
        MongoDpoAlertQueue.COLLECTION);

    dpoAlertWorkLoop.runBatch((ref, ch) -> Optional.of("dpo@example.test"));

    Document pushAfter =
        mongo.findById(legacyPushId, Document.class, MongoDpoAlertQueue.COLLECTION);
    assertThat(pushAfter.getString("status")).isEqualTo("not-deliverable");
    assertThat(pushAfter.getString("undeliverableReason")).isEqualTo("channel-disabled");
    assertThat(pushAfter.getBoolean("withinSla")).isFalse();
  }

  @Test
  void phoneOtpRequestIsRefusedWithValidationFailedWhileEmailOtpDeliversOverSmtp() {
    assertThatThrownBy(() -> otpService.send("register", "phone", "0901234567", "en", "127.0.0.1"))
        .isInstanceOf(ShpException.class)
        .satisfies(ex -> {
          ShpException shp = (ShpException) ex;
          assertThat(shp.info().code()).isEqualTo("validation-failed");
          assertThat(shp.detail()).containsIgnoringCase("email");
        });
    assertThat(mongo.count(new Query(), "otp_challenges")).isZero();

    OtpService.Sent sent =
        otpService.send("register", "email", "otp-user@example.test", "en", "127.0.0.1");
    assertThat(sent.channel()).isEqualTo("email");
    assertThat(SMTP.count()).isEqualTo(1);
    assertThat(SMTP.messages().get(0).rcptTo()).contains("otp-user@example.test");
  }

  private double slaCount(String kind, String outcome) {
    Counter c =
        meterRegistry
            .find(ReminderSlaMetrics.SLA_METRIC)
            .tags("kind", kind, "outcome", outcome)
            .counter();
    return c == null ? 0.0 : c.count();
  }

  private double undeliverableCount(String kind, String reason) {
    Counter c =
        meterRegistry
            .find(ReminderSlaMetrics.UNDELIVERABLE_METRIC)
            .tags("kind", kind, "reason", reason)
            .counter();
    return c == null ? 0.0 : c.count();
  }

  private String insertReminder(
      String patientId,
      String subjectRef,
      String kind,
      Instant appointmentStart,
      Instant dueAt,
      Instant scheduledAt,
      String status) {
    String id = UUID.randomUUID().toString();
    Instant now = Instant.now();
    Document doc =
        new Document("_id", id)
            .append("subjectRef", subjectRef)
            .append("patientId", patientId)
            .append("kind", kind)
            .append(
                "appointmentStart", appointmentStart == null ? null : Date.from(appointmentStart))
            .append("dueAt", Date.from(dueAt))
            .append("scheduledAt", Date.from(scheduledAt))
            .append("status", status)
            .append("attempts", "dead-lettered".equals(status) ? 5 : 0)
            .append("lockedUntil", null)
            .append("deliveries", List.of())
            .append("createdAt", Date.from(now))
            .append("updatedAt", Date.from(now))
            .append("completedAt", "dead-lettered".equals(status) ? Date.from(now) : null);
    mongo.insert(doc, "reminders");
    return id;
  }

  /** The dispatcher stores the final status first and counts it afterwards. */
  private static void awaitCount(DoubleSupplier count, double expected)
      throws InterruptedException {
    Instant deadline = Instant.now().plusSeconds(5);
    while (count.getAsDouble() < expected && Instant.now().isBefore(deadline)) {
      Thread.sleep(20);
    }
    assertThat(count.getAsDouble()).isEqualTo(expected);
  }

  private Document awaitStatus(String id, String expected) throws InterruptedException {
    Instant deadline = Instant.now().plusSeconds(10);
    while (Instant.now().isBefore(deadline)) {
      Document doc = mongo.findById(id, Document.class, "reminders");
      if (doc != null && expected.equals(doc.getString("status"))) {
        return doc;
      }
      Thread.sleep(50);
    }
    Document doc = mongo.findById(id, Document.class, "reminders");
    throw new AssertionError(
        "Timed out waiting for status="
            + expected
            + ", last="
            + (doc == null ? "null" : doc.toJson()));
  }

  private Document awaitAttempts(String id, int attempts, String status)
      throws InterruptedException {
    Instant deadline = Instant.now().plusSeconds(10);
    while (Instant.now().isBefore(deadline)) {
      Document doc = mongo.findById(id, Document.class, "reminders");
      if (doc != null
          && status.equals(doc.getString("status"))
          && doc.getInteger("attempts", 0) >= attempts) {
        return doc;
      }
      Thread.sleep(50);
    }
    throw new AssertionError("Timed out waiting for attempts=" + attempts + " status=" + status);
  }

  private Document awaitField(String id, String field) throws InterruptedException {
    Instant deadline = Instant.now().plusSeconds(10);
    while (Instant.now().isBefore(deadline)) {
      Document doc = mongo.findById(id, Document.class, "reminders");
      if (doc != null && doc.get(field) != null) {
        return doc;
      }
      Thread.sleep(50);
    }
    throw new AssertionError("Timed out waiting for field=" + field);
  }

  @TestConfiguration
  static class TestOverrides {
    @Bean
    @Primary
    StubContactClient stubContactClient() {
      return new StubContactClient();
    }

    @Bean
    @Primary
    JavaMailSender testMailSender() {
      return SMTP.mailSender();
    }

    @Bean
    @Primary
    AppointmentStatusClient stubAppointmentStatusClient() {
      return id -> Optional.of(new AppointmentStatusClient.AppointmentStatus("booked", null));
    }
  }

  static class StubContactClient implements ContactClient {
    private final Map<UUID, java.util.function.Supplier<Optional<Contact>>> suppliers =
        new ConcurrentHashMap<>();

    void put(UUID patientId, Contact contact) {
      suppliers.put(patientId, () -> Optional.ofNullable(contact));
    }

    void putDynamic(UUID patientId, java.util.function.Supplier<Optional<Contact>> supplier) {
      suppliers.put(patientId, supplier);
    }

    void clear() {
      suppliers.clear();
    }

    @Override
    public Optional<Contact> findContact(UUID patientId) {
      var s = suppliers.get(patientId);
      return s == null ? Optional.empty() : s.get();
    }
  }
}
