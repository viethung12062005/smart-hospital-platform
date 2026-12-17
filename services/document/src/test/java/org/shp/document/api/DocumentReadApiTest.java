package org.shp.document.api;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Map;
import org.bson.Document;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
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

/** D3/D4 through the real controller, authorization matrix and MongoDB (synthetic identities). */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {"shp.auth.authority=https://idp.test/realms/shp", "shp.auth.audience=shp-api"})
@Import({DocumentUploadApiTest.Fakes.class, DocumentReadApiTest.Audit.class})
@Testcontainers
class DocumentReadApiTest {
  @Container @ServiceConnection
  static final MongoDBContainer DB =
      new MongoDBContainer(
              DockerImageName.parse(System.getenv().getOrDefault("SHP_TEST_MONGO_IMAGE", "mongo:8"))
                  .asCompatibleSubstituteFor("mongo"))
          .withEnv("GLIBC_TUNABLES", "glibc.pthread.rseq=1")
          .withReplicaSet();

  static final InMemoryAuditSink AUDIT = new InMemoryAuditSink();

  @TestConfiguration
  static class Audit {
    @Bean
    @Primary
    InMemoryAuditSink testAuditSink() {
      return AUDIT;
    }
  }

  static final String PATIENT_A = DocumentUploadApiTest.PATIENT;
  static final String PATIENT_B = "0192f8a4-6c1e-7b2a-9f00-1a2b3c4d5e03";
  static final String ENCOUNTER = "0192f8a4-6c1e-7b2a-9f00-1a2b3c4d5e21";

  static final String RELEASED_A = "0192f8a4-6c1e-7b2a-9f00-000000000001";
  static final String UNRELEASED_A = "0192f8a4-6c1e-7b2a-9f00-000000000002";
  static final String RELEASED_B = "0192f8a4-6c1e-7b2a-9f00-000000000003";
  static final String PENDING_A = "0192f8a4-6c1e-7b2a-9f00-000000000004";

  @Autowired Environment env;
  @Autowired MongoTemplate mongo;

  @BeforeEach
  void reset() {
    AUDIT.clear();
    DocumentUploadApiTest.LINKS.clear();
    DocumentUploadApiTest.CARE.clear();
    DocumentUploadApiTest.LINKS.put(
        "doc", new IdentityLink("Practitioner", DocumentUploadApiTest.DOCTOR, false));
    DocumentUploadApiTest.LINKS.put(
        "nurse-1", new IdentityLink("Practitioner", DocumentUploadApiTest.NURSE, false));
    DocumentUploadApiTest.LINKS.put("pat-a", new IdentityLink("Patient", PATIENT_A, false));
    DocumentUploadApiTest.LINKS.put("pat-b", new IdentityLink("Patient", PATIENT_B, false));
    mongo.getCollection("document_references").deleteMany(new Document());
    seed(RELEASED_A, PATIENT_A, "available", true, "11502-2", "2026-12-01T03:00:00Z");
    seed(UNRELEASED_A, PATIENT_A, "available", false, "18842-5", "2026-12-02T03:00:00Z");
    seed(RELEASED_B, PATIENT_B, "available", true, "11502-2", "2026-12-03T03:00:00Z");
    seed(PENDING_A, PATIENT_A, "pending-upload", false, "11502-2", "2026-12-04T03:00:00Z");
  }

  private void seed(
      String id, String patient, String state, boolean released, String type, String date) {
    Date at = Date.from(Instant.parse(date));
    Document resource =
        new Document("resourceType", "DocumentReference")
            .append("id", id)
            .append("status", "current")
            .append("docStatus", "available".equals(state) ? "final" : "preliminary")
            .append(
                "type",
                new Document(
                    "coding",
                    List.of(new Document("system", "http://loinc.org").append("code", type))))
            .append("subject", new Document("reference", "Patient/" + patient))
            .append("description", "Synthetic result");
    mongo.insert(
        new Document("_id", id)
            .append("versionId", 1L)
            .append("lastUpdated", at)
            .append("patientId", patient)
            .append("resource", resource)
            .append("processing", new Document("state", state))
            .append(
                "blob",
                new Document("container", "documents")
                    .append("path", "patients/" + patient + "/" + id + "/v1/original.pdf")
                    .append("contentType", "application/pdf")
                    .append("size", 482113L)
                    .append("sha256", DocumentUploadApiTest.HASH)
                    .append("sha1", "2jmj7l5rSw0yVb/vlWAYkK/YBwk="))
            .append("releasedToPatient", released)
            .append(
                "search",
                new Document("type", type)
                    .append("date", at)
                    .append("authorId", "doc")
                    .append("encounterId", ENCOUNTER))
            .append("createdBy", "doc")
            .append("createdAt", at),
        "document_references");
  }

  private HttpResponse<String> get(String role, String subject, String path) throws Exception {
    var request =
        HttpRequest.newBuilder(
                URI.create("http://localhost:" + env.getProperty("local.server.port") + path))
            .header("Authorization", "Bearer " + DocumentUploadApiTest.token(role, subject))
            .GET()
            .build();
    try (var client = HttpClient.newHttpClient()) {
      return client.send(request, HttpResponse.BodyHandlers.ofString());
    }
  }

  private static JsonNode json(HttpResponse<String> r) {
    return DocumentUploadApiTest.JSON.readTree(r.body());
  }

  private static List<String> ids(HttpResponse<String> r) {
    List<String> out = new ArrayList<>();
    var entries = json(r).get("entry");
    if (entries != null) {
      entries.forEach(e -> out.add(e.get("resource").get("id").asString()));
    }
    return out;
  }

  private static void assertNoUrlOfTheFile(String body) {
    assertThat(body)
        .doesNotContain("\"url\":\"https://blob")
        .doesNotContain("blob.core")
        .doesNotContain("original.pdf")
        .doesNotContain("?sig=");
  }

  @Test
  @DisplayName("TC-AC-05.3: a document not released to the patient is 404, with a denied audit")
  void patientCannotSeeAnUnreleasedDocument() throws Exception {
    var r = get("patient", "pat-a", "/fhir/DocumentReference/" + UNRELEASED_A);
    assertThat(r.statusCode()).isEqualTo(404);
    assertThat(AUDIT.records())
        .extracting(AuditRecord::action, AuditRecord::outcome)
        .containsExactly(org.assertj.core.groups.Tuple.tuple("read", "denied"));
  }

  @Test
  @DisplayName("TC-AC-05.3-download-document: patient A cannot read patient B's document")
  void patientCannotSeeAnotherPatientsDocument() throws Exception {
    var r = get("patient", "pat-a", "/fhir/DocumentReference/" + RELEASED_B);
    assertThat(r.statusCode()).isEqualTo(404);
  }

  @Test
  void patientReadsOwnReleasedMetadataWithoutADownloadUrl() throws Exception {
    var r = get("patient", "pat-a", "/fhir/DocumentReference/" + RELEASED_A);
    assertThat(r.statusCode()).isEqualTo(200);
    var attachment = json(r).get("content").get(0).get("attachment");
    assertThat(attachment.get("contentType").asString()).isEqualTo("application/pdf");
    assertThat(attachment.get("size").asInt()).isEqualTo(482113);
    assertThat(attachment.get("hash").asString()).isEqualTo("2jmj7l5rSw0yVb/vlWAYkK/YBwk=");
    assertThat(attachment.get("title").asString()).isEqualTo("Synthetic result");
    assertThat(attachment.get("url")).isNull();
    assertNoUrlOfTheFile(r.body());
  }

  @Test
  void anUnknownIdIs404() throws Exception {
    assertThat(
            get("nurse", "nurse-1", "/fhir/DocumentReference/0192f8a4-0000-7000-8000-000000000000")
                .statusCode())
        .isEqualTo(404);
  }

  @Test
  void staffReadNeedsCareForADoctorButNotForANurse() throws Exception {
    String path = "/fhir/DocumentReference/" + UNRELEASED_A;
    var refused = get("doctor", "doc", path);
    assertThat(refused.statusCode()).isEqualTo(403);
    assertThat(json(refused).toString()).contains("break-glass-required");
    assertThat(AUDIT.records()).extracting(AuditRecord::outcome).containsExactly("denied");
    DocumentUploadApiTest.CARE.add(DocumentUploadApiTest.DOCTOR + "|" + PATIENT_A);
    assertThat(get("doctor", "doc", path).statusCode()).isEqualTo(200);
    assertThat(get("nurse", "nurse-1", path).statusCode()).isEqualTo(200);
  }

  @Test
  void aPendingDocumentIsVisibleOnlyToItsUploaderAndHasNoContent() throws Exception {
    String path = "/fhir/DocumentReference/" + PENDING_A;
    assertThat(get("nurse", "nurse-1", path).statusCode()).isEqualTo(404);
    DocumentUploadApiTest.CARE.add(DocumentUploadApiTest.DOCTOR + "|" + PATIENT_A);
    var r = get("doctor", "doc", path);
    assertThat(r.statusCode()).isEqualTo(200);
    assertThat(json(r).get("content")).isNull();
  }

  @Test
  void patientSearchReturnsOnlyOwnReleasedDocumentsWhateverPatientIsAsked() throws Exception {
    for (String query : new String[] {"", "?patient=" + PATIENT_B, "?patient=" + PATIENT_A}) {
      var r = get("patient", "pat-a", "/fhir/DocumentReference" + query);
      assertThat(r.statusCode()).isEqualTo(200);
      assertThat(ids(r)).containsExactly(RELEASED_A);
      assertNoUrlOfTheFile(r.body());
    }
  }

  @Test
  void staffSearchFiltersAndHidesOtherUsersPendingDocuments() throws Exception {
    String base = "/fhir/DocumentReference?patient=" + PATIENT_A;
    assertThat(ids(get("nurse", "nurse-1", base))).containsExactly(RELEASED_A, UNRELEASED_A);
    assertThat(ids(get("nurse", "nurse-1", base + "&type=18842-5"))).containsExactly(UNRELEASED_A);
    assertThat(ids(get("nurse", "nurse-1", base + "&date=le2026-12-01")))
        .containsExactly(RELEASED_A);
    assertThat(ids(get("nurse", "nurse-1", base + "&status=entered-in-error"))).isEmpty();
    assertThat(ids(get("nurse", "nurse-1", base + "&encounter=" + ENCOUNTER))).hasSize(2);
    DocumentUploadApiTest.CARE.add(DocumentUploadApiTest.DOCTOR + "|" + PATIENT_A);
    assertThat(ids(get("doctor", "doc", base)))
        .containsExactly(RELEASED_A, UNRELEASED_A, PENDING_A);
  }

  @Test
  void aDoctorWithoutCareCannotSearch() throws Exception {
    var r = get("doctor", "doc", "/fhir/DocumentReference?patient=" + PATIENT_A);
    assertThat(r.statusCode()).isEqualTo(403);
    assertThat(json(r).toString()).contains("break-glass-required");
  }

  @Test
  void staffMustNameThePatientAndUnknownParametersAreRejected() throws Exception {
    assertThat(get("nurse", "nurse-1", "/fhir/DocumentReference").statusCode()).isEqualTo(400);
    var r = get("nurse", "nurse-1", "/fhir/DocumentReference?patient=" + PATIENT_A + "&author=x");
    assertThat(r.statusCode()).isEqualTo(400);
    var tooMany =
        get("nurse", "nurse-1", "/fhir/DocumentReference?patient=" + PATIENT_A + "&_count=101");
    assertThat(tooMany.statusCode()).isEqualTo(400);
  }

  @Test
  void pagesFollowTheSignedNextLink() throws Exception {
    var first =
        get("nurse", "nurse-1", "/fhir/DocumentReference?patient=" + PATIENT_A + "&_count=1");
    assertThat(ids(first)).containsExactly(RELEASED_A);
    String next = null;
    for (JsonNode link : json(first).get("link")) {
      if ("next".equals(link.get("relation").asString())) {
        next = link.get("url").asString();
      }
    }
    URI uri = URI.create(next);
    var second = get("nurse", "nurse-1", uri.getRawPath() + "?" + uri.getRawQuery());
    assertThat(ids(second)).containsExactly(UNRELEASED_A);
  }

  @Test
  void aDocumentStartedThroughD1CanBeReadBackByItsUploader() throws Exception {
    mongo.getCollection("idempotency_keys").deleteMany(new Document());
    var request =
        HttpRequest.newBuilder(
                URI.create(
                    "http://localhost:"
                        + env.getProperty("local.server.port")
                        + "/api/v1/documents/uploads"))
            .header("Authorization", "Bearer " + DocumentUploadApiTest.token("nurse", "nurse-1"))
            .header("Content-Type", "application/json")
            .header("Idempotency-Key", "key-read-0001")
            .POST(
                HttpRequest.BodyPublishers.ofString(
                    DocumentUploadApiTest.body("application/pdf", "10")))
            .build();
    String documentId;
    try (var client = HttpClient.newHttpClient()) {
      var created = client.send(request, HttpResponse.BodyHandlers.ofString());
      assertThat(created.statusCode()).isEqualTo(201);
      documentId = json(created).get("documentId").asString();
    }
    var r = get("nurse", "nurse-1", "/fhir/DocumentReference/" + documentId);
    assertThat(r.statusCode()).isEqualTo(200);
    assertThat(json(r).get("docStatus").asString()).isEqualTo("preliminary");
    assertThat(json(r).get("content")).isNull();
    assertThat(Map.of("cache", r.headers().firstValue("Cache-Control").orElse("")))
        .containsEntry("cache", "no-store");
    assertNoUrlOfTheFile(r.body());
  }
}
