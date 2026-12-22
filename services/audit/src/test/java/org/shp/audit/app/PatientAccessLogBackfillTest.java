package org.shp.audit.app;

import static org.assertj.core.api.Assertions.assertThat;

import com.azure.storage.blob.BlobContainerClient;
import com.azure.storage.blob.BlobServiceClientBuilder;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Date;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.bson.Document;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.shp.audit.AuditTestContainers;
import org.shp.audit.app.PatientAccessLogBackfill.Result;
import org.shp.audit.app.PatientAccessLogBackfill.Status;
import org.shp.audit.infra.AuditSpool;
import org.shp.audit.infra.MongoBreakGlassReviewStore;
import org.shp.audit.infra.MongoPatientAccessLogStore;
import org.shp.audit.infra.WormAuditLog;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mongodb.MongoDBContainer;

@Testcontainers
class PatientAccessLogBackfillTest {

  @Container static final MongoDBContainer DB = AuditTestContainers.mongo();
  @Container static final GenericContainer<?> AZURITE = AuditTestContainers.azurite();

  private static final Instant NOW = Instant.parse("2026-12-22T09:00:00Z");
  private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
  private static final String PATIENT = "0192f8a4-6c1e-7b2a-9f00-1a2b3c4d5e02";

  private static MongoClient client;
  private MongoTemplate mongo;
  private BlobContainerClient container;
  private WormAuditLog worm;
  private AuditSpool spool;
  private MongoPatientAccessLogStore store;
  private PatientAccessLogService service;

  @BeforeAll
  static void connect() {
    client = MongoClients.create(DB.getReplicaSetUrl());
  }

  @AfterAll
  static void close() {
    if (client != null) {
      client.close();
    }
  }

  @BeforeEach
  void setUp() {
    mongo = new MongoTemplate(client, "audit_backfill_test");
    mongo.remove(new Query(), AuditSpool.SPOOL);
    mongo.remove(new Query(), MongoPatientAccessLogStore.COLLECTION);
    mongo.remove(new Query(), MongoBreakGlassReviewStore.COLLECTION);
    mongo.remove(new Query(), PatientAccessLogBackfill.STATE_COLLECTION);

    String containerName = "audit-" + UUID.randomUUID().toString().substring(0, 8);
    container =
        new BlobServiceClientBuilder()
            .connectionString(AuditTestContainers.connectionString(AZURITE))
            .buildClient()
            .getBlobContainerClient(containerName);
    container.create();

    worm = new WormAuditLog(container, "audit-0", CLOCK);
    spool = new AuditSpool(mongo, CLOCK);
    spool.ensureCollections();
    store = new MongoPatientAccessLogStore(mongo);
    store.ensureCollections();
    var reviews = new MongoBreakGlassReviewStore(mongo);
    reviews.ensureCollections();
    service = new PatientAccessLogService(store, reviews, id -> Optional.empty(), CLOCK);
  }

  @Test
  void readsSpoolAndEveryWormBlobOnceAndNeverRepeatsACompletedRun() {
    String spoolEventId = UUID.randomUUID().toString();
    spool.add(spoolEventId, "audit-0", recordLine(spoolEventId, NOW.minusSeconds(10)));
    // audit-0-10 sorts before audit-0-2 by name: no blob may be skipped because of that.
    for (int i = 0; i < 11; i++) {
      worm.append(List.of(recordLine(UUID.randomUUID().toString(), NOW.minusSeconds(60 + i))));
    }
    var otherReplica = new WormAuditLog(container, "audit-1", CLOCK);
    otherReplica.append(List.of(recordLine(UUID.randomUUID().toString(), NOW.minusSeconds(90))));

    var first = backfill(container, "initial").run();
    assertThat(first).isEqualTo(new Result(Status.COMPLETED, 12, 13));

    worm.append(List.of(recordLine(UUID.randomUUID().toString(), NOW.minusSeconds(30))));
    assertThat(backfill(container, "initial").run())
        .isEqualTo(new Result(Status.ALREADY_COMPLETED, 0, 0));

    // A new run id repeats the whole range; existing entries are not duplicated.
    assertThat(backfill(container, "repair-1").run())
        .isEqualTo(new Result(Status.COMPLETED, 13, 1));
    assertThat(service.listForPatient(PATIENT, 100, null).items()).hasSize(14);
  }

  @Test
  void resumesAtTheFirstUnfinishedDayAfterAFailure() {
    var twoDaysAgo = NOW.minus(Duration.ofDays(2));
    var old = new WormAuditLog(container, "audit-0", Clock.fixed(twoDaysAgo, ZoneOffset.UTC));
    old.append(List.of(recordLine(UUID.randomUUID().toString(), twoDaysAgo)));

    var unreachable =
        new PatientAccessLogBackfill(
            mongo,
            service,
            () -> {
              throw new IllegalStateException("storage down");
            },
            "initial",
            CLOCK);
    assertThat(unreachable.run().status()).isEqualTo(Status.FAILED);

    // The lease was released, so another replica continues at once.
    assertThat(backfill(container, "initial").run()).isEqualTo(new Result(Status.COMPLETED, 1, 1));

    // A checkpointed day is not read again.
    mongo.updateFirst(
        Query.query(Criteria.where("_id").is("initial")),
        new Update()
            .set("status", "failed")
            .unset("leaseUntil")
            .set("lastCompletedDay", "2026-12-21"),
        PatientAccessLogBackfill.STATE_COLLECTION);
    assertThat(backfill(container, "initial").run()).isEqualTo(new Result(Status.COMPLETED, 0, 0));
  }

  @Test
  void onlyOneReplicaWorksUntilTheLeaseExpires() {
    worm.append(List.of(recordLine(UUID.randomUUID().toString(), NOW.minusSeconds(60))));
    mongo.save(
        new Document("_id", "initial")
            .append("status", "running")
            .append("leaseOwner", "other")
            .append("leaseUntil", Date.from(NOW.plusSeconds(60))),
        PatientAccessLogBackfill.STATE_COLLECTION);
    assertThat(backfill(container, "initial").run().status()).isEqualTo(Status.BUSY);

    mongo.updateFirst(
        Query.query(Criteria.where("_id").is("initial")),
        new Update().set("leaseUntil", Date.from(NOW.minusSeconds(1))),
        PatientAccessLogBackfill.STATE_COLLECTION);
    assertThat(backfill(container, "initial").run()).isEqualTo(new Result(Status.COMPLETED, 1, 1));
  }

  private PatientAccessLogBackfill backfill(BlobContainerClient blobs, String runId) {
    return new PatientAccessLogBackfill(mongo, service, () -> blobs, runId, CLOCK);
  }

  private static String recordLine(String eventId, Instant occurredAt) {
    return """
    {"eventId":"%s","occurredAt":"%s","service":"clinical","action":"read","outcome":"success",\
    "actor":{"subject":"doc-1","role":"doctor","fhirUser":"Practitioner/doc-1"},\
    "patientId":"%s","resource":"Patient/%s","purposeOfUse":"TREAT",\
    "traceId":"0123456789abcdef0123456789abcdef","client":{"ip":"198.51.100.0","userAgent":"Test"}}\
    """
        .formatted(eventId, occurredAt, PATIENT, PATIENT);
  }
}
