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
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.bson.Document;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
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
import org.shp.notification.config.NotificationChannelSettings;
import org.shp.notification.config.ReminderDispatchProperties;
import org.shp.notification.domain.QuietHoursPolicy;
import org.springframework.data.mongodb.MongoDatabaseFactory;
import org.springframework.data.mongodb.MongoTransactionManager;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.SimpleMongoClientDatabaseFactory;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mongodb.MongoDBContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * Regression tests for throttled cancellation and quiet-hours SLA classification, against real
 * MongoDB. Synthetic data only.
 */
@Testcontainers
class ReminderFifthReviewFindingsTest {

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
        new SimpleMongoClientDatabaseFactory(MONGO.getConnectionString() + "/ntf_fifth_review");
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

  private static final Instant TEN_PM_ICT = Instant.parse("2026-12-23T15:00:00Z");
  private static final Instant SEVEN_AM_ICT = Instant.parse("2026-12-24T00:00:00Z");

  private final AtomicInteger emails = new AtomicInteger();

  // Scheduling cancels while the worker waits for a send permit and the event has not arrived yet:
  // only the status check after the wait can stop the email.
  @Test
  void cancellationDuringPermitWaitSendsNothing() {
    Instant now = Instant.parse("2026-12-23T08:00:00Z");
    Instant start = now.plus(Duration.ofHours(24));
    MutableClock clock = new MutableClock(now);
    AtomicReference<String> liveStatus = new AtomicReference<>("booked");
    SendRateLimiter cancelledWhileWaiting =
        new SendRateLimiter(0.0) {
          @Override
          public boolean acquire() {
            liveStatus.set("cancelled");
            return true;
          }
        };
    MongoReminderWorkQueue queue = new MongoReminderWorkQueue(mongo, clock);
    ReminderSlaMetrics slaMetrics = new ReminderSlaMetrics(new SimpleMeterRegistry());
    String id = UUID.randomUUID().toString();
    insertReminder(
        id,
        UUID.randomUUID().toString(),
        "Appointment/" + UUID.randomUUID(),
        "t-24h",
        start,
        now,
        now);

    dispatcher(
            queue,
            clock,
            slaMetrics,
            cancelledWhileWaiting,
            ref ->
                Optional.of(new AppointmentStatusClient.AppointmentStatus(liveStatus.get(), start)))
        .dispatch(queue.claimNext().orElseThrow());

    assertThat(emails.get()).isZero();
    assertThat(reminder(id).getString("status")).isEqualTo("cancelled");
    assertThat(reminder(id).getString("cancelReason")).isEqualTo("appointment-closed");
  }

  // Nobody claims the 22:00 reminder overnight: the sweeps must use the 07:00 baseline.
  @Test
  void neverClaimedQuietHoursReminderIsNotMissedOvernightAndIsMetAtSeven() {
    MutableClock clock = new MutableClock(TEN_PM_ICT);
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    ReminderSlaMetrics slaMetrics = new ReminderSlaMetrics(registry);
    MongoReminderWorkQueue queue = new MongoReminderWorkQueue(mongo, clock);
    String id = insertQuietHoursReminder("Appointment/" + UUID.randomUUID());

    for (Instant sweep :
        List.of(
            TEN_PM_ICT.plus(Duration.ofMinutes(5)),
            TEN_PM_ICT.plus(Duration.ofMinutes(150)),
            SEVEN_AM_ICT.minus(Duration.ofMinutes(1)))) {
      clock.set(sweep);
      assertThat(queue.evaluateOverdueSla(slaMetrics)).isZero();
      assertThat(queue.reconcileExpiredBacklog(Duration.ofHours(2), slaMetrics)).isZero();
    }

    clock.set(SEVEN_AM_ICT);
    dispatcher(queue, clock, slaMetrics, SendRateLimiter.unlimited())
        .dispatch(queue.claimNext().orElseThrow());

    assertThat(emails.get()).isEqualTo(1);
    assertThat(reminder(id).getString("status")).isEqualTo("sent");
    assertThat(reminder(id).getString("slaOutcome")).isEqualTo("met");
    assertThat(reminder(id).getDate("slaScheduledAt").toInstant()).isEqualTo(SEVEN_AM_ICT);
  }

  // The service was down all night, so no sweep froze the baseline before the first claim.
  @Test
  void firstClaimAfterAnOvernightOutageStillUsesTheQuietHoursBaseline() {
    MutableClock clock = new MutableClock(SEVEN_AM_ICT.plusSeconds(30));
    ReminderSlaMetrics slaMetrics = new ReminderSlaMetrics(new SimpleMeterRegistry());
    MongoReminderWorkQueue queue = new MongoReminderWorkQueue(mongo, clock);
    String id = insertQuietHoursReminder("Appointment/" + UUID.randomUUID());

    dispatcher(queue, clock, slaMetrics, SendRateLimiter.unlimited())
        .dispatch(queue.claimNext().orElseThrow());

    assertThat(reminder(id).getString("status")).isEqualTo("sent");
    assertThat(reminder(id).getString("slaOutcome")).isEqualTo("met");
  }

  // The validator does not require version, so such a document must still honour quiet hours.
  @Test
  void preferencesWithoutAVersionStillMoveTheBaseline() {
    MutableClock clock = new MutableClock(TEN_PM_ICT.plus(Duration.ofMinutes(5)));
    ReminderSlaMetrics slaMetrics = new ReminderSlaMetrics(new SimpleMeterRegistry());
    String id = insertQuietHoursReminder("Appointment/" + UUID.randomUUID());
    mongo.updateMulti(new Query(), new Update().unset("version"), "preferences");

    assertThat(new MongoReminderWorkQueue(mongo, clock).evaluateOverdueSla(slaMetrics)).isZero();
    assertThat(reminder(id).getDate("slaScheduledAt").toInstant()).isEqualTo(SEVEN_AM_ICT);
  }

  @Test
  void oneCorruptPreferenceDocumentDoesNotStopSweepsClaimsOrCancellation() {
    MutableClock clock = new MutableClock(TEN_PM_ICT.plus(Duration.ofMinutes(5)));
    ReminderSlaMetrics slaMetrics = new ReminderSlaMetrics(new SimpleMeterRegistry());
    MongoReminderWorkQueue queue = new MongoReminderWorkQueue(mongo, clock);
    String corruptRef = "Appointment/" + UUID.randomUUID();
    String corrupt = insertQuietHoursReminder(corruptRef);
    mongo.updateMulti(
        new Query(), new Update().set("quietStart", 22).set("channels", "email"), "preferences");
    String healthy = insertQuietHoursReminder("Appointment/" + UUID.randomUUID());

    assertThat(queue.evaluateOverdueSla(slaMetrics)).isEqualTo(1);
    assertThat(reminder(corrupt).getString("slaOutcome")).isEqualTo("missed");
    assertThat(reminder(healthy).getString("slaOutcome")).isNull();
    assertThat(queue.reconcileExpiredBacklog(Duration.ofHours(2), slaMetrics)).isZero();

    mongo.updateMulti(new Query(), new Update().unset("slaScheduledAt"), "reminders");
    assertThat(queue.claimNext()).isPresent();
    mongo.updateMulti(new Query(), new Update().unset("slaScheduledAt"), "reminders");
    new ReminderService(mongo, tx, clock).onCancelled(cancelledEvent(corruptRef));
    assertThat(reminder(corrupt).getString("status")).isEqualTo("cancelled");
  }

  @Test
  void quietHoursReminderStillMissesAndExpiresAfterItsAdjustedDeadline() {
    MutableClock clock = new MutableClock(SEVEN_AM_ICT.plus(Duration.ofMinutes(6)));
    ReminderSlaMetrics slaMetrics = new ReminderSlaMetrics(new SimpleMeterRegistry());
    MongoReminderWorkQueue queue = new MongoReminderWorkQueue(mongo, clock);
    String id = insertQuietHoursReminder("Appointment/" + UUID.randomUUID());

    assertThat(queue.evaluateOverdueSla(slaMetrics)).isEqualTo(1);
    assertThat(reminder(id).getString("slaOutcome")).isEqualTo("missed");

    clock.set(SEVEN_AM_ICT.plus(Duration.ofMinutes(121)));
    assertThat(queue.reconcileExpiredBacklog(Duration.ofHours(2), slaMetrics)).isEqualTo(1);
  }

  @Test
  void cancellingAnUnclaimedReminderDuringQuietHoursIsExcluded() {
    MutableClock clock = new MutableClock(TEN_PM_ICT.plus(Duration.ofMinutes(30)));
    String appointmentRef = "Appointment/" + UUID.randomUUID();
    String id = insertQuietHoursReminder(appointmentRef);

    new ReminderService(mongo, tx, clock).onCancelled(cancelledEvent(appointmentRef));

    assertThat(reminder(id).getString("status")).isEqualTo("cancelled");
    assertThat(reminder(id).getString("slaOutcome")).isEqualTo("excluded");
  }

  // Cancel 10:04:59, sweep 10:05:00, the provider call ends at 10:05:01.
  @Test
  void cancellationBeforeTheDeadlineIsExcludedWhileTheSendIsStillRunning() {
    for (boolean sent : List.of(false, true)) {
      for (boolean sweep : List.of(true, false)) {
        clean();
        Instant due = Instant.parse("2026-12-23T03:00:00Z");
        MutableClock clock = new MutableClock(due.plusSeconds(290));
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        ReminderSlaMetrics slaMetrics = new ReminderSlaMetrics(registry);
        MongoReminderWorkQueue queue = new MongoReminderWorkQueue(mongo, clock);
        String appointmentRef = "Appointment/" + UUID.randomUUID();
        String id = UUID.randomUUID().toString();
        insertReminder(
            id,
            UUID.randomUUID().toString(),
            appointmentRef,
            "t-2h",
            due.plus(Duration.ofHours(2)),
            due,
            due);
        Document claimed = queue.claimNext().orElseThrow();
        assertThat(queue.beginSend(claimed, "email")).isTrue();

        clock.set(due.plusSeconds(299));
        new ReminderService(mongo, tx, clock, slaMetrics)
            .onCancelled(cancelledEvent(appointmentRef));
        clock.set(due.plusSeconds(300));
        if (sweep) {
          queue.evaluateOverdueSla(slaMetrics);
          assertThat(reminder(id).getString("slaOutcome")).isEqualTo("excluded");
        }
        clock.set(due.plusSeconds(301));
        queue.finishAttempt(claimed, List.of(), clock.instant(), sent, false);

        assertThat(reminder(id).getString("status")).isEqualTo(sent ? "sent" : "cancelled");
        assertThat(reminder(id).getString("slaOutcome")).isEqualTo("excluded");
        assertThat(
                registry
                    .find("shp.notification.reminder.sla.total")
                    .tag("outcome", "missed")
                    .counters()
                    .stream()
                    .mapToDouble(c -> c.count())
                    .sum())
            .isZero();
      }
    }
  }

  @Test
  void cancellationAfterTheDeadlineIsMissedByTheSweep() {
    Instant due = Instant.parse("2026-12-23T03:00:00Z");
    MutableClock clock = new MutableClock(due.plusSeconds(310));
    ReminderSlaMetrics slaMetrics = new ReminderSlaMetrics(new SimpleMeterRegistry());
    String id = UUID.randomUUID().toString();
    insertReminder(
        id,
        UUID.randomUUID().toString(),
        "Appointment/" + UUID.randomUUID(),
        "t-2h",
        due.plus(Duration.ofHours(2)),
        due,
        due);
    mongo.updateFirst(
        Query.query(Criteria.where("_id").is(id)),
        new Update()
            .set("status", "sending")
            .set("cancelRequestedAt", Date.from(due.plusSeconds(300))),
        "reminders");

    assertThat(new MongoReminderWorkQueue(mongo, clock).evaluateOverdueSla(slaMetrics))
        .isEqualTo(1);
    assertThat(reminder(id).getString("slaOutcome")).isEqualTo("missed");
  }

  private ReminderDispatcher dispatcher(
      MongoReminderWorkQueue queue,
      Clock clock,
      ReminderSlaMetrics slaMetrics,
      SendRateLimiter limiter) {
    return dispatcher(queue, clock, slaMetrics, limiter, null);
  }

  private ReminderDispatcher dispatcher(
      MongoReminderWorkQueue queue,
      Clock clock,
      ReminderSlaMetrics slaMetrics,
      SendRateLimiter limiter,
      AppointmentStatusClient statusClient) {
    NotificationChannel email =
        new NotificationChannel() {
          @Override
          public String channelName() {
            return "email";
          }

          @Override
          public NotificationResult send(NotificationMessage message) {
            emails.incrementAndGet();
            return NotificationResult.success("msg");
          }
        };
    ReminderDispatchProperties props = new ReminderDispatchProperties();
    props.setMaxLateness(Duration.ofHours(2));
    props.setManageBaseUrl("https://app.shp.example.org/appointments");
    return new ReminderDispatcher(
        queue,
        new ReminderSender(
            queue, List.of(email), new SimpleMeterRegistry(), clock, slaMetrics, limiter, true),
        id -> Optional.of(new ContactClient.Contact("+84900000001", "pat@example.test", "vi")),
        new MongoPreferenceStore(mongo),
        new MongoDeviceTokenStore(mongo),
        new NotificationTemplateRenderer(),
        new QuietHoursPolicy(),
        clock,
        props,
        NotificationChannelSettings.emailOnly(),
        slaMetrics,
        statusClient);
  }

  private String insertQuietHoursReminder(String appointmentRef) {
    String patientId = UUID.randomUUID().toString();
    mongo.insert(
        new Document("_id", patientId)
            .append("channels", List.of("email"))
            .append("locale", "vi")
            .append("quietStart", "22:00")
            .append("quietEnd", "07:00")
            .append("version", 1L)
            .append("updatedAt", Date.from(TEN_PM_ICT)),
        "preferences");
    String id = UUID.randomUUID().toString();
    insertReminder(
        id,
        patientId,
        appointmentRef,
        "t-24h",
        TEN_PM_ICT.plus(Duration.ofHours(24)),
        TEN_PM_ICT,
        TEN_PM_ICT);
    return id;
  }

  private static CloudEvent cancelledEvent(String appointmentRef) {
    return CloudEvents.create(
        "scheduling",
        ReminderService.CANCELLED_TYPE,
        appointmentRef,
        Map.of(
            "appointmentId", appointmentRef.substring("Appointment/".length()),
            "patientId", UUID.randomUUID().toString(),
            "start", "2026-12-24T15:00:00Z"));
  }

  private static Document reminder(String id) {
    return mongo.findById(id, Document.class, "reminders");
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
