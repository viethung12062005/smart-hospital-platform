package org.shp.document.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.bson.Document;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.shp.document.app.DocumentScanService;
import org.shp.document.domain.MalwareScanner;
import org.shp.events.audit.AuditActions;
import org.shp.events.audit.AuditRecord;
import org.shp.events.audit.InMemoryAuditSink;
import org.shp.web.auth.IdentityLink;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.core.env.Environment;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mongodb.MongoDBContainer;
import org.testcontainers.utility.DockerImageName;
import tools.jackson.databind.JsonNode;

/** End-to-end tests for OCI same-origin proxy upload and download streaming endpoints. */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {
      "shp.auth.authority=https://idp.test/realms/shp",
      "shp.auth.audience=shp-api",
      "shp.blob.same-origin-proxy=true"
    })
@Import({DocumentUploadApiTest.Fakes.class, SameOriginDocumentProxyApiTest.Audit.class})
@Testcontainers
class SameOriginDocumentProxyApiTest {
  static final InMemoryAuditSink AUDIT = new InMemoryAuditSink();
  static final AtomicReference<Instant> NOW = new AtomicReference<>(Instant.now());

  static final class MutableClock extends Clock {
    @Override
    public ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
      return this;
    }

    @Override
    public Instant instant() {
      return NOW.get();
    }
  }

  @TestConfiguration
  static class Audit {
    @Bean
    @Primary
    InMemoryAuditSink testAuditSink() {
      return AUDIT;
    }

    @Bean
    @Primary
    Clock testClock() {
      return new MutableClock();
    }
  }

  @Container @ServiceConnection
  static final MongoDBContainer DB =
      new MongoDBContainer(
              DockerImageName.parse(System.getenv().getOrDefault("SHP_TEST_MONGO_IMAGE", "mongo:8"))
                  .asCompatibleSubstituteFor("mongo"))
          .withEnv("GLIBC_TUNABLES", "glibc.pthread.rseq=1")
          .withReplicaSet();

  private static final byte[] SAMPLE_PDF = "%PDF-1.4\nsynthetic oci document\n%%EOF\n".getBytes();

  @Autowired Environment env;
  @Autowired MongoTemplate mongo;
  @Autowired DocumentScanService scanner;

  @BeforeEach
  void reset() {
    NOW.set(Instant.now());
    AUDIT.clear();
    DocumentUploadApiTest.BLOBS.clear();
    DocumentUploadApiTest.LINKS.clear();
    DocumentUploadApiTest.CARE.clear();
    DocumentUploadApiTest.LINKS.put(
        "doc", new IdentityLink("Practitioner", DocumentUploadApiTest.DOCTOR, false));
    DocumentUploadApiTest.LINKS.put(
        "nurse-1", new IdentityLink("Practitioner", DocumentUploadApiTest.NURSE, false));
    DocumentUploadApiTest.LINKS.put(
        "nurse-2", new IdentityLink("Practitioner", "0192f8a4-6c1e-7b2a-9f00-1a2b3c4d5e99", false));
    DocumentUploadApiTest.LINKS.put(
        "pat-a", new IdentityLink("Patient", DocumentUploadApiTest.PATIENT, false));
    mongo.dropCollection("document_references");
    mongo.dropCollection("upload_sessions");
    mongo.dropCollection("idempotency_keys");
    mongo.dropCollection("outbox");
  }

  private String baseUrl() {
    return "http://localhost:" + env.getProperty("local.server.port");
  }

  private HttpResponse<String> sendString(HttpRequest req) throws Exception {
    try (var c = HttpClient.newHttpClient()) {
      return c.send(req, HttpResponse.BodyHandlers.ofString());
    }
  }

  private HttpResponse<byte[]> sendBytes(HttpRequest req) throws Exception {
    try (var c = HttpClient.newHttpClient()) {
      return c.send(req, HttpResponse.BodyHandlers.ofByteArray());
    }
  }

  @Test
  void sameOriginUploadCompleteScanAndDownloadStreamEndToEnd() throws Exception {
    String sha256 =
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(SAMPLE_PDF));
    String startBody =
        "{\"patientId\":\""
            + DocumentUploadApiTest.PATIENT
            + "\",\"type\":\"11502-2\",\"title\":\"Lab PDF\",\"fileName\":\"lab.pdf\","
            + "\"contentType\":\"application/pdf\",\"size\":"
            + SAMPLE_PDF.length
            + ",\"sha256\":\""
            + sha256
            + "\"}";

    String nurseToken = DocumentUploadApiTest.token("nurse", "nurse-1");

    // 1. D1 returns same-origin upload.url without x-ms-blob-type
    var d1 =
        sendString(
            HttpRequest.newBuilder(URI.create(baseUrl() + "/api/v1/documents/uploads"))
                .header("Authorization", "Bearer " + nurseToken)
                .header("Content-Type", "application/json")
                .header("Idempotency-Key", "proxy-key-001")
                .POST(HttpRequest.BodyPublishers.ofString(startBody))
                .build());
    assertThat(d1.statusCode()).isEqualTo(201);
    JsonNode d1Json = DocumentUploadApiTest.JSON.readTree(d1.body());
    String docId = d1Json.get("documentId").asString();
    String uploadId = d1Json.get("uploadId").asString();
    String uploadUrl = d1Json.get("upload").get("url").asString();
    assertThat(uploadUrl).isEqualTo("/api/v1/documents/" + docId + "/upload-content");
    assertThat(d1Json.get("upload").get("headers").has("x-ms-blob-type")).isFalse();
    assertThat(d1Json.get("upload").get("headers").get("Content-Type").asString())
        .isEqualTo("application/pdf");

    // 2. Non-creator nurse is refused on upload-content (403), wrong content-type is 415, oversize
    // is 413
    var wrongUploader =
        sendString(
            HttpRequest.newBuilder(URI.create(baseUrl() + uploadUrl))
                .header(
                    "Authorization", "Bearer " + DocumentUploadApiTest.token("nurse", "nurse-2"))
                .header("Content-Type", "application/pdf")
                .PUT(HttpRequest.BodyPublishers.ofByteArray(SAMPLE_PDF))
                .build());
    assertThat(wrongUploader.statusCode()).isEqualTo(403);

    var wrongType =
        sendString(
            HttpRequest.newBuilder(URI.create(baseUrl() + uploadUrl))
                .header("Authorization", "Bearer " + nurseToken)
                .header("Content-Type", "image/png")
                .PUT(HttpRequest.BodyPublishers.ofByteArray(SAMPLE_PDF))
                .build());
    assertThat(wrongType.statusCode()).isEqualTo(415);

    byte[] tooBig = new byte[SAMPLE_PDF.length + 5];
    var wrongSize =
        sendString(
            HttpRequest.newBuilder(URI.create(baseUrl() + uploadUrl))
                .header("Authorization", "Bearer " + nurseToken)
                .header("Content-Type", "application/pdf")
                .PUT(HttpRequest.BodyPublishers.ofByteArray(tooBig))
                .build());
    assertThat(wrongSize.statusCode()).isEqualTo(413);

    // 3. Creator streams raw bytes via same-origin PUT /upload-content (no If-Match header needed)
    AUDIT.clear();
    var putResp =
        sendString(
            HttpRequest.newBuilder(URI.create(baseUrl() + uploadUrl))
                .header("Authorization", "Bearer " + nurseToken)
                .header("Content-Type", "application/pdf")
                .PUT(HttpRequest.BodyPublishers.ofByteArray(SAMPLE_PDF))
                .build());
    assertThat(putResp.statusCode()).isEqualTo(200);
    assertThat(auditRecords())
        .hasSize(1)
        .extracting(AuditRecord::action, AuditRecord::outcome, AuditRecord::resource)
        .containsExactly(
            org.assertj.core.groups.Tuple.tuple(
                AuditActions.CREATE, AuditActions.SUCCESS, "Document/" + docId));

    // 4. D2 completes upload -> scanning -> clean scan -> available
    var d2 =
        sendString(
            HttpRequest.newBuilder(
                    URI.create(baseUrl() + "/api/v1/documents/uploads/" + uploadId + "/complete"))
                .header("Authorization", "Bearer " + nurseToken)
                .POST(HttpRequest.BodyPublishers.noBody())
                .build());
    assertThat(d2.statusCode()).isEqualTo(202);
    assertThat(scanner.scan(docId, bytes -> MalwareScanner.Verdict.CLEAN))
        .isEqualTo(DocumentScanService.Result.AVAILABLE);

    // 5. D5 returns signed same-origin /api/v1/documents/{id}/content?exp=...&sig=...
    var d5 =
        sendString(
            HttpRequest.newBuilder(
                    URI.create(baseUrl() + "/api/v1/documents/" + docId + "/download-url"))
                .header("Authorization", "Bearer " + nurseToken)
                .POST(HttpRequest.BodyPublishers.noBody())
                .build());
    assertThat(d5.statusCode()).isEqualTo(200);
    String downloadUrl = DocumentUploadApiTest.JSON.readTree(d5.body()).get("url").asString();
    assertThat(downloadUrl)
        .startsWith("/api/v1/documents/" + docId + "/content?exp=")
        .contains("&sig=");

    // 6. Unreleased document: patient gets 404 on /content, doctor without care gets 403
    // break-glass-required
    AUDIT.clear();
    var patDenied =
        sendString(
            HttpRequest.newBuilder(URI.create(baseUrl() + downloadUrl))
                .header(
                    "Authorization", "Bearer " + DocumentUploadApiTest.token("patient", "pat-a"))
                .GET()
                .build());
    assertThat(patDenied.statusCode()).isEqualTo(404);
    assertThat(auditRecords())
        .hasSize(1)
        .extracting(AuditRecord::action, AuditRecord::outcome, AuditRecord::resource)
        .containsExactly(
            org.assertj.core.groups.Tuple.tuple(
                AuditActions.DOWNLOAD_URL, AuditActions.DENIED, "Document/" + docId + "?exp&sig"));

    AUDIT.clear();
    var docNoCare =
        sendString(
            HttpRequest.newBuilder(URI.create(baseUrl() + downloadUrl))
                .header("Authorization", "Bearer " + DocumentUploadApiTest.token("doctor", "doc"))
                .GET()
                .build());
    assertThat(docNoCare.statusCode()).isEqualTo(403);
    assertThat(docNoCare.body()).contains("break-glass-required");
    assertThat(auditRecords())
        .hasSize(1)
        .extracting(AuditRecord::action, AuditRecord::outcome, AuditRecord::resource)
        .containsExactly(
            org.assertj.core.groups.Tuple.tuple(
                AuditActions.DOWNLOAD_URL, AuditActions.DENIED, "Document/" + docId + "?exp&sig"));

    // 7. Authorized nurse streams exact bytes with Cache-Control: no-store and emits exactly one
    // audit event (no duplicate on Spring async streaming dispatch)
    AUDIT.clear();
    var streamed =
        sendBytes(
            HttpRequest.newBuilder(URI.create(baseUrl() + downloadUrl))
                .header("Authorization", "Bearer " + nurseToken)
                .GET()
                .build());
    assertThat(streamed.statusCode()).isEqualTo(200);
    assertThat(streamed.headers().firstValue("Cache-Control")).contains("no-store");
    assertThat(streamed.headers().firstValue("Content-Type")).contains("application/pdf");
    assertThat(streamed.body()).isEqualTo(SAMPLE_PDF);
    assertThat(auditRecords())
        .hasSize(1)
        .extracting(AuditRecord::action, AuditRecord::outcome, AuditRecord::resource)
        .containsExactly(
            org.assertj.core.groups.Tuple.tuple(
                AuditActions.DOWNLOAD_URL, AuditActions.SUCCESS, "Document/" + docId + "?exp&sig"));

    // Verify Mongo state is available
    Document stored = mongo.findById(docId, Document.class, "document_references");
    assertThat(stored.get("processing", Document.class).getString("state")).isEqualTo("available");
  }

  /**
   * The client can read the last byte before the server writes the audit record, so wait for it.
   */
  private static List<AuditRecord> auditRecords() {
    await().atMost(Duration.ofSeconds(5)).until(() -> !AUDIT.records().isEmpty());
    return AUDIT.records();
  }

  private record Uploaded(String documentId, String uploadId, String uploadUrl) {}

  /** D1, same-origin upload, D2 and a clean scan, all by nurse-1. */
  private Uploaded uploadAvailableDocument(String idempotencyKey) throws Exception {
    String sha256 =
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(SAMPLE_PDF));
    String startBody =
        "{\"patientId\":\""
            + DocumentUploadApiTest.PATIENT
            + "\",\"type\":\"11502-2\",\"title\":\"Lab PDF\",\"fileName\":\"lab.pdf\","
            + "\"contentType\":\"application/pdf\",\"size\":"
            + SAMPLE_PDF.length
            + ",\"sha256\":\""
            + sha256
            + "\"}";
    String nurse1Token = DocumentUploadApiTest.token("nurse", "nurse-1");

    var d1 =
        sendString(
            HttpRequest.newBuilder(URI.create(baseUrl() + "/api/v1/documents/uploads"))
                .header("Authorization", "Bearer " + nurse1Token)
                .header("Content-Type", "application/json")
                .header("Idempotency-Key", idempotencyKey)
                .POST(HttpRequest.BodyPublishers.ofString(startBody))
                .build());
    assertThat(d1.statusCode()).isEqualTo(201);
    JsonNode d1Json = DocumentUploadApiTest.JSON.readTree(d1.body());
    String docId = d1Json.get("documentId").asString();
    String uploadId = d1Json.get("uploadId").asString();
    String uploadUrl = d1Json.get("upload").get("url").asString();

    assertThat(
            sendString(
                    HttpRequest.newBuilder(URI.create(baseUrl() + uploadUrl))
                        .header("Authorization", "Bearer " + nurse1Token)
                        .header("Content-Type", "application/pdf")
                        .PUT(HttpRequest.BodyPublishers.ofByteArray(SAMPLE_PDF))
                        .build())
                .statusCode())
        .isEqualTo(200);
    assertThat(
            sendString(
                    HttpRequest.newBuilder(
                            URI.create(
                                baseUrl() + "/api/v1/documents/uploads/" + uploadId + "/complete"))
                        .header("Authorization", "Bearer " + nurse1Token)
                        .POST(HttpRequest.BodyPublishers.noBody())
                        .build())
                .statusCode())
        .isEqualTo(202);
    assertThat(scanner.scan(docId, bytes -> MalwareScanner.Verdict.CLEAN))
        .isEqualTo(DocumentScanService.Result.AVAILABLE);
    return new Uploaded(docId, uploadId, uploadUrl);
  }

  /** TC-AC-SEC18 (Document part): admin and DPO are refused on every Document endpoint. */
  @Test
  void adminAndDpoAreRefusedOnEveryDocumentEndpointWithAnAudit() throws Exception {
    Uploaded doc = uploadAvailableDocument("proxy-admin-dpo-001");
    String id = doc.documentId();
    String startBody =
        "{\"patientId\":\""
            + DocumentUploadApiTest.PATIENT
            + "\",\"type\":\"11502-2\",\"title\":\"Lab PDF\",\"fileName\":\"lab.pdf\","
            + "\"contentType\":\"application/pdf\",\"size\":"
            + SAMPLE_PDF.length
            + ",\"sha256\":\""
            + "0".repeat(64)
            + "\"}";

    for (String role : new String[] {"admin", "dpo"}) {
      String subject = role + "-sec18";
      DocumentUploadApiTest.LINKS.put(
          subject, new IdentityLink("Practitioner", java.util.UUID.randomUUID().toString(), false));
      String bearer = DocumentUploadApiTest.token(role, subject);
      var requests = new java.util.LinkedHashMap<String, HttpRequest.Builder>();
      requests.put(
          "upload",
          request("/api/v1/documents/uploads")
              .header("Content-Type", "application/json")
              .header("Idempotency-Key", role + "-sec18-key")
              .POST(HttpRequest.BodyPublishers.ofString(startBody)));
      requests.put(
          "upload-content",
          request(doc.uploadUrl())
              .header("Content-Type", "application/pdf")
              .PUT(HttpRequest.BodyPublishers.ofByteArray(SAMPLE_PDF)));
      requests.put(
          "complete",
          request("/api/v1/documents/uploads/" + doc.uploadId() + "/complete")
              .POST(HttpRequest.BodyPublishers.noBody()));
      requests.put("read", request("/fhir/DocumentReference/" + id).GET());
      requests.put(
          "search",
          request("/fhir/DocumentReference?patient=" + DocumentUploadApiTest.PATIENT).GET());
      requests.put(
          "download-url",
          request("/api/v1/documents/" + id + "/download-url")
              .POST(HttpRequest.BodyPublishers.noBody()));
      requests.put("content", request("/api/v1/documents/" + id + "/content").GET());
      requests.put(
          "release",
          request("/api/v1/documents/" + id + "/release")
              .POST(HttpRequest.BodyPublishers.noBody()));
      requests.put(
          "update",
          request("/fhir/DocumentReference/" + id)
              .header("Content-Type", "application/fhir+json")
              .header("If-Match", "W/\"1\"")
              .PUT(
                  HttpRequest.BodyPublishers.ofString(
                      "{\"resourceType\":\"DocumentReference\",\"status\":\"entered-in-error\"}")));

      for (var entry : requests.entrySet()) {
        String what = role + " " + entry.getKey();
        AUDIT.clear();
        var res = sendString(entry.getValue().header("Authorization", "Bearer " + bearer).build());
        // A refused read by id is 404 so that the document is not revealed (10 §D3, 07 §4).
        int refused = entry.getKey().equals("read") ? 404 : 403;
        assertThat(res.statusCode()).as(what + " " + res.body()).isEqualTo(refused);
        assertThat(auditRecords())
            .as(what)
            .extracting(AuditRecord::outcome)
            .containsExactly(AuditActions.DENIED);
        assertThat(AUDIT.records().get(0).resource()).as(what).startsWith("Document");
      }
    }
  }

  private HttpRequest.Builder request(String path) {
    return HttpRequest.newBuilder(URI.create(baseUrl() + path));
  }

  @Test
  void sameOriginContentLinkEnforcesFiveMinuteExpirySignatureAndUserBinding() throws Exception {
    // Prepare an available, released document so both nurse and patient have Document/download.
    String docId = uploadAvailableDocument("proxy-expiry-001").documentId();
    String otherDocId = uploadAvailableDocument("proxy-expiry-002").documentId();
    assertThat(otherDocId).isNotEqualTo(docId);
    String nurse1Token = DocumentUploadApiTest.token("nurse", "nurse-1");
    String nurse2Token = DocumentUploadApiTest.token("nurse", "nurse-2");
    String patientToken = DocumentUploadApiTest.token("patient", "pat-a");

    // Release document to patient so patient can also request a download link (AC-05.3).
    DocumentUploadApiTest.CARE.add(
        DocumentUploadApiTest.DOCTOR + "|" + DocumentUploadApiTest.PATIENT);
    assertThat(
            sendString(
                    HttpRequest.newBuilder(
                            URI.create(baseUrl() + "/api/v1/documents/" + docId + "/release"))
                        .header(
                            "Authorization",
                            "Bearer " + DocumentUploadApiTest.token("doctor", "doc"))
                        .POST(HttpRequest.BodyPublishers.noBody())
                        .build())
                .statusCode())
        .isEqualTo(200);

    Instant issuedAt = NOW.get();
    var patD5 =
        sendString(
            HttpRequest.newBuilder(
                    URI.create(baseUrl() + "/api/v1/documents/" + docId + "/download-url"))
                .header("Authorization", "Bearer " + patientToken)
                .POST(HttpRequest.BodyPublishers.noBody())
                .build());
    assertThat(patD5.statusCode()).isEqualTo(200);
    String patUrl = DocumentUploadApiTest.JSON.readTree(patD5.body()).get("url").asString();

    var nurseD5 =
        sendString(
            HttpRequest.newBuilder(
                    URI.create(baseUrl() + "/api/v1/documents/" + docId + "/download-url"))
                .header("Authorization", "Bearer " + nurse1Token)
                .POST(HttpRequest.BodyPublishers.noBody())
                .build());
    assertThat(nurseD5.statusCode()).isEqualTo(200);
    String nurseUrl = DocumentUploadApiTest.JSON.readTree(nurseD5.body()).get("url").asString();

    // Unauthenticated request is still 401.
    assertThat(
            sendString(HttpRequest.newBuilder(URI.create(baseUrl() + patUrl)).GET().build())
                .statusCode())
        .isEqualTo(401);

    // Valid just before 5 minutes (4m59s): 200 + SUCCESS audit.
    NOW.set(issuedAt.plus(Duration.ofMinutes(5)).minusSeconds(1));
    AUDIT.clear();
    var beforeExpiry =
        sendBytes(
            HttpRequest.newBuilder(URI.create(baseUrl() + patUrl))
                .header("Authorization", "Bearer " + patientToken)
                .GET()
                .build());
    assertThat(beforeExpiry.statusCode()).isEqualTo(200);
    assertThat(beforeExpiry.body()).isEqualTo(SAMPLE_PDF);
    assertThat(auditRecords())
        .hasSize(1)
        .extracting(AuditRecord::action, AuditRecord::outcome, AuditRecord::resource)
        .containsExactly(
            org.assertj.core.groups.Tuple.tuple(
                AuditActions.DOWNLOAD_URL, AuditActions.SUCCESS, "Document/" + docId + "?exp&sig"));

    // Another authorized user (nurse-2) cannot use nurse-1's link: 403 + ERROR audit.
    AUDIT.clear();
    var otherUser =
        sendString(
            HttpRequest.newBuilder(URI.create(baseUrl() + nurseUrl))
                .header("Authorization", "Bearer " + nurse2Token)
                .GET()
                .build());
    assertThat(otherUser.statusCode()).isEqualTo(403);
    assertThat(auditRecords())
        .hasSize(1)
        .extracting(AuditRecord::action, AuditRecord::outcome, AuditRecord::resource)
        .containsExactly(
            org.assertj.core.groups.Tuple.tuple(
                AuditActions.DOWNLOAD_URL, AuditActions.ERROR, "Document/" + docId + "?exp&sig"));

    // nurse-1 may download the second document too, but not with the first document's signature.
    AUDIT.clear();
    var otherDocument =
        sendString(
            HttpRequest.newBuilder(URI.create(baseUrl() + nurseUrl.replace(docId, otherDocId)))
                .header("Authorization", "Bearer " + nurse1Token)
                .GET()
                .build());
    assertThat(otherDocument.statusCode()).isEqualTo(403);
    assertThat(auditRecords())
        .hasSize(1)
        .extracting(AuditRecord::action, AuditRecord::outcome, AuditRecord::resource)
        .containsExactly(
            org.assertj.core.groups.Tuple.tuple(
                AuditActions.DOWNLOAD_URL,
                AuditActions.ERROR,
                "Document/" + otherDocId + "?exp&sig"));

    // Tampered expiry (extending exp by 1 hour) is refused: 403 + ERROR audit.
    String tamperedUrl =
        patUrl.replaceFirst("exp=\\d+", "exp=" + issuedAt.plus(Duration.ofHours(1)).toEpochMilli());
    AUDIT.clear();
    var tampered =
        sendString(
            HttpRequest.newBuilder(URI.create(baseUrl() + tamperedUrl))
                .header("Authorization", "Bearer " + patientToken)
                .GET()
                .build());
    assertThat(tampered.statusCode()).isEqualTo(403);
    assertThat(auditRecords())
        .hasSize(1)
        .extracting(AuditRecord::action, AuditRecord::outcome, AuditRecord::resource)
        .containsExactly(
            org.assertj.core.groups.Tuple.tuple(
                AuditActions.DOWNLOAD_URL, AuditActions.ERROR, "Document/" + docId + "?exp&sig"));

    // Unsigned /content request is refused: 403 + ERROR audit.
    AUDIT.clear();
    var unsigned =
        sendString(
            HttpRequest.newBuilder(
                    URI.create(baseUrl() + "/api/v1/documents/" + docId + "/content"))
                .header("Authorization", "Bearer " + patientToken)
                .GET()
                .build());
    assertThat(unsigned.statusCode()).isEqualTo(403);
    assertThat(auditRecords())
        .hasSize(1)
        .extracting(AuditRecord::action, AuditRecord::outcome, AuditRecord::resource)
        .containsExactly(
            org.assertj.core.groups.Tuple.tuple(
                AuditActions.DOWNLOAD_URL, AuditActions.ERROR, "Document/" + docId));

    // At exactly 5 minutes the link is already expired.
    NOW.set(issuedAt.plus(Duration.ofMinutes(5)));
    assertThat(
            sendString(
                    HttpRequest.newBuilder(URI.create(baseUrl() + patUrl))
                        .header("Authorization", "Bearer " + patientToken)
                        .GET()
                        .build())
                .statusCode())
        .isEqualTo(403);

    // After 5 minutes (+5m01s): 403 (not 404) for patient + ERROR audit.
    NOW.set(issuedAt.plus(Duration.ofMinutes(5)).plusSeconds(1));
    AUDIT.clear();
    var afterExpiry =
        sendString(
            HttpRequest.newBuilder(URI.create(baseUrl() + patUrl))
                .header("Authorization", "Bearer " + patientToken)
                .GET()
                .build());
    assertThat(afterExpiry.statusCode()).isEqualTo(403);
    assertThat(auditRecords())
        .hasSize(1)
        .extracting(AuditRecord::action, AuditRecord::outcome, AuditRecord::resource)
        .containsExactly(
            org.assertj.core.groups.Tuple.tuple(
                AuditActions.DOWNLOAD_URL, AuditActions.ERROR, "Document/" + docId + "?exp&sig"));
  }
}
