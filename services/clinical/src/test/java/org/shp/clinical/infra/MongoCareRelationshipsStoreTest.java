package org.shp.clinical.infra;

import static org.assertj.core.api.Assertions.assertThat;

import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.shp.clinical.app.CareRelationshipService;
import org.shp.clinical.domain.CareRelationship;
import org.shp.events.CloudEvents;
import org.shp.events.Uuids;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mongodb.MongoDBContainer;
import org.testcontainers.utility.DockerImageName;
import org.testcontainers.utility.MountableFile;
import tools.jackson.databind.node.ObjectNode;

/** CLN-13 on a real MongoDB with the validators of {@code contracts/db/mongo-clinical.js}. */
@Testcontainers
class MongoCareRelationshipsStoreTest {
  static final Instant NOW = Instant.parse("2026-11-20T02:15:00Z");
  static final Instant START_1 = Instant.parse("2026-12-03T01:15:00Z");
  static final Instant START_2 = Instant.parse("2026-12-10T01:15:00Z");

  @Container
  static final MongoDBContainer DB =
      new MongoDBContainer(
              DockerImageName.parse(System.getenv().getOrDefault("SHP_TEST_MONGO_IMAGE", "mongo:8"))
                  .asCompatibleSubstituteFor("mongo"))
          .withEnv("GLIBC_TUNABLES", "glibc.pthread.rseq=1")
          .withReplicaSet();

  static MongoClient client;
  static MongoCareRelationships store;
  static MongoClinicalReads reads;

  @BeforeAll
  static void applyTheContract() throws IOException, InterruptedException {
    Path root = Path.of("").toAbsolutePath();
    while (!Files.exists(root.resolve("contracts/db/mongo-clinical.js"))) {
      root = root.getParent();
    }
    DB.copyFileToContainer(
        MountableFile.forHostPath(root.resolve("contracts/db/mongo-clinical.js")),
        "/tmp/mongo-clinical.js");
    var run =
        DB.execInContainer(
            "mongosh", "--quiet", "mongodb://localhost:27017/care_test", "/tmp/mongo-clinical.js");
    assertThat(run.getExitCode()).as(run.getStdout() + run.getStderr()).isZero();

    client = MongoClients.create(DB.getReplicaSetUrl());
    var mongo = new MongoTemplate(client, "care_test");
    store = new MongoCareRelationships(mongo);
    reads = new MongoClinicalReads(mongo);
  }

  @AfterAll
  static void close() {
    client.close();
  }

  @Test
  void aDocumentWithOnlyACancelledSourceIsAcceptedAndGivesNoCare() {
    var tombstone =
        CareRelationship.empty("p9", "q9")
            .ended(CareRelationship.APPOINTMENT, "a9", "cancelled", START_1);

    store.save(tombstone);

    assertThat(store.find("p9", "q9")).contains(tombstone);
    assertThat(tombstone.sources().getFirst().version()).isEqualTo(Long.MAX_VALUE);
    assertThat(reads.careRelationship("p9", "q9", NOW)).isEmpty();
  }

  @Test
  void rescheduleToAnotherPractitionerMovesCare() {
    var service = new CareRelationshipService(store);
    ObjectNode booked = CloudEvents.JSON.createObjectNode();
    booked.put("appointmentId", "a1");
    booked.put("practitionerId", "p1");
    booked.put("patientId", "q1");
    booked.put("start", START_1.toString());
    booked.put("version", 1);
    handle(service, CareRelationshipService.BOOKED, booked);
    assertThat(reads.careRelationship("p1", "q1", NOW)).isPresent();

    ObjectNode moved = CloudEvents.JSON.createObjectNode();
    moved.put("oldAppointmentId", "a1");
    moved.put("newAppointmentId", "a2");
    moved.put("practitionerId", "p2");
    moved.put("patientId", "q1");
    moved.put("oldStart", START_1.toString());
    moved.put("newStart", START_2.toString());
    moved.put("version", 1);
    handle(service, CareRelationshipService.RESCHEDULED, moved);

    assertThat(reads.careRelationship("p1", "q1", NOW)).isEmpty();
    assertThat(reads.careRelationship("p2", "q1", NOW)).isPresent();
  }

  private static void handle(CareRelationshipService service, String type, ObjectNode data) {
    Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
    service.handle(
        CloudEvents.create("scheduling", type, "Appointment/test", data, clock, Uuids.v7(clock)));
  }
}
