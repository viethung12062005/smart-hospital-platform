package org.shp.clinical.infra;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.shp.clinical.app.CareRelationshipService;
import org.shp.clinical.domain.CareRelationship;
import org.shp.data.mongo.MongoInbox;
import org.shp.data.mongo.MongoMessaging;
import org.shp.events.CloudEvent;
import org.shp.events.CloudEvents;
import org.shp.events.Uuids;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.mongodb.MongoTransactionManager;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.SimpleMongoClientDatabaseFactory;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.transaction.support.TransactionTemplate;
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
  static MongoTemplate mongo;
  static CareRelationshipService service;
  static MongoInbox inbox;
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
            "mongosh", "--quiet", "mongodb://localhost:27017/clinical", "/tmp/mongo-clinical.js");
    assertThat(run.getExitCode()).as(run.getStdout() + run.getStderr()).isZero();

    client = MongoClients.create(DB.getReplicaSetUrl());
    var factory = new SimpleMongoClientDatabaseFactory(client, "clinical");
    mongo = new MongoTemplate(factory);
    store = new MongoCareRelationships(mongo);
    reads = new MongoClinicalReads(mongo);
    service = new CareRelationshipService(store);
    inbox =
        new MongoInbox(
            mongo,
            new TransactionTemplate(new MongoTransactionManager(factory)),
            Clock.fixed(NOW, ZoneOffset.UTC));
    if (!mongo.collectionExists(MongoMessaging.INBOX)) {
      mongo.createCollection(MongoMessaging.INBOX); // as the service does at startup
    }
  }

  @BeforeEach
  void clean() {
    mongo.remove(new Query(), MongoCareRelationships.COLLECTION);
    mongo.remove(new Query(), MongoMessaging.INBOX);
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

  /** Without this the other tests could pass against a database that has no validator. */
  @Test
  void theContractValidatorRejectsADocumentOutsideTheSchema() {
    var bad =
        CareRelationship.empty("p8", "q8")
            .with(new CareRelationship.Source("unknown-type", "a8", "booked", START_1, 1));

    assertThatThrownBy(() -> store.save(bad))
        .isInstanceOf(DataIntegrityViolationException.class)
        .hasMessageContaining("Document failed validation");
    assertThat(store.find("p8", "q8")).isEmpty();
  }

  @Test
  void rescheduleToAnotherPractitionerMovesCare() {
    deliver(booked("p1", "a1", START_1));
    assertThat(reads.careRelationship("p1", "q1", NOW)).isPresent();
    deliver(rescheduled("a1", "a2", "p2"));

    assertThat(reads.careRelationship("p1", "q1", NOW)).isEmpty();
    assertThat(reads.careRelationship("p2", "q1", NOW)).isPresent();
  }

  @Test
  void rescheduleBeforeTheBookingGivesNoCareToTheOldPractitioner() {
    deliver(rescheduled("a1", "a2", "p2"));
    deliver(booked("p1", "a1", START_1));

    assertThat(reads.careRelationship("p1", "q1", NOW)).isEmpty();
    assertThat(reads.careRelationship("p2", "q1", NOW)).isPresent();
  }

  @Test
  void bookedThenCancelledRemovesCare() {
    deliver(booked("p1", "a1", START_1));
    assertThat(reads.careRelationship("p1", "q1", NOW)).isPresent();
    deliver(event(CareRelationshipService.CANCELLED, appointment("p1", "a1", START_1, 2)));

    assertThat(reads.careRelationship("p1", "q1", NOW)).isEmpty();
    var stored = store.find("p1", "q1").orElseThrow();
    assertThat(stored.validUntil()).isEmpty();
    assertThat(stored.sources())
        .singleElement()
        .satisfies(s -> {
          assertThat(s.status()).isEqualTo("cancelled");
          assertThat(s.version()).isEqualTo(2L);
        });
  }

  @Test
  void cancelledBeforeBookedGivesNoCare() {
    ObjectNode cancelled = appointment("p1", "a1", START_1, 2);
    deliver(event(CareRelationshipService.CANCELLED, cancelled));
    deliver(booked("p1", "a1", START_1));

    assertThat(reads.careRelationship("p1", "q1", NOW)).isEmpty();
    assertThat(store.find("p1", "q1").orElseThrow().sources())
        .singleElement()
        .extracting(CareRelationship.Source::status)
        .isEqualTo("cancelled");
  }

  /** As production: the handler runs inside the transaction of the inbox. */
  private static void deliver(CloudEvent event) {
    assertThat(
            inbox.handleOnce(CareRelationshipService.CONSUMER, event, () -> service.handle(event)))
        .isTrue();
  }

  private static ObjectNode appointment(
      String practitionerId, String appointmentId, Instant start, long version) {
    ObjectNode data = CloudEvents.JSON.createObjectNode();
    data.put("appointmentId", appointmentId);
    data.put("practitionerId", practitionerId);
    data.put("patientId", "q1");
    data.put("start", start.toString());
    data.put("version", version);
    return data;
  }

  private static CloudEvent booked(String practitionerId, String appointmentId, Instant start) {
    return event(
        CareRelationshipService.BOOKED, appointment(practitionerId, appointmentId, start, 1));
  }

  private static CloudEvent rescheduled(String oldId, String newId, String practitionerId) {
    ObjectNode data = CloudEvents.JSON.createObjectNode();
    data.put("oldAppointmentId", oldId);
    data.put("newAppointmentId", newId);
    data.put("practitionerId", practitionerId);
    data.put("patientId", "q1");
    data.put("oldStart", START_1.toString());
    data.put("newStart", START_2.toString());
    data.put("version", 1);
    return event(CareRelationshipService.RESCHEDULED, data);
  }

  private static CloudEvent event(String type, ObjectNode data) {
    Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
    return CloudEvents.create("scheduling", type, "Appointment/test", data, clock, Uuids.v7(clock));
  }
}
