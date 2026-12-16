package org.shp.audit.infra;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.azure.core.util.BinaryData;
import com.azure.storage.blob.BlobContainerClient;
import com.azure.storage.blob.BlobServiceClientBuilder;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import org.bson.Document;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.shp.audit.AuditTestContainers;
import org.shp.audit.domain.AuditExportRequest;
import org.shp.web.errors.ShpException;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Query;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mongodb.MongoDBContainer;
import tools.jackson.databind.JsonNode;

@Testcontainers
class WormAuditExportSourceTest {

  @Container static final MongoDBContainer DB = AuditTestContainers.mongo();

  @Container static final GenericContainer<?> AZURITE = AuditTestContainers.azurite();

  private static final Instant NOW = Instant.parse("2026-12-16T08:00:00Z");

  private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);

  private static final String PATIENT = "0192f8a4-6c1e-7b2a-9f00-1a2b3c4d5e02";

  private static final AuditExportRequest REQUEST =
      new AuditExportRequest(NOW.minus(Duration.ofDays(366)), NOW, null, "csv", "Synthetic report");

  private static MongoClient client;

  private MongoTemplate mongo;

  private BlobContainerClient container;

  private WormAuditLog worm;

  private WormAuditExportSource source;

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
  void reset() {

    mongo = new MongoTemplate(client, "audit_export_source_test");

    mongo.remove(new Query(), AuditSpool.SPOOL);

    var service =
        new BlobServiceClientBuilder()
            .connectionString(AuditTestContainers.connectionString(AZURITE))
            .buildClient();

    container = service.getBlobContainerClient("audit-" + UUID.randomUUID());

    container.create();

    worm = new WormAuditLog(container, "audit-0", CLOCK);

    source = new WormAuditExportSource(container, mongo);
  }

  private static String id(int number) {
    return "00000000-0000-0000-0000-%012d".formatted(number);
  }

  private static String record(int number, Instant occurredAt, String patientId) {

    return new Document("eventId", id(number))
        .append("occurredAt", occurredAt.toString())
        .append("service", "clinical")
        .append("action", "read")
        .append("outcome", "success")
        .append("actor", new Document("subject", "synthetic-doctor").append("role", "doctor"))
        .append("resource", "Patient")
        .append("patientId", patientId)
        .append("purposeOfUse", "ETREAT")
        .append("reason", "Synthetic emergency")
        .toJson();
  }

  private void spool(int number, String line) {

    mongo.insert(new Document("_id", id(number)).append("line", line), AuditSpool.SPOOL);
  }

  private static String eventId(JsonNode node) {
    return node.path("eventId").asString();
  }

  @Test
  void readsHistoricalRecordsOlderThan90Days() {

    worm.append(List.of(record(1, NOW.minus(Duration.ofDays(300)), PATIENT)));

    assertThat(source.read(REQUEST))
        .extracting(WormAuditExportSourceTest::eventId)
        .containsExactly(id(1));
  }

  @Test
  void readsPendingSpoolRecords() {

    spool(1, record(1, NOW, PATIENT));

    assertThat(source.read(REQUEST))
        .extracting(WormAuditExportSourceTest::eventId)
        .containsExactly(id(1));
  }

  @Test
  void combinesSpoolAndWormRecords() {

    worm.append(List.of(record(1, NOW.minusSeconds(60), PATIENT)));

    spool(2, record(2, NOW, PATIENT));

    assertThat(source.read(REQUEST))
        .extracting(WormAuditExportSourceTest::eventId)
        .containsExactly(id(2), id(1));
  }

  @Test
  void deduplicatesTheSameEventAcrossBothSources() {

    String line = record(1, NOW, PATIENT);

    spool(1, line);
    worm.append(List.of(line));

    assertThat(source.read(REQUEST))
        .extracting(WormAuditExportSourceTest::eventId)
        .containsExactly(id(1));
  }

  @Test
  void excludesRecordsOutsideTheRequestedRange() {

    worm.append(
        List.of(
            record(1, REQUEST.from().minusSeconds(1), PATIENT),
            record(2, REQUEST.from(), PATIENT),
            record(3, NOW, PATIENT),
            record(4, NOW.plusSeconds(1), PATIENT)));

    assertThat(source.read(REQUEST))
        .extracting(WormAuditExportSourceTest::eventId)
        .containsExactly(id(3), id(2));
  }

  @Test
  void filtersByPatientIdWhenRequested() {

    worm.append(
        List.of(
            record(1, NOW, PATIENT),
            record(2, NOW, UUID.randomUUID().toString()),
            record(3, NOW, null)));

    var filtered =
        new AuditExportRequest(
            REQUEST.from(), REQUEST.to(), UUID.fromString(PATIENT), "csv", REQUEST.purpose());

    assertThat(source.read(filtered))
        .extracting(WormAuditExportSourceTest::eventId)
        .containsExactly(id(1));
  }

  @Test
  void sortsEqualTimestampsByDescendingEventId() {

    worm.append(List.of(record(1, NOW, PATIENT), record(3, NOW, PATIENT), record(2, NOW, PATIENT)));

    assertThat(source.read(REQUEST))
        .extracting(WormAuditExportSourceTest::eventId)
        .containsExactly(id(3), id(2), id(1));
  }

  @Test
  void returnsEmptyWhenNoRecordsExist() {

    assertThat(source.read(REQUEST)).isEmpty();
  }

  @Test
  void rejectsUnverifiedBatch() {

    container.getBlobClient("v1/corrupt.ndjson").upload(BinaryData.fromString("corrupt"));

    assertThatThrownBy(() -> source.read(REQUEST)).isInstanceOf(ShpException.class);
  }

  @Test
  void rejectsInvalidSpoolRecord() {

    spool(1, "not-json");

    assertThatThrownBy(() -> source.read(REQUEST)).isInstanceOf(ShpException.class);
  }

  @Test
  void rejectsConflictingDuplicateEvents() {

    spool(1, record(1, NOW, PATIENT));

    worm.append(List.of(record(1, NOW.minusSeconds(1), PATIENT)));

    assertThatThrownBy(() -> source.read(REQUEST)).isInstanceOf(ShpException.class);
  }
}
