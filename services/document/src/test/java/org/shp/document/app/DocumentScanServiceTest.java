package org.shp.document.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.bson.Document;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.shp.data.mongo.MongoOutbox;
import org.shp.document.config.BlobStoreProperties;
import org.shp.document.domain.BlobStore;
import org.shp.document.domain.MalwareScanner;
import org.shp.document.domain.MalwareScanner.ScanException;
import org.shp.document.domain.MalwareScanner.Verdict;
import org.shp.document.domain.SignedUrl;
import org.shp.events.CloudEvents;
import org.shp.events.EventSchemas;
import org.springframework.data.mongodb.MongoTransactionManager;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.SimpleMongoClientDatabaseFactory;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mongodb.MongoDBContainer;
import org.testcontainers.utility.DockerImageName;

/** DOC-05: what a scan result does to the document, on a real MongoDB (synthetic data). */
@Testcontainers
class DocumentScanServiceTest {
  @Container
  static final MongoDBContainer DB =
      new MongoDBContainer(
              DockerImageName.parse(System.getenv().getOrDefault("SHP_TEST_MONGO_IMAGE", "mongo:8"))
                  .asCompatibleSubstituteFor("mongo"))
          .withEnv("GLIBC_TUNABLES", "glibc.pthread.rseq=1")
          .withReplicaSet();

  static final String ID = "0192f8a4-6c1e-7b2a-9f00-1a2b3c4d5e08";
  static final String PATIENT = "0192f8a4-6c1e-7b2a-9f00-1a2b3c4d5e02";
  static final String ENCOUNTER = "0192f8a4-6c1e-7b2a-9f00-1a2b3c4d5e06";
  static final String PATH = "patients/" + PATIENT + "/" + ID + "/v1/original.pdf";
  static final String RELEASED = "patients/" + PATIENT + "/" + ID + "/v1/released/original.pdf";
  static final byte[] CONTENT = "%PDF-1.7 SYNTHETIC DATA".getBytes(StandardCharsets.UTF_8);
  static final Instant NOW = Instant.parse("2026-12-03T01:30:00Z");

  static MongoClient client;
  static MongoTemplate mongo;
  static TransactionTemplate tx;

  final Map<String, byte[]> blobs = new HashMap<>();
  final SimpleMeterRegistry meters = new SimpleMeterRegistry();
  DocumentScanService service;

  @BeforeAll
  static void connect() {
    client = MongoClients.create(DB.getReplicaSetUrl());
    var factory = new SimpleMongoClientDatabaseFactory(client, "scan");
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
    var props = new BlobStoreProperties(null, null, null);
    service =
        new DocumentScanService(
            mongo,
            tx,
            store(),
            new MongoOutbox(mongo),
            props,
            meters,
            Clock.fixed(NOW, ZoneOffset.UTC),
            Duration.ZERO);
    blobs.put("documents/" + PATH, CONTENT);
    mongo.insert(document("scanning"), UploadService.DOCUMENTS);
  }

  @Test
  void cleanFileBecomesAvailableAndEmitsDocumentUploaded() {
    assertThat(service.scan(ID, content -> Verdict.CLEAN))
        .isEqualTo(DocumentScanService.Result.AVAILABLE);

    Document doc = stored();
    Document processing = doc.get("processing", Document.class);
    assertThat(processing.getString("state")).isEqualTo("available");
    assertThat(processing.getString("scanResult")).isEqualTo("clean");
    assertThat(processing.getDate("scannedAt")).isEqualTo(Date.from(NOW));
    assertThat(doc.get("resource", Document.class).getString("docStatus")).isEqualTo("final");
    assertThat(doc.get("versionId", Number.class).longValue()).isEqualTo(2);
    // The released copy has a path no upload link was ever signed for.
    assertThat(doc.get("blob", Document.class).getString("path")).isEqualTo(RELEASED);
    assertThat(doc.get("blob", Document.class).getString("uploadPath")).isEqualTo(PATH);
    assertThat(blobs).containsOnlyKeys("documents/" + RELEASED);
    assertThat(blobs.get("documents/" + RELEASED)).isEqualTo(CONTENT);

    var events = events();
    assertThat(events).hasSize(1);
    var event = events.getFirst();
    assertThat(event.type()).isEqualTo("shp.document.document-uploaded.v1");
    assertThat(event.subject()).isEqualTo("DocumentReference/" + ID);
    assertThat(EventSchemas.validate(event)).isEmpty();
    assertThat(event.data().get("documentId").asString()).isEqualTo(ID);
    assertThat(event.data().get("version").asInt()).isEqualTo(2);
    assertThat(event.data().get("patientId").asString()).isEqualTo(PATIENT);
    assertThat(event.data().get("encounterId").asString()).isEqualTo(ENCOUNTER);
    assertThat(event.data().get("type").asString()).isEqualTo("11502-2");
  }

  @Test
  void repeatedCleanResultEmitsNoSecondEvent() {
    service.scan(ID, content -> Verdict.CLEAN);

    assertThat(service.scan(ID, content -> Verdict.INFECTED))
        .isEqualTo(DocumentScanService.Result.SKIPPED);
    assertThat(events()).hasSize(1);
    assertThat(blobs).containsOnlyKeys("documents/" + RELEASED);
  }

  @Test
  void anUploadAfterTheCleanVerdictNeverReachesTheReleasedFile() {
    service.scan(ID, content -> Verdict.CLEAN);
    // The write link is still valid and recreates the uploaded object with other bytes.
    blobs.put("documents/" + PATH, "other bytes".getBytes(StandardCharsets.UTF_8));

    assertThat(blobs.get("documents/" + stored().get("blob", Document.class).getString("path")))
        .isEqualTo(CONTENT);

    // A redelivered result removes the leftover and keeps the released file.
    assertThat(service.scan(ID, content -> Verdict.CLEAN))
        .isEqualTo(DocumentScanService.Result.SKIPPED);
    assertThat(blobs).containsOnlyKeys("documents/" + RELEASED);
  }

  @Test
  void theReleasedBytesAreTheScannedBytesEvenIfTheUploadChangesDuringTheScan() {
    service.scan(
        ID,
        content -> {
          blobs.put("documents/" + PATH, "other bytes".getBytes(StandardCharsets.UTF_8));
          return Verdict.CLEAN;
        });

    assertThat(blobs.get("documents/" + RELEASED)).isEqualTo(CONTENT);
  }

  @Test
  void aReleaseThatLosesToAQuarantineLeavesNoCopyBehind() {
    assertThat(
            service.scan(
                ID,
                content -> {
                  mongo.save(document("quarantined"), UploadService.DOCUMENTS);
                  return Verdict.CLEAN;
                }))
        .isEqualTo(DocumentScanService.Result.SKIPPED);

    assertThat(blobs).doesNotContainKey("documents/" + RELEASED);
    assertThat(events()).isEmpty();
  }

  @Test
  void aReleasedCopyFromAnEarlierRunIsRemovedWhenTheFileIsQuarantined() {
    blobs.put("documents/" + RELEASED, CONTENT);

    service.scan(ID, content -> Verdict.INFECTED);

    assertThat(blobs).containsOnlyKeys("quarantine/" + PATH);
  }

  @Test
  void releaseCopyFailureLeavesTheDocumentScanning() {
    blobs.put("readonly", CONTENT);

    assertThatThrownBy(() -> service.scan(ID, content -> Verdict.CLEAN))
        .isInstanceOf(IllegalStateException.class);
    assertThat(stored().get("processing", Document.class).getString("state")).isEqualTo("scanning");
    assertThat(events()).isEmpty();
  }

  @Test
  void infectedFileIsQuarantinedAuditedAndEmitsNoDocumentEvent() {
    assertThat(service.scan(ID, content -> Verdict.INFECTED))
        .isEqualTo(DocumentScanService.Result.QUARANTINED);

    Document doc = stored();
    assertThat(doc.get("processing", Document.class).getString("state")).isEqualTo("quarantined");
    assertThat(doc.get("processing", Document.class).getString("scanResult")).isEqualTo("infected");
    assertThat(doc.get("blob", Document.class).getString("container")).isEqualTo("quarantine");
    assertThat(doc.get("resource", Document.class).getString("docStatus")).isEqualTo("preliminary");
    assertThat(blobs).containsOnlyKeys("quarantine/" + PATH);

    var events = events();
    assertThat(events).extracting(e -> e.type()).containsExactly("shp.audit.recorded.v1");
    assertThat(EventSchemas.validate(events.getFirst())).isEmpty();
    assertThat(events.getFirst().data().get("resource").asString())
        .isEqualTo("DocumentReference/" + ID);
    assertThat(meters.counter("shp.document.scan", "outcome", "infected").count()).isOne();
  }

  @Test
  void leftoverOriginalOfAQuarantinedDocumentIsDeletedOnRedelivery() {
    service.scan(ID, content -> Verdict.INFECTED);
    blobs.put("documents/" + PATH, CONTENT);
    // A concurrent clean run may have stopped after writing its copy.
    blobs.put("documents/" + RELEASED, CONTENT);

    assertThat(service.scan(ID, content -> Verdict.INFECTED))
        .isEqualTo(DocumentScanService.Result.SKIPPED);
    assertThat(blobs).containsOnlyKeys("quarantine/" + PATH);
    assertThat(events()).hasSize(1);
  }

  @Test
  void scanErrorIsRetriedThreeTimesThenKeepsScanning() {
    List<Integer> attempts = new ArrayList<>();
    MalwareScanner broken =
        content -> {
          attempts.add(1);
          throw new ScanException("timeout");
        };

    assertThat(service.scan(ID, broken)).isEqualTo(DocumentScanService.Result.FAILED);

    assertThat(attempts).hasSize(4);
    assertThat(stored().get("processing", Document.class).getString("state")).isEqualTo("scanning");
    assertThat(events()).isEmpty();
    assertThat(blobs).containsOnlyKeys("documents/" + PATH);
    assertThat(meters.counter("shp.document.scan", "outcome", "failed").count()).isOne();
  }

  @Test
  void transientScanErrorRecovers() {
    List<Integer> attempts = new ArrayList<>();
    MalwareScanner flaky =
        content -> {
          attempts.add(1);
          if (attempts.size() < 4) {
            throw new ScanException("timeout");
          }
          return Verdict.CLEAN;
        };

    assertThat(service.scan(ID, flaky)).isEqualTo(DocumentScanService.Result.AVAILABLE);
    assertThat(events()).hasSize(1);
  }

  @Test
  void objectChangedAfterTheUploadCheckIsNotReleased() {
    blobs.put("documents/" + PATH, "%PDF-1.7 other bytes".getBytes(StandardCharsets.UTF_8));

    assertThat(service.scan(ID, content -> Verdict.CLEAN))
        .isEqualTo(DocumentScanService.Result.FAILED);
    assertThat(stored().get("processing", Document.class).getString("state")).isEqualTo("scanning");
    assertThat(events()).isEmpty();
  }

  @Test
  void documentNotWaitingForAScanIsSkipped() {
    mongo.save(document("pending-upload"), UploadService.DOCUMENTS);

    assertThat(service.scan(ID, content -> Verdict.CLEAN))
        .isEqualTo(DocumentScanService.Result.SKIPPED);
    assertThat(service.scan("missing", content -> Verdict.CLEAN))
        .isEqualTo(DocumentScanService.Result.SKIPPED);
    assertThat(events()).isEmpty();
  }

  @Test
  void quarantineCopyFailureLeavesTheDocumentScanning() {
    mongo.save(document("scanning"), UploadService.DOCUMENTS);
    blobs.put("readonly", CONTENT);

    assertThatThrownBy(() -> service.scan(ID, content -> Verdict.INFECTED))
        .isInstanceOf(IllegalStateException.class);
    assertThat(stored().get("processing", Document.class).getString("state")).isEqualTo("scanning");
    assertThat(events()).isEmpty();
  }

  private Document stored() {
    return mongo.findById(ID, Document.class, UploadService.DOCUMENTS);
  }

  private List<org.shp.events.CloudEvent> events() {
    return mongo.findAll(Document.class, "outbox").stream()
        .map(d -> CloudEvents.parse(d.get("payload", Document.class).toJson()))
        // DOC-12: every emitted event matches its schema under contracts/events/.
        .peek(e -> assertThat(org.shp.events.EventSchemas.validate(e)).as(e.type()).isEmpty())
        .toList();
  }

  private static Document document(String state) {
    return new Document("_id", ID)
        .append("versionId", 1L)
        .append("patientId", PATIENT)
        .append(
            "resource",
            new Document("resourceType", "DocumentReference").append("docStatus", "preliminary"))
        .append("processing", new Document("state", state))
        .append(
            "blob",
            new Document("container", "documents")
                .append("path", PATH)
                .append("contentType", "application/pdf")
                .append("size", (long) CONTENT.length)
                .append("sha256", sha256(CONTENT)))
        .append(
            "search",
            new Document("type", "11502-2")
                .append("date", Date.from(NOW))
                .append("encounterId", ENCOUNTER))
        .append("createdBy", "0192f8a4-6c1e-7b2a-9f00-1a2b3c4d5e03");
  }

  private static String sha256(byte[] content) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  private BlobStore store() {
    return new BlobStore() {
      public void put(String c, String p, byte[] d, String t) {
        if (blobs.containsKey("readonly")) {
          throw new IllegalStateException("storage unavailable");
        }
        blobs.put(c + "/" + p, d.clone());
      }

      public byte[] get(String c, String p) {
        byte[] data = blobs.get(c + "/" + p);
        if (data == null) {
          throw new BlobNotFoundException(c, p);
        }
        return data.clone();
      }

      public Optional<BlobInfo> stat(String c, String p) {
        throw new UnsupportedOperationException();
      }

      public boolean delete(String c, String p) {
        return blobs.remove(c + "/" + p) != null;
      }

      public SignedUrl uploadUrl(String c, String p, String contentType) {
        throw new UnsupportedOperationException();
      }

      public SignedUrl downloadUrl(String c, String p, String f, java.time.Duration ttl) {
        throw new UnsupportedOperationException();
      }

      public SignedUrl downloadUrl(String c, String p, String f) {
        throw new UnsupportedOperationException();
      }
    };
  }
}
