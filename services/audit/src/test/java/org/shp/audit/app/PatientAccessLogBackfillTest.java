package org.shp.audit.app;

import static org.assertj.core.api.Assertions.assertThat;

import com.azure.storage.blob.BlobContainerClient;
import com.azure.storage.blob.BlobServiceClientBuilder;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.shp.audit.AuditTestContainers;
import org.shp.audit.infra.AuditSpool;
import org.shp.audit.infra.MongoBreakGlassReviewStore;
import org.shp.audit.infra.MongoPatientAccessLogStore;
import org.shp.audit.infra.WormAuditLog;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Query;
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
  void backfillsSpoolAndWormResumesFromCheckpointAndIsIdempotent() {
    String spoolEventId = UUID.randomUUID().toString();
    spool.add(spoolEventId, "audit-0", recordLine(spoolEventId, NOW.minusSeconds(10)));

    String wormEvent1 = UUID.randomUUID().toString();
    worm.append(List.of(recordLine(wormEvent1, NOW.minusSeconds(60))));

    var backfill = new PatientAccessLogBackfill(mongo, service, container, CLOCK);
    var first = backfill.run();

    assertThat(first.wormRead()).isTrue();
    assertThat(first.processedBlobs()).isEqualTo(1);
    assertThat(first.inserted()).isEqualTo(2);
    assertThat(first.lastProcessedBlob()).isNotBlank();

    // Append a second WORM batch and re-run: must skip the first blob and process only the new one.
    String wormEvent2 = UUID.randomUUID().toString();
    worm.append(List.of(recordLine(wormEvent2, NOW.minusSeconds(30))));

    var second = backfill.run();
    assertThat(second.processedBlobs()).isEqualTo(1);
    assertThat(second.inserted()).isEqualTo(1);

    // Third run with nothing new is a clean idempotent no-op.
    var third = backfill.run();
    assertThat(third.processedBlobs()).isEqualTo(0);
    assertThat(third.inserted()).isEqualTo(0);

    var page = service.listForPatient(PATIENT, 20, null);
    assertThat(page.items()).hasSize(3);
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
