package org.shp.notification.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.UUID;
import org.bson.Document;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.shp.notification.config.ReminderDispatchScheduling;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.ApplicationContext;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mongodb.MongoDBContainer;
import org.testcontainers.utility.DockerImageName;

@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {
      "shp.auth.authority=https://idp.test/realms/shp",
      "shp.auth.audience=shp-api",
      "shp.notification.reminders.dispatch.enabled=false",
      "shp.notification.reminders.poll-interval-ms=50"
    })
@Testcontainers
class ReminderDispatchDisabledIntegrationTest {

  @Container @ServiceConnection
  static final MongoDBContainer MONGO =
      new MongoDBContainer(
              DockerImageName.parse(System.getenv().getOrDefault("SHP_TEST_MONGO_IMAGE", "mongo:8"))
                  .asCompatibleSubstituteFor("mongo"))
          .withEnv("GLIBC_TUNABLES", "glibc.pthread.rseq=1")
          .withReplicaSet();

  @Autowired ApplicationContext context;
  @Autowired MongoTemplate mongoTemplate;

  @BeforeEach
  void reset() {
    mongoTemplate.dropCollection("reminders");
  }

  @Test
  void whenDispatchIsDisabledSchedulerIsAbsentAndDueReminderRemainsScheduled() {
    assertThat(context.getBeansOfType(ReminderDispatchScheduling.class)).isEmpty();

    Instant now = Instant.now();
    String id = UUID.randomUUID().toString();
    mongoTemplate.insert(
        new Document("_id", id)
            .append("subjectRef", "Appointment/" + UUID.randomUUID())
            .append("patientId", UUID.randomUUID().toString())
            .append("kind", "t-2h")
            .append("appointmentStart", Date.from(now.plusSeconds(7_200)))
            .append("dueAt", Date.from(now.minusSeconds(10)))
            .append("scheduledAt", Date.from(now.minusSeconds(10)))
            .append("status", "scheduled")
            .append("attempts", 0)
            .append("lockedUntil", null)
            .append("deliveries", List.of())
            .append("createdAt", Date.from(now.minusSeconds(60)))
            .append("updatedAt", Date.from(now.minusSeconds(60)))
            .append("completedAt", null),
        "reminders");

    Document stored = mongoTemplate.findById(id, Document.class, "reminders");
    assertThat(stored).isNotNull();
    assertThat(stored.getString("status")).isEqualTo("scheduled");
    assertThat(stored.getInteger("attempts")).isZero();
    assertThat(stored.getList("deliveries", Document.class)).isEmpty();
  }
}
