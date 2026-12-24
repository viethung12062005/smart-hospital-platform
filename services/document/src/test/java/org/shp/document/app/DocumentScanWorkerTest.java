package org.shp.document.app;

import static org.assertj.core.api.Assertions.assertThat;

import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.bson.Document;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.shp.data.mongo.MongoOutbox;
import org.shp.document.config.BlobStoreProperties;
import org.shp.document.domain.BlobStore;
import org.shp.document.domain.DocumentFileValidator;
import org.shp.document.domain.MalwareScanner;
import org.shp.document.domain.MalwareScanner.Verdict;
import org.shp.document.domain.SignedUrl;
import org.springframework.data.mongodb.MongoTransactionManager;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.SimpleMongoClientDatabaseFactory;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mongodb.MongoDBContainer;
import org.testcontainers.utility.DockerImageName;

/** DOC-13: which documents one poll scans and what becomes of them (synthetic data). */
@Testcontainers
class DocumentScanWorkerTest {
  @Container
  static final MongoDBContainer DB =
      new MongoDBContainer(
              DockerImageName.parse(System.getenv().getOrDefault("SHP_TEST_MONGO_IMAGE", "mongo:8"))
                  .asCompatibleSubstituteFor("mongo"))
          .withEnv("GLIBC_TUNABLES", "glibc.pthread.rseq=1")
          .withReplicaSet();

  private static final Instant NOW = Instant.parse("2026-12-03T01:30:00Z");

  private static MongoClient client;
  private static MongoTemplate mongo;
  private static TransactionTemplate tx;

  private final Map<String, byte[]> blobs = new HashMap<>();
  private DocumentScanService service;

  @BeforeAll
  static void connect() {
    client = MongoClients.create(DB.getReplicaSetUrl());
    var factory = new SimpleMongoClientDatabaseFactory(client, "worker");
    mongo = new MongoTemplate(factory);
    tx = new TransactionTemplate(new MongoTransactionManager(factory));
  }

  @AfterAll
  static void close() {
    client.close();
  }

  @BeforeEach
  void seed() {
    for (String c : new String[] {UploadService.DOCUMENTS, "outbox"}) {
      mongo.dropCollection(c);
      mongo.createCollection(c);
    }
    service =
        new DocumentScanService(
            mongo,
            tx,
            store(),
            new MongoOutbox(mongo),
            new BlobStoreProperties(null, null, null),
            new SimpleMeterRegistry(),
            Clock.fixed(NOW, ZoneOffset.UTC),
            Duration.ZERO);
  }

  @Test
  void scanningDocumentsAreScannedAndOthersSkipped() {
    String clean = document("scanning", "clean", 1);
    String infected = document("scanning", "infected", 2);
    String pending = document("pending-upload", "clean", 0);

    assertThat(worker(20).pollOnce()).isEqualTo(2);

    assertThat(state(clean)).isEqualTo("available");
    assertThat(state(infected)).isEqualTo("quarantined");
    assertThat(state(pending)).isEqualTo("pending-upload");
  }

  @Test
  void theBatchTakesTheOldestFirst() {
    String newer = document("scanning", "clean", 2);
    String older = document("scanning", "clean", 1);

    assertThat(worker(1).pollOnce()).isEqualTo(1);

    assertThat(state(older)).isEqualTo("available");
    assertThat(state(newer)).isEqualTo("scanning");
  }

  @Test
  void oneFailingDocumentDoesNotBlockTheBatch() {
    String broken = document("scanning", "clean", 1);
    mongo.updateFirst(
        Query.query(Criteria.where("_id").is(broken)),
        new Update().unset("blob"),
        UploadService.DOCUMENTS);
    String clean = document("scanning", "clean", 2);

    assertThat(worker(20).pollOnce()).isEqualTo(2);

    assertThat(state(broken)).isEqualTo("scanning");
    assertThat(state(clean)).isEqualTo("available");
  }

  private DocumentScanWorker worker(int batchSize) {
    MalwareScanner scanner =
        content ->
            new String(content, StandardCharsets.UTF_8).contains("infected")
                ? Verdict.INFECTED
                : Verdict.CLEAN;
    return new DocumentScanWorker(mongo, service, scanner, batchSize);
  }

  private String state(String id) {
    return mongo
        .findById(id, Document.class, UploadService.DOCUMENTS)
        .get("processing", Document.class)
        .getString("state");
  }

  private String document(String state, String text, int minute) {
    String id = UUID.randomUUID().toString();
    byte[] content = text.getBytes(StandardCharsets.UTF_8);
    String path = "patients/p/" + id + "/v1/original.pdf";
    blobs.put("documents/" + path, content);
    mongo.insert(
        new Document("_id", id)
            .append("versionId", 1L)
            .append("lastUpdated", Date.from(NOW.minusSeconds(3600 - minute * 60L)))
            .append("patientId", UUID.randomUUID().toString())
            .append("resource", new Document("resourceType", "DocumentReference"))
            .append("processing", new Document("state", state))
            .append(
                "blob",
                new Document("container", "documents")
                    .append("path", path)
                    .append("contentType", "application/pdf")
                    .append("size", (long) content.length)
                    .append("sha256", DocumentFileValidator.sha256(content)))
            .append("search", new Document("type", "11502-2"))
            .append("createdBy", "synthetic-user"),
        UploadService.DOCUMENTS);
    return id;
  }

  private BlobStore store() {
    return new BlobStore() {
      @Override
      public Optional<BlobInfo> stat(String container, String path) {
        throw new UnsupportedOperationException();
      }

      @Override
      public byte[] get(String container, String path) {
        return blobs.get(container + "/" + path);
      }

      @Override
      public void put(String container, String path, byte[] content, String contentType) {
        blobs.put(container + "/" + path, content);
      }

      @Override
      public boolean delete(String container, String path) {
        return blobs.remove(container + "/" + path) != null;
      }

      @Override
      public List<BlobEntry> list(String container, String prefix) {
        return List.of();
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
