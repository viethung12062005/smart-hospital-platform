package org.shp.notification.app;

import static org.assertj.core.api.Assertions.assertThat;

import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.bson.Document;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.shp.notification.infra.ReminderSlaMetrics;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mongodb.MongoDBContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * NFR-P8 throughput proof (Finding 3): bounded parallel workers draining without inter-batch sleeps
 * over Testcontainers MongoDB and a real-socket delayed local SMTP server on ONE replica.
 *
 * <ul>
 *   <li>{@link #scaledBurstDrainsConcurrentlyWithinSla}: runs in the normal suite (64 simultaneous
 *       reminders, 150 ms SMTP delay per message, finishes in ~1-2 s).
 *   <li>{@link #fullNfrP8OneThousandSimultaneousRemindersWithOneSecondSmtpDelay}: tagged {@code
 *       nfr-p8}; proves 1,000 reminders due simultaneously with a 1 s SMTP server delay per message
 *       achieve &ge; 99% delivery within 5 minutes on a single replica.
 * </ul>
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
      "shp.notification.reminders.dispatch.enabled=false",
      "shp.notification.reminders.concurrency=16",
      "shp.notification.reminders.max-sends-per-second=20.0",
      "shp.notification.reminders.manage-base-url=https://app.shp.example.org/appointments"
    })
@Testcontainers
class ReminderThroughputNfrP8Test {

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
  @Autowired ReminderWorkLoop workLoop;
  @Autowired ReminderDispatcher dispatcher;
  @Autowired MeterRegistry meterRegistry;

  @BeforeEach
  void reset() {
    mongo.dropCollection("reminders");
    mongo.dropCollection("reminder_appointment_states");
    mongo.dropCollection("preferences");
    SMTP.reset();
  }

  @Test
  void scaledBurstDrainsConcurrentlyWithinSla() throws Exception {
    int total = 64;
    long smtpDelayMs = 150;
    SMTP.setDelayMs(smtpDelayMs);
    CountDownLatch latch = SMTP.expectMessages(total);
    double metBefore = slaMetCount();

    insertSimultaneousDueReminders(total);

    Instant started = Instant.now();
    int drained = workLoop.drainDue(dispatcher::dispatch);
    Duration elapsed = Duration.between(started, Instant.now());

    assertThat(drained).isEqualTo(total);
    assertThat(latch.await(10, TimeUnit.SECONDS)).isTrue();
    // Serial 64 * 150ms would take >= 9.6s; 16 parallel workers finish in ~0.7-2.5s (well under
    // 8s).
    assertThat(elapsed).isLessThan(Duration.ofSeconds(8));
    long sentCount = mongo.count(Query.query(Criteria.where("status").is("sent")), "reminders");
    long metCount = mongo.count(Query.query(Criteria.where("slaOutcome").is("met")), "reminders");
    assertThat(sentCount).isEqualTo(total);
    assertThat(metCount).isEqualTo(total);
    assertThat(slaMetCount()).isEqualTo(metBefore + total);
    assertThat(SMTP.count()).isEqualTo(total);
  }

  @Test
  @Tag("nfr-p8")
  void fullNfrP8OneThousandSimultaneousRemindersWithOneSecondSmtpDelay() throws Exception {
    int total = 1_000;
    long smtpDelayMs = 1_000;
    SMTP.setDelayMs(smtpDelayMs);
    CountDownLatch atLeast990 = SMTP.expectMessages(990);
    double metBefore = slaMetCount();

    insertSimultaneousDueReminders(total);

    Instant started = Instant.now();
    int drained = workLoop.drainDue(dispatcher::dispatch);
    Duration elapsed = Duration.between(started, Instant.now());

    assertThat(atLeast990.await(5, TimeUnit.SECONDS)).isTrue();
    assertThat(drained).isEqualTo(total);
    assertThat(SMTP.count()).isGreaterThanOrEqualTo(990);
    assertThat(elapsed).isLessThan(Duration.ofMinutes(5));
    long sentCount = mongo.count(Query.query(Criteria.where("status").is("sent")), "reminders");
    long metCount = mongo.count(Query.query(Criteria.where("slaOutcome").is("met")), "reminders");
    assertThat(sentCount).isGreaterThanOrEqualTo(990);
    assertThat(metCount).isGreaterThanOrEqualTo(990);
    assertThat(slaMetCount() - metBefore).isGreaterThanOrEqualTo(990.0);
  }

  private double slaMetCount() {
    return meterRegistry
        .counter(ReminderSlaMetrics.SLA_METRIC, "kind", "t-24h", "outcome", "met")
        .count();
  }

  private void insertSimultaneousDueReminders(int count) {
    Instant now = Instant.now();
    Instant due = now.minusSeconds(1);
    Instant start = now.plusSeconds(86_400);
    List<Document> docs = new ArrayList<>(count);
    for (int i = 0; i < count; i++) {
      docs.add(
          new Document("_id", UUID.randomUUID().toString())
              .append("subjectRef", "Appointment/" + UUID.randomUUID())
              .append("patientId", UUID.randomUUID().toString())
              .append("kind", "t-24h")
              .append("appointmentStart", Date.from(start))
              .append("dueAt", Date.from(due))
              .append("scheduledAt", Date.from(due))
              .append("status", "scheduled")
              .append("attempts", 0)
              .append("lockedUntil", null)
              .append("deliveries", List.of())
              .append("createdAt", Date.from(now))
              .append("updatedAt", Date.from(now))
              .append("completedAt", null));
    }
    mongo.insert(docs, "reminders");
  }

  @TestConfiguration
  static class TestOverrides {
    @Bean
    @Primary
    ContactClient fastSyntheticContacts() {
      return patientId ->
          Optional.of(
              new ContactClient.Contact(
                  "+84900000099", "p-" + patientId + "@synthetic.example.test", "en"));
    }

    @Bean
    @Primary
    JavaMailSender delayedSmtpMailSender() {
      return SMTP.mailSender();
    }

    @Bean
    @Primary
    AppointmentStatusClient fastBookedAppointments() {
      return id -> Optional.of(new AppointmentStatusClient.AppointmentStatus("booked", null));
    }
  }
}
