package org.shp.document.api;

import static org.assertj.core.api.Assertions.assertThat;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.UUID;
import org.bson.Document;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.shp.document.domain.BlobStore;
import org.shp.events.audit.AuditActions;
import org.shp.events.audit.AuditRecord;
import org.shp.events.audit.InMemoryAuditSink;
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

@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {"shp.auth.authority=https://idp.test/realms/shp", "shp.auth.audience=shp-api"})
@Import({DocumentUploadApiTest.Fakes.class, InternalDocumentApiTest.Fakes.class})
@Testcontainers
class InternalDocumentApiTest {
  @Container @ServiceConnection
  static final MongoDBContainer DB =
      new MongoDBContainer(DockerImageName.parse("mongo:8"))
          .withEnv("GLIBC_TUNABLES", "glibc.pthread.rseq=1")
          .withReplicaSet();

  static final InMemoryAuditSink AUDIT = new InMemoryAuditSink();

  @TestConfiguration
  static class Fakes {
    @Bean
    @Primary
    InMemoryAuditSink internalAudit() {
      return AUDIT;
    }
  }

  @Autowired MongoTemplate mongo;
  @Autowired Environment env;
  @Autowired BlobStore blobs;

  static final String PATIENT = DocumentUploadApiTest.PATIENT;
  static final UUID PATIENT_ID = UUID.fromString(PATIENT);

  @BeforeEach
  void reset() {
    AUDIT.clear();
    mongo.getCollection("document_references").deleteMany(new Document());
    seed("a", true, "available", "2026-01-01T00:00:00Z");
    seed("b", true, "available", "2026-02-01T00:00:00Z");
    seed("c", false, "available", "2026-03-01T00:00:00Z");
    seed("d", true, "scanning", "2026-04-01T00:00:00Z");
    seed("e", false, "quarantined", "2026-05-01T00:00:00Z");
    seed("f", false, "pending-upload", "2026-06-01T00:00:00Z");
  }

  void seed(String id, boolean released, String state, String at) {
    Instant createdAt = Instant.parse(at);
    mongo.insert(
        new Document("_id", id)
            .append("patientId", PATIENT)
            .append("processing", new Document("state", state))
            .append("releasedToPatient", released)
            .append("resource", new Document("description", id))
            .append("search", new Document("type", "test").append("date", Date.from(createdAt)))
            .append("createdAt", Date.from(createdAt))
            .append("blob", new Document("container", "documents").append("path", "test.pdf")),
        "document_references");
  }

  String token(String azp, String role) throws Exception {
    Instant now = Instant.now();
    var claims =
        new JWTClaimsSet.Builder()
            .issuer("https://idp.test/realms/shp")
            .subject("synthetic-service")
            .audience("shp-api")
            .claim("roles", List.of(role))
            .claim("azp", azp)
            .issueTime(Date.from(now.minusSeconds(1)))
            .expirationTime(Date.from(now.plusSeconds(600)))
            .build();
    var jwt = new SignedJWT(new JWSHeader(JWSAlgorithm.HS256), claims);
    jwt.sign(new MACSigner(DocumentUploadApiTest.KEY));
    return jwt.serialize();
  }

  HttpResponse<String> get(String path, String azp, String role) throws Exception {
    var req =
        HttpRequest.newBuilder(
                URI.create("http://localhost:" + env.getProperty("local.server.port") + path))
            .header("Authorization", "Bearer " + token(azp, role))
            .GET()
            .build();
    try (var client = HttpClient.newHttpClient()) {
      return client.send(req, HttpResponse.BodyHandlers.ofString());
    }
  }

  @Test
  void timelineFiltersOrdersAndAudits() throws Exception {
    var full =
        get(
            "/internal/v1/documents?patient=" + PATIENT + "&limit=1000",
            "svc-clinical",
            "internal.document");
    assertThat(full.statusCode()).isEqualTo(200);
    var items = DocumentUploadApiTest.JSON.readTree(full.body()).get("items");
    assertThat(items.size()).isEqualTo(3);
    assertThat(items.get(0).get("id").asString()).isEqualTo("c");
    assertThat(items.get(0).get("title").asString()).isEqualTo("c");
    assertThat(items.get(0).get("category").asString()).isEqualTo("test");
    assertThat(items.get(0).get("uploadedAt").asString()).isEqualTo("2026-03-01T00:00:00Z");
    assertThat(items.get(1).get("id").asString()).isEqualTo("b");
    assertThat(items.get(1).get("title").asString()).isEqualTo("b");
    assertThat(items.get(1).get("category").asString()).isEqualTo("test");
    assertThat(items.get(1).get("uploadedAt").asString()).isEqualTo("2026-02-01T00:00:00Z");
    assertThat(items.get(2).get("id").asString()).isEqualTo("a");
    assertThat(items.get(2).get("title").asString()).isEqualTo("a");
    assertThat(items.get(2).get("category").asString()).isEqualTo("test");
    assertThat(items.get(2).get("uploadedAt").asString()).isEqualTo("2026-01-01T00:00:00Z");
    assertThat(full.body())
        .doesNotContain("\"id\":\"d\"")
        .doesNotContain("\"id\":\"e\"")
        .doesNotContain("\"id\":\"f\"");

    var releasedOnly =
        get(
            "/internal/v1/documents?patient=" + PATIENT + "&limit=1000&releasedOnly=true",
            "svc-clinical",
            "internal.document");
    assertThat(releasedOnly.statusCode()).isEqualTo(200);
    assertThat(DocumentUploadApiTest.JSON.readTree(releasedOnly.body()).get("items").size())
        .isEqualTo(2);
    assertThat(releasedOnly.body()).doesNotContain("\"id\":\"c\"");

    var limited =
        get(
            "/internal/v1/documents?patient=" + PATIENT + "&limit=1",
            "svc-clinical",
            "internal.document");
    assertThat(limited.statusCode()).isEqualTo(200);
    assertThat(limited.body()).contains("\"id\":\"c\"").doesNotContain("\"id\":\"b\"");

    assertThat(
            get("/internal/v1/documents?patient=" + PATIENT, "svc-ai", "internal.document")
                .statusCode())
        .isEqualTo(403);
    assertThat(
            get("/internal/v1/documents?patient=" + PATIENT, "svc-clinical", "wrong").statusCode())
        .isEqualTo(403);

    List<AuditRecord> records = AUDIT.records();
    assertThat(records).hasSize(5);
    assertAudit(records.get(0), AuditActions.SUCCESS, PATIENT_ID, "Document");
    assertAudit(records.get(1), AuditActions.SUCCESS, PATIENT_ID, "Document");
    assertAudit(records.get(2), AuditActions.SUCCESS, PATIENT_ID, "Document");
    assertAudit(records.get(3), AuditActions.DENIED, PATIENT_ID, "Document");
    assertAudit(records.get(4), AuditActions.DENIED, PATIENT_ID, "Document");
  }

  @Test
  void readUrlRejectsClinicalAndUnavailable() throws Exception {
    var allowed = get("/internal/v1/documents/a/read-url", "svc-ai", "internal.document");
    assertThat(allowed.statusCode()).isEqualTo(200);
    var expiry =
        Instant.parse(
            DocumentUploadApiTest.JSON.readTree(allowed.body()).get("expiresAt").asString());
    assertThat(java.time.Duration.between(Instant.now(), expiry).getSeconds()).isBetween(55L, 60L);

    assertThat(
            get("/internal/v1/documents/a/read-url", "svc-clinical", "internal.document")
                .statusCode())
        .isEqualTo(403);

    var conflict = get("/internal/v1/documents/d/read-url", "svc-ai", "internal.document");
    assertThat(conflict.statusCode()).isEqualTo(409);
    assertThat(conflict.headers().firstValue("Content-Type").orElse(""))
        .startsWith("application/problem+json");
    assertThat(DocumentUploadApiTest.JSON.readTree(conflict.body()).get("code").asString())
        .isEqualTo("invalid-state-transition");

    assertThat(
            get("/internal/v1/documents/missing/read-url", "svc-ai", "internal.document")
                .statusCode())
        .isEqualTo(404);

    List<AuditRecord> records = AUDIT.records();
    assertThat(records).hasSize(4);
    assertAudit(records.get(0), AuditActions.SUCCESS, null, "Document/a");
    assertAudit(records.get(1), AuditActions.DENIED, null, "Document/a");
    assertAudit(records.get(2), AuditActions.SUCCESS, null, "Document/d");
    assertAudit(records.get(3), AuditActions.SUCCESS, null, "Document/missing");
  }

  private static void assertAudit(
      AuditRecord record, String expectedOutcome, UUID expectedPatientId, String expectedResource) {
    assertThat(record.outcome()).isEqualTo(expectedOutcome);
    assertThat(record.actor().role()).isEqualTo("system");
    assertThat(record.purposeOfUse()).isEqualTo("HOPERAT");
    assertThat(record.patientId()).isEqualTo(expectedPatientId);
    assertThat(record.resource()).isEqualTo(expectedResource);
  }
}
