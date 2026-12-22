package org.shp.document.api;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.MessageDigest;
import java.util.HexFormat;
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

  @TestConfiguration
  static class Audit {
    @Bean
    @Primary
    InMemoryAuditSink testAuditSink() {
      return AUDIT;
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
    assertThat(AUDIT.records())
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

    // 5. D5 returns same-origin /api/v1/documents/{id}/content
    var d5 =
        sendString(
            HttpRequest.newBuilder(
                    URI.create(baseUrl() + "/api/v1/documents/" + docId + "/download-url"))
                .header("Authorization", "Bearer " + nurseToken)
                .POST(HttpRequest.BodyPublishers.noBody())
                .build());
    assertThat(d5.statusCode()).isEqualTo(200);
    String downloadUrl = DocumentUploadApiTest.JSON.readTree(d5.body()).get("url").asString();
    assertThat(downloadUrl).isEqualTo("/api/v1/documents/" + docId + "/content");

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
    assertThat(AUDIT.records())
        .hasSize(1)
        .extracting(AuditRecord::action, AuditRecord::outcome, AuditRecord::resource)
        .containsExactly(
            org.assertj.core.groups.Tuple.tuple(
                AuditActions.DOWNLOAD_URL, AuditActions.DENIED, "Document/" + docId));

    AUDIT.clear();
    var docNoCare =
        sendString(
            HttpRequest.newBuilder(URI.create(baseUrl() + downloadUrl))
                .header("Authorization", "Bearer " + DocumentUploadApiTest.token("doctor", "doc"))
                .GET()
                .build());
    assertThat(docNoCare.statusCode()).isEqualTo(403);
    assertThat(docNoCare.body()).contains("break-glass-required");
    assertThat(AUDIT.records())
        .hasSize(1)
        .extracting(AuditRecord::action, AuditRecord::outcome, AuditRecord::resource)
        .containsExactly(
            org.assertj.core.groups.Tuple.tuple(
                AuditActions.DOWNLOAD_URL, AuditActions.DENIED, "Document/" + docId));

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
    assertThat(AUDIT.records())
        .hasSize(1)
        .extracting(AuditRecord::action, AuditRecord::outcome, AuditRecord::resource)
        .containsExactly(
            org.assertj.core.groups.Tuple.tuple(
                AuditActions.DOWNLOAD_URL, AuditActions.SUCCESS, "Document/" + docId));

    // Verify Mongo state is available
    Document stored = mongo.findById(docId, Document.class, "document_references");
    assertThat(stored.get("processing", Document.class).getString("state")).isEqualTo("available");
  }
}
