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
import org.bson.Document;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.shp.document.domain.BlobStore;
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

  @BeforeEach
  void reset() {
    AUDIT.clear();
    mongo.getCollection("document_references").deleteMany(new Document());
    seed("a", true, "available", "2026-01-01T00:00:00Z");
    seed("b", true, "available", "2026-02-01T00:00:00Z");
    seed("c", false, "available", "2026-03-01T00:00:00Z");
    seed("d", true, "scanning", "2026-04-01T00:00:00Z");
  }

  void seed(String id, boolean released, String state, String at) {
    mongo.insert(
        new Document("_id", id)
            .append("patientId", "patient-1")
            .append("processing", new Document("state", state))
            .append("releasedToPatient", released)
            .append("resource", new Document("description", id))
            .append("search", new Document("type", "test"))
            .append("createdAt", Date.from(Instant.parse(at)))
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
    var r =
        get(
            "/internal/v1/documents?patient=patient-1&limit=1",
            "svc-clinical",
            "internal.document");
    assertThat(r.statusCode()).isEqualTo(200);
    assertThat(r.body()).contains("\"id\":\"b\"").doesNotContain("\"id\":\"a\"");
    assertThat(
            get("/internal/v1/documents?patient=patient-1", "svc-ai", "internal.document")
                .statusCode())
        .isEqualTo(403);
    assertThat(
            get("/internal/v1/documents?patient=patient-1", "svc-clinical", "wrong").statusCode())
        .isEqualTo(403);
    assertThat(AUDIT.records()).hasSize(3);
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
    assertThat(get("/internal/v1/documents/d/read-url", "svc-ai", "internal.document").statusCode())
        .isEqualTo(409);
    assertThat(
            get("/internal/v1/documents/missing/read-url", "svc-ai", "internal.document")
                .statusCode())
        .isEqualTo(404);
    assertThat(AUDIT.records()).hasSize(4);
  }
}
