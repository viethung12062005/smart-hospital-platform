package org.shp.document.app;

import static org.assertj.core.api.Assertions.assertThat;

import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.bson.Document;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.shp.document.config.BlobStoreProperties;
import org.shp.document.domain.BlobStore;
import org.shp.document.domain.SignedUrl;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.SimpleMongoClientDatabaseFactory;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mongodb.MongoDBContainer;
import org.testcontainers.utility.DockerImageName;

/** DOC-11: what the cleanup removes and keeps, on a real MongoDB (synthetic data). */
@Testcontainers
class DocumentCleanupJobTest {
  @Container
  static final MongoDBContainer DB =
      new MongoDBContainer(
              DockerImageName.parse(System.getenv().getOrDefault("SHP_TEST_MONGO_IMAGE", "mongo:8"))
                  .asCompatibleSubstituteFor("mongo"))
          .withEnv("GLIBC_TUNABLES", "glibc.pthread.rseq=1")
          .withReplicaSet();

  private static final Instant NOW = Instant.parse("2026-12-03T01:30:00Z");
  private static final Instant OLD = NOW.minus(Duration.ofHours(25));

  private static MongoClient client;
  private static MongoTemplate mongo;

  private final Map<String, Instant> blobs = new HashMap<>();
  private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
  private DocumentCleanupJob job;

  @BeforeAll
  static void connect() {
    client = MongoClients.create(DB.getReplicaSetUrl());
    mongo = new MongoTemplate(new SimpleMongoClientDatabaseFactory(client, "cleanup"));
  }

  @AfterAll
  static void close() {
    client.close();
  }

  @BeforeEach
  void seed() {
    mongo.dropCollection(UploadService.DOCUMENTS);
    mongo.dropCollection(UploadService.SESSIONS);
    job =
        new DocumentCleanupJob(
            mongo,
            store(),
            new BlobStoreProperties(null, null, null),
            meters,
            Clock.fixed(NOW, ZoneOffset.UTC),
            Duration.ofHours(24),
            Duration.ofMinutes(30));
  }

  @Test
  void onlyExpiredPendingUploadsAreRemoved() {
    document("expired", "pending-upload", OLD);
    document("fresh", "pending-upload", NOW.minus(Duration.ofHours(23)));
    document("available", "available", OLD);
    document("scanning", "scanning", OLD);
    document("quarantined", "quarantined", OLD);
    session("expired", "patients/expired", "open", NOW.minus(Duration.ofHours(24)));

    assertThat(job.runOnce()).isEqualTo(new DocumentCleanupJob.CleanupReport(1, 0));

    assertThat(mongo.findAll(Document.class, UploadService.DOCUMENTS))
        .extracting(d -> d.getString("_id"))
        .containsExactlyInAnyOrder("fresh", "available", "scanning", "quarantined");
    assertThat(mongo.findAll(Document.class, UploadService.SESSIONS)).isEmpty();
    assertThat(blobs)
        .containsOnlyKeys(
            "patients/fresh", "patients/available", "patients/scanning", "patients/quarantined");
    assertThat(meters.counter("shp.document.cleanup", "type", "pending-upload").count())
        .isEqualTo(1);
  }

  @Test
  void oldUnreferencedBlobsAreRemovedAndTheRestKept() {
    document("released", "available", OLD);
    mongo.updateFirst(
        Query.query(Criteria.where("_id").is("released")),
        Update.update("blob.uploadPath", "patients/upload"),
        UploadService.DOCUMENTS);
    blobs.put("patients/upload", OLD);
    blobs.put("patients/orphan", OLD);
    blobs.put("patients/recent", NOW.minus(Duration.ofMinutes(5)));
    blobs.put("patients/undated", null);
    blobs.put("patients/open", OLD);
    blobs.put("patients/closed", OLD);
    session("a", "patients/open", "open", NOW.plusSeconds(60));
    session("b", "patients/closed", "open", NOW.minusSeconds(60));

    assertThat(job.runOnce()).isEqualTo(new DocumentCleanupJob.CleanupReport(0, 2));

    assertThat(blobs)
        .containsOnlyKeys(
            "patients/released",
            "patients/upload",
            "patients/recent",
            "patients/undated",
            "patients/open");
    assertThat(meters.counter("shp.document.cleanup", "type", "orphan-blob").count()).isEqualTo(2);
  }

  private void document(String id, String state, Instant createdAt) {
    mongo.insert(
        new Document("_id", id)
            .append("processing", new Document("state", state))
            .append("blob", new Document("container", "documents").append("path", "patients/" + id))
            .append("createdAt", Date.from(createdAt)),
        UploadService.DOCUMENTS);
    blobs.put("patients/" + id, OLD);
  }

  private void session(String documentId, String path, String state, Instant expiresAt) {
    mongo.insert(
        new Document("documentId", documentId)
            .append("blobPath", path)
            .append("state", state)
            .append("expiresAt", Date.from(expiresAt)),
        UploadService.SESSIONS);
  }

  private BlobStore store() {
    return new BlobStore() {
      @Override
      public Optional<BlobInfo> stat(String container, String path) {
        throw new UnsupportedOperationException();
      }

      @Override
      public byte[] get(String container, String path) {
        throw new UnsupportedOperationException();
      }

      @Override
      public void put(String container, String path, byte[] content, String contentType) {
        throw new UnsupportedOperationException();
      }

      @Override
      public boolean delete(String container, String path) {
        boolean existed = blobs.containsKey(path);
        blobs.remove(path);
        return existed;
      }

      @Override
      public List<BlobEntry> list(String container, String prefix) {
        return blobs.entrySet().stream().map(e -> new BlobEntry(e.getKey(), e.getValue())).toList();
      }

      @Override
      public SignedUrl uploadUrl(String container, String path, String contentType) {
        throw new UnsupportedOperationException();
      }

      @Override
      public SignedUrl downloadUrl(String container, String path, String fileName) {
        throw new UnsupportedOperationException();
      }

      @Override
      public SignedUrl downloadUrl(String container, String path, String fileName, Duration ttl) {
        throw new UnsupportedOperationException();
      }
    };
  }
}
