package org.shp.notification.infra;

import static org.junit.jupiter.api.Assertions.*;

import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.distribution.CountAtBucket;
import io.micrometer.core.instrument.simple.SimpleConfig;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.bson.Document;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.shp.notification.app.NotificationChannel;
import org.shp.notification.app.NotificationMessage;
import org.shp.notification.app.NotificationResult;
import org.shp.notification.app.ReminderSender;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mongodb.MongoDBContainer;

@Testcontainers
class ReminderLatencyNfrP8IntegrationTest {

  private static final int TOTAL = 1001;
  private static final double REQUIRED_RATIO = 0.99;

  @Container static final MongoDBContainer MONGO = new MongoDBContainer("mongo:7.0");

  private MongoClient client;

  @AfterEach
  void tearDown() {
    if (client != null) {
      client.close();
    }
  }

  @Test
  void moreThanOneThousandRemindersMeetNfrP8WithFakeProvider() {
    client = MongoClients.create(MONGO.getReplicaSetUrl());

    MongoTemplate mongo = new MongoTemplate(client, "notification_ntf13_nfrp8_test");

    mongo.dropCollection("reminders");

    MongoReminderWorkQueue queue = new MongoReminderWorkQueue(mongo);
    // A long step keeps the time-windowed histogram buckets from expiring during a slow run.
    SimpleConfig metricsConfig =
        key -> "simple.step".equals(key) ? Duration.ofHours(1).toString() : null;
    SimpleMeterRegistry metrics =
        new SimpleMeterRegistry(metricsConfig, io.micrometer.core.instrument.Clock.SYSTEM);
    AtomicInteger providerCalls = new AtomicInteger();

    NotificationChannel fakeProvider =
        new NotificationChannel() {
          @Override
          public String channelName() {
            return "push";
          }

          @Override
          public NotificationResult send(NotificationMessage message) {
            return NotificationResult.success("fake-" + providerCalls.incrementAndGet());
          }
        };

    ReminderSender sender =
        new ReminderSender(queue, List.of(fakeProvider), metrics, Clock.systemUTC());

    Instant now = Instant.now();
    Instant scheduledAt = now.minusSeconds(30);

    List<Document> reminders = new ArrayList<>(TOTAL);

    for (int i = 0; i < TOTAL; i++) {
      String id = "nfr-p8-" + i;

      reminders.add(
          new Document("_id", id)
              .append("subjectRef", "Appointment/" + id)
              .append("patientId", "synthetic-patient-" + i)
              .append("kind", "t-24h")
              .append("appointmentStart", Date.from(now.plusSeconds(86400)))
              .append("scheduledAt", Date.from(scheduledAt))
              .append("dueAt", Date.from(scheduledAt))
              .append("status", "scheduled")
              .append("attempts", 0)
              .append("lockedUntil", null)
              .append("deliveries", List.of())
              .append("createdAt", Date.from(now))
              .append("updatedAt", Date.from(now)));
    }

    mongo.getCollection("reminders").insertMany(reminders);

    int processed = 0;

    while (processed < TOTAL) {
      Document claimed = queue.claimNext().orElseThrow();

      boolean persisted =
          sender.sendClaimed(
              claimed,
              List.of("push"),
              channel ->
                  new NotificationMessage(
                      "synthetic-recipient", "Reminder", "Synthetic appointment reminder"));

      assertTrue(persisted, "Failed to persist reminder " + claimed.getString("_id"));
      processed++;
    }

    Timer latency =
        metrics
            .get("shp.notification.send.latency")
            .tags("channel", "push", "kind", "t-24h")
            .timer();

    double maxLatencySeconds = latency.max(TimeUnit.SECONDS);

    long sent = mongo.getCollection("reminders").countDocuments(new Document("status", "sent"));

    long onTime = 0;

    for (Document reminder : mongo.getCollection("reminders").find()) {
      Date scheduled = reminder.getDate("scheduledAt");
      Date completed = reminder.getDate("completedAt");

      if ("sent".equals(reminder.getString("status"))
          && scheduled != null
          && completed != null
          && !completed.toInstant().isAfter(scheduled.toInstant().plusSeconds(300))) {
        onTime++;
      }
    }

    double onTimeRatio = onTime / (double) TOTAL;

    CountAtBucket sloBucket =
        Arrays.stream(latency.takeSnapshot().histogramCounts())
            .filter(bucket -> bucket.bucket(TimeUnit.SECONDS) == 300)
            .findFirst()
            .orElseThrow(() -> new AssertionError("No 300 s SLO bucket on the latency metric"));
    long metricOnTime = (long) sloBucket.count();
    // TOTAL as the denominator, so a reminder that was never recorded counts as a miss.
    double metricOnTimeRatio = metricOnTime / (double) TOTAL;

    System.out.printf(
        "TC-NFR-P8: total=%d, sent=%d, metricCount=%d, "
            + "maxLatencySeconds=%.3f, onTimeRatio=%.4f, metricOnTimeRatio=%.4f%n",
        TOTAL, sent, latency.count(), maxLatencySeconds, onTimeRatio, metricOnTimeRatio);

    assertEquals(TOTAL, processed);
    assertEquals(TOTAL, providerCalls.get());
    assertEquals(TOTAL, latency.count());
    assertEquals(TOTAL, sent);

    assertTrue(
        metricOnTimeRatio >= REQUIRED_RATIO, "NFR-P8 requires >= 99% within 300 seconds (metric)");
    assertEquals(onTime, metricOnTime, "Metric and persisted delivery results disagree");
  }
}
