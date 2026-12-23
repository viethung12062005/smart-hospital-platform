package org.shp.notification.app;

import static org.assertj.core.api.Assertions.assertThat;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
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
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import org.bson.Document;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.shp.notification.domain.NotificationPreferences;
import org.shp.notification.infra.MongoDeviceTokenStore;
import org.shp.notification.infra.MongoPreferenceStore;
import org.shp.web.errors.ShpException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.scheduling.TaskScheduler;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mongodb.MongoDBContainer;
import org.testcontainers.utility.DockerImageName;

@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {
      "shp.auth.authority=https://idp.test/realms/shp",
      "shp.auth.audience=shp-api",
      "shp.notification.channel.push.mode=test",
      "shp.notification.channel.email.mode=test",
      "shp.notification.channel.sms.mode=test",
      "shp.notification.reminders.poll-interval-ms=100"
    })
@Testcontainers
class ReminderDispatchIntegrationTest {

  private static final ZoneId BUSINESS_ZONE = ZoneId.of("Asia/Ho_Chi_Minh");
  private static final DateTimeFormatter HH_MM = DateTimeFormatter.ofPattern("HH:mm");

  @Container @ServiceConnection
  static final MongoDBContainer MONGO =
      new MongoDBContainer(
              DockerImageName.parse(System.getenv().getOrDefault("SHP_TEST_MONGO_IMAGE", "mongo:8"))
                  .asCompatibleSubstituteFor("mongo"))
          .withEnv("GLIBC_TUNABLES", "glibc.pthread.rseq=1")
          .withReplicaSet();

  @Autowired MongoTemplate mongoTemplate;
  @Autowired RecordingChannel emailChannel;
  @Autowired RecordingChannel pushChannel;
  @Autowired RecordingChannel smsChannel;
  @Autowired StubContactClient contactClient;
  @Autowired MongoPreferenceStore preferenceStore;
  @Autowired MongoDeviceTokenStore deviceTokenStore;
  @Autowired ReminderWorkLoop workLoop;
  @Autowired ReminderDispatcher dispatcher;
  @Autowired MeterRegistry meterRegistry;
  @Autowired TaskScheduler taskScheduler;

  @BeforeEach
  void reset() {
    mongoTemplate.dropCollection("reminders");
    mongoTemplate.dropCollection("preferences");
    mongoTemplate.dropCollection("device_tokens");
    emailChannel.reset();
    pushChannel.reset();
    smsChannel.reset();
    contactClient.clear();
  }

  @Test
  void dueReminderIsDispatchedAutomaticallyWithoutManualRunBatch() throws Exception {
    UUID patientId = UUID.randomUUID();
    contactClient.put(
        patientId, new ContactClient.Contact("+84900000001", "synthetic@example.test", "en"));

    CountDownLatch sentLatch = emailChannel.expectSends(1);

    Instant now = Instant.now();
    String reminderId =
        insertReminder(
            patientId.toString(),
            "t-24h",
            now.plusSeconds(86_400),
            now.minusSeconds(10),
            now.minusSeconds(10),
            "scheduled");

    assertThat(sentLatch.await(5, TimeUnit.SECONDS))
        .as("Scheduled dispatcher should send due reminder via fake channel")
        .isTrue();

    Document stored = awaitStatus(reminderId, "sent");
    assertThat(stored).isNotNull();
    assertThat(stored.getString("status")).isEqualTo("sent");
    assertThat(stored.toJson()).doesNotContain("synthetic@example.test");
    assertThat(stored.toJson()).doesNotContain("+84900000001");

    // The worker persists "sent" before it records the latency timer, so wait for the timer.
    Timer latency =
        awaitCondition(() -> {
          Timer timer =
              meterRegistry
                  .find("shp.notification.send.latency")
                  .tags("channel", "email", "kind", "t-24h")
                  .timer();
          return timer != null && timer.count() >= 1L ? timer : null;
        });
    assertThat(latency).isNotNull();
    assertThat(latency.count()).isGreaterThanOrEqualTo(1L);
  }

  @Test
  void notDueReminderIsNotSent() throws Exception {
    UUID futurePatient = UUID.randomUUID();
    UUID duePatient = UUID.randomUUID();
    contactClient.put(
        futurePatient, new ContactClient.Contact("+84900000002", "future@example.test", "en"));
    contactClient.put(
        duePatient, new ContactClient.Contact("+84900000003", "due@example.test", "en"));

    CountDownLatch sentinelSent = emailChannel.expectSends(1);

    Instant now = Instant.now();
    String futureId =
        insertReminder(
            futurePatient.toString(),
            "t-24h",
            now.plusSeconds(86_400),
            now.plusSeconds(3_600),
            now.plusSeconds(3_600),
            "scheduled");
    String dueId =
        insertReminder(
            duePatient.toString(),
            "t-2h",
            now.plusSeconds(7_200),
            now.minusSeconds(5),
            now.minusSeconds(5),
            "scheduled");

    assertThat(sentinelSent.await(5, TimeUnit.SECONDS)).isTrue();
    awaitStatus(dueId, "sent");

    Document futureDoc = mongoTemplate.findById(futureId, Document.class, "reminders");
    assertThat(futureDoc).isNotNull();
    assertThat(futureDoc.getString("status")).isEqualTo("scheduled");
    assertThat(emailChannel.sentMessages())
        .extracting(NotificationMessage::recipient)
        .containsExactly("due@example.test");
  }

  @Test
  void cancelledReminderIsNotSent() throws Exception {
    UUID cancelledPatient = UUID.randomUUID();
    UUID duePatient = UUID.randomUUID();
    contactClient.put(
        cancelledPatient,
        new ContactClient.Contact("+84900000004", "cancelled@example.test", "en"));
    contactClient.put(
        duePatient, new ContactClient.Contact("+84900000005", "active@example.test", "en"));

    CountDownLatch sentinelSent = emailChannel.expectSends(1);

    Instant now = Instant.now();
    String cancelledId =
        insertReminder(
            cancelledPatient.toString(),
            "t-24h",
            now.plusSeconds(86_400),
            now.minusSeconds(10),
            now.minusSeconds(10),
            "cancelled");
    String dueId =
        insertReminder(
            duePatient.toString(),
            "t-2h",
            now.plusSeconds(7_200),
            now.minusSeconds(5),
            now.minusSeconds(5),
            "scheduled");

    assertThat(sentinelSent.await(5, TimeUnit.SECONDS)).isTrue();
    awaitStatus(dueId, "sent");

    Document cancelledDoc = mongoTemplate.findById(cancelledId, Document.class, "reminders");
    assertThat(cancelledDoc).isNotNull();
    assertThat(cancelledDoc.getString("status")).isEqualTo("cancelled");
    assertThat(emailChannel.sentMessages())
        .extracting(NotificationMessage::recipient)
        .containsExactly("active@example.test");
  }

  @Test
  void pastAppointmentAndStaleBacklogRemindersAreExpiredAndNotSent() throws Exception {
    UUID patientId = UUID.randomUUID();
    contactClient.put(
        patientId, new ContactClient.Contact("+84900000006", "past@example.test", "en"));

    Instant now = Instant.now();
    String pastApptId =
        insertReminder(
            patientId.toString(),
            "t-2h",
            now.minusSeconds(60),
            now.minusSeconds(300),
            now.minusSeconds(300),
            "scheduled");
    String staleT24hId =
        insertReminder(
            patientId.toString(),
            "t-24h",
            now.plusSeconds(86_400),
            now.minusSeconds(10_800),
            now.minusSeconds(10_800),
            "scheduled");

    Document expiredAppt = awaitStatus(pastApptId, "cancelled");
    Document expiredStale = awaitStatus(staleT24hId, "cancelled");

    assertThat(expiredAppt).isNotNull();
    assertThat(expiredAppt.getString("status")).isEqualTo("cancelled");
    assertThat(expiredAppt.getString("cancelReason")).isEqualTo("expired");
    assertThat(expiredAppt.getString("slaOutcome")).isEqualTo("missed");
    assertThat(expiredAppt.getDate("completedAt")).isNotNull();

    assertThat(expiredStale).isNotNull();
    assertThat(expiredStale.getString("status")).isEqualTo("cancelled");
    assertThat(expiredStale.getString("cancelReason")).isEqualTo("expired");
    assertThat(expiredStale.getString("slaOutcome")).isEqualTo("missed");
    assertThat(expiredStale.getDate("completedAt")).isNotNull();

    assertThat(emailChannel.sentMessages()).isEmpty();
    assertThat(pushChannel.sentMessages()).isEmpty();
    assertThat(smsChannel.sentMessages()).isEmpty();
  }

  @Test
  void oneFailureDoesNotStopOtherRemindersAndFailedOneRetries() throws Exception {
    UUID failingPatient = UUID.randomUUID();
    UUID okPatient = UUID.randomUUID();
    contactClient.failFor(failingPatient);
    contactClient.put(
        okPatient, new ContactClient.Contact("+84900000007", "ok@example.test", "en"));

    CountDownLatch okSent = emailChannel.expectSends(1);

    Instant now = Instant.now();
    String failingId =
        insertReminder(
            failingPatient.toString(),
            "t-2h",
            now.plusSeconds(7_200),
            now.minusSeconds(20),
            now.minusSeconds(20),
            "scheduled");
    String okId =
        insertReminder(
            okPatient.toString(),
            "t-2h",
            now.plusSeconds(7_200),
            now.minusSeconds(10),
            now.minusSeconds(10),
            "scheduled");

    assertThat(okSent.await(5, TimeUnit.SECONDS)).isTrue();
    awaitStatus(okId, "sent");

    Document failedDoc =
        awaitCondition(() -> {
          Document doc = mongoTemplate.findById(failingId, Document.class, "reminders");
          return doc != null
                  && "scheduled".equals(doc.getString("status"))
                  && Integer.valueOf(1).equals(doc.getInteger("attempts"))
              ? doc
              : null;
        });

    assertThat(failedDoc).isNotNull();
    assertThat(failedDoc.getString("status")).isEqualTo("scheduled");
    assertThat(failedDoc.getInteger("attempts")).isEqualTo(1);
    assertThat(failedDoc.getDate("dueAt").toInstant()).isAfter(now);
    assertThat(emailChannel.sentMessages())
        .extracting(NotificationMessage::recipient)
        .containsExactly("ok@example.test");
  }

  @Test
  void twoWorkersSendDueReminderExactlyOnce() throws Exception {
    UUID patientId = UUID.randomUUID();
    contactClient.put(
        patientId, new ContactClient.Contact("+84900000008", "once@example.test", "en"));

    Instant now = Instant.now();
    String reminderId =
        insertReminder(
            patientId.toString(),
            "t-2h",
            now.plusSeconds(7_200),
            now.minusSeconds(5),
            now.minusSeconds(5),
            "scheduled");

    CountDownLatch start = new CountDownLatch(1);
    try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
      Future<Integer> w1 =
          pool.submit(() -> {
            start.await();
            return workLoop.runBatch(dispatcher::dispatch);
          });
      Future<Integer> w2 =
          pool.submit(() -> {
            start.await();
            return workLoop.runBatch(dispatcher::dispatch);
          });
      start.countDown();
      w1.get(5, TimeUnit.SECONDS);
      w2.get(5, TimeUnit.SECONDS);
    }

    Document stored = awaitStatus(reminderId, "sent");
    assertThat(stored).isNotNull();
    assertThat(stored.getString("status")).isEqualTo("sent");
    assertThat(emailChannel.sentMessages()).hasSize(1);
  }

  @Test
  void preferencesControlChannelOrderLanguageAndQuietHours() throws Exception {
    UUID patientId = UUID.randomUUID();
    Instant now = Instant.now();
    ZonedDateTime localNow = now.atZone(BUSINESS_ZONE);
    String quietStart = HH_MM.format(localNow.minusHours(1));
    String quietEnd = HH_MM.format(localNow.plusHours(2));

    contactClient.put(
        patientId, new ContactClient.Contact("+84900000010", "quiet-vi@example.test", "vi"));
    preferenceStore.save(
        patientId.toString(),
        new NotificationPreferences(List.of("push", "email"), "vi", quietStart, quietEnd),
        0,
        now);
    deviceTokenStore.upsert(
        "synthetic-fcm-token-1", "android", "Patient/" + patientId, now.minusSeconds(30));

    CountDownLatch emailSent = emailChannel.expectSends(1);

    // t-24h falls inside quiet hours -> must be deferred, not sent.
    String quietId =
        insertReminder(
            patientId.toString(),
            "t-24h",
            now.plusSeconds(86_400),
            now.minusSeconds(10),
            now.minusSeconds(10),
            "scheduled");

    // t-2h bypasses quiet hours -> under email-only default, disabled push falls back to email in
    // Vietnamese.
    String urgentId =
        insertReminder(
            patientId.toString(),
            "t-2h",
            now.plusSeconds(7_200),
            now.minusSeconds(5),
            now.minusSeconds(5),
            "scheduled");

    assertThat(emailSent.await(5, TimeUnit.SECONDS)).isTrue();
    awaitStatus(urgentId, "sent");

    Document deferredDoc =
        awaitCondition(() -> {
          Document doc = mongoTemplate.findById(quietId, Document.class, "reminders");
          return doc != null
                  && "scheduled".equals(doc.getString("status"))
                  && doc.getDate("dueAt").toInstant().isAfter(now)
              ? doc
              : null;
        });

    assertThat(deferredDoc).isNotNull();
    assertThat(deferredDoc.getInteger("attempts")).isZero();
    assertThat(emailChannel.sentMessages()).hasSize(1);
    assertThat(emailChannel.sentMessages().get(0).recipient()).isEqualTo("quiet-vi@example.test");
    assertThat(emailChannel.sentMessages().get(0).content()).contains("Bác sĩ");
    assertThat(pushChannel.sentMessages()).isEmpty();
  }

  @Test
  void slowProviderDoesNotBlockOtherScheduledTasks() throws Exception {
    UUID patientId = UUID.randomUUID();
    contactClient.put(
        patientId, new ContactClient.Contact("+84900000009", "slow@example.test", "en"));

    CountDownLatch providerEntered = new CountDownLatch(1);
    CountDownLatch releaseProvider = new CountDownLatch(1);
    emailChannel.onSend(msg -> {
      providerEntered.countDown();
      try {
        releaseProvider.await(5, TimeUnit.SECONDS);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
      return NotificationResult.success("slow-ok");
    });

    Instant now = Instant.now();
    insertReminder(
        patientId.toString(),
        "t-2h",
        now.plusSeconds(7_200),
        now.minusSeconds(5),
        now.minusSeconds(5),
        "scheduled");

    assertThat(providerEntered.await(5, TimeUnit.SECONDS))
        .as("Reminder dispatch should enter slow provider")
        .isTrue();

    try {
      CountDownLatch otherTaskRan = new CountDownLatch(1);
      taskScheduler.schedule(otherTaskRan::countDown, Instant.now());
      assertThat(otherTaskRan.await(2, TimeUnit.SECONDS))
          .as("Other scheduled jobs (recovery, DPO alerts) must not be blocked by a slow provider")
          .isTrue();
    } finally {
      releaseProvider.countDown();
    }
  }

  private String insertReminder(
      String patientId,
      String kind,
      Instant appointmentStart,
      Instant dueAt,
      Instant scheduledAt,
      String status) {
    Instant now = Instant.now();
    String id = UUID.randomUUID().toString();
    String subjectRef =
        "result-available".equals(kind)
            ? "DocumentReference/" + UUID.randomUUID()
            : "Appointment/" + UUID.randomUUID();
    mongoTemplate.insert(
        new Document("_id", id)
            .append("subjectRef", subjectRef)
            .append("patientId", patientId)
            .append("kind", kind)
            .append(
                "appointmentStart", appointmentStart == null ? null : Date.from(appointmentStart))
            .append("dueAt", Date.from(dueAt))
            .append("scheduledAt", Date.from(scheduledAt))
            .append("status", status)
            .append("attempts", 0)
            .append("lockedUntil", null)
            .append("deliveries", List.of())
            .append("createdAt", Date.from(now.minusSeconds(60)))
            .append("updatedAt", Date.from(now.minusSeconds(60)))
            .append("completedAt", "cancelled".equals(status) ? Date.from(now) : null),
        "reminders");
    return id;
  }

  private Document awaitStatus(String reminderId, String expectedStatus) {
    return awaitCondition(() -> {
      Document doc = mongoTemplate.findById(reminderId, Document.class, "reminders");
      return doc != null && expectedStatus.equals(doc.getString("status")) ? doc : null;
    });
  }

  private static <T> T awaitCondition(java.util.function.Supplier<T> supplier) {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    while (System.nanoTime() < deadline) {
      T value = supplier.get();
      if (value != null) {
        return value;
      }
      Thread.onSpinWait();
    }
    return supplier.get();
  }

  @TestConfiguration
  static class TestChannelsConfig {
    @Bean
    RecordingChannel pushChannel() {
      return new RecordingChannel("push");
    }

    @Bean
    RecordingChannel emailChannel() {
      return new RecordingChannel("email");
    }

    @Bean
    RecordingChannel smsChannel() {
      return new RecordingChannel("sms");
    }

    @Bean
    @Primary
    StubContactClient stubContactClient() {
      return new StubContactClient();
    }

    @Bean
    @Primary
    AppointmentStatusClient stubAppointmentStatusClient() {
      return id -> Optional.of(new AppointmentStatusClient.AppointmentStatus("booked", null));
    }
  }

  static final class RecordingChannel implements NotificationChannel {
    private final String name;
    private final List<NotificationMessage> sent = new CopyOnWriteArrayList<>();
    private volatile CountDownLatch latch = new CountDownLatch(0);
    private volatile Function<NotificationMessage, NotificationResult> handler;

    RecordingChannel(String name) {
      this.name = name;
    }

    @Override
    public String channelName() {
      return name;
    }

    @Override
    public NotificationResult send(NotificationMessage message) {
      Function<NotificationMessage, NotificationResult> custom = handler;
      NotificationResult result =
          custom != null
              ? custom.apply(message)
              : NotificationResult.success(name + "-msg-" + (sent.size() + 1));
      sent.add(message);
      latch.countDown();
      return result;
    }

    void onSend(Function<NotificationMessage, NotificationResult> handler) {
      this.handler = handler;
    }

    CountDownLatch expectSends(int count) {
      CountDownLatch next = new CountDownLatch(count);
      this.latch = next;
      return next;
    }

    List<NotificationMessage> sentMessages() {
      return List.copyOf(sent);
    }

    void reset() {
      sent.clear();
      handler = null;
      latch = new CountDownLatch(0);
    }
  }

  static final class StubContactClient implements ContactClient {
    private final Map<UUID, Contact> contacts = new ConcurrentHashMap<>();
    private final Map<UUID, Boolean> failures = new ConcurrentHashMap<>();

    void put(UUID patientId, Contact contact) {
      contacts.put(patientId, contact);
    }

    void failFor(UUID patientId) {
      failures.put(patientId, Boolean.TRUE);
    }

    void clear() {
      contacts.clear();
      failures.clear();
    }

    @Override
    public Optional<Contact> findContact(UUID patientId) {
      if (failures.containsKey(patientId)) {
        throw new ShpException("dependency-unavailable");
      }
      return Optional.ofNullable(contacts.get(patientId));
    }
  }
}
