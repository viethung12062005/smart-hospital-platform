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
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import org.bson.Document;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.shp.authz.LinkedProfile;
import org.shp.events.CloudEvent;
import org.shp.events.CloudEvents;
import org.shp.events.EventSchemas;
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

/** D5, D6 and D7 through the real controller, authorization matrix and MongoDB. */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {"shp.auth.authority=https://idp.test/realms/shp", "shp.auth.audience=shp-api"})
@Import({DocumentUploadApiTest.Fakes.class, DocumentDownloadReleaseErrorApiTest.Audit.class})
@Testcontainers
class DocumentDownloadReleaseErrorApiTest {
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
  static final String RELEASED_A = "0192f8a4-6c1e-7b2a-9f00-000000000011";
  static final String UNRELEASED_A = "0192f8a4-6c1e-7b2a-9f00-000000000012";
  static final String RELEASED_B = "0192f8a4-6c1e-7b2a-9f00-000000000013";
  static final String PENDING_A = "0192f8a4-6c1e-7b2a-9f00-000000000014";
  static final String UNRELEASED_2 = "0192f8a4-6c1e-7b2a-9f00-000000000015";
  static final String UNRELEASED_B = "0192f8a4-6c1e-7b2a-9f00-000000000016";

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
    mongo.getCollection("outbox").deleteMany(new Document());
    seed(RELEASED_A, PATIENT_A, "available", true);
    seed(UNRELEASED_A, PATIENT_A, "available", false);
    seed(RELEASED_B, PATIENT_B, "available", true);
    seed(PENDING_A, PATIENT_A, "pending-upload", false);
    seed(UNRELEASED_2, PATIENT_A, "available", false);
  }

  private void seed(String id, String patient, String state, boolean released) {
    Date at = Date.from(Instant.parse("2026-12-01T03:00:00Z"));
    Document resource =
        new Document("resourceType", "DocumentReference")
            .append("id", id)
            .append("status", "current")
            .append("docStatus", "available".equals(state) ? "final" : "preliminary")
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
                    .append("path", "patients/" + patient + "/" + id + "/v1/released/original.pdf")
                    .append("contentType", "application/pdf")
                    .append("size", 482113L)
                    .append("sha256", DocumentUploadApiTest.HASH))
            .append("releasedToPatient", released)
            .append(
                "search",
                new Document("type", "11502-2").append("date", at).append("authorId", "doc"))
            .append("createdBy", "doc")
            .append("createdAt", at),
        "document_references");
  }

  private HttpResponse<String> call(
      String method, String role, String subject, String path, String body) throws Exception {
    return call(method, role, subject, path, body, "PUT".equals(method) ? "W/\"1\"" : null);
  }

  private HttpResponse<String> call(
      String method, String role, String subject, String path, String body, String ifMatch)
      throws Exception {
    var builder =
        HttpRequest.newBuilder(
                URI.create("http://localhost:" + env.getProperty("local.server.port") + path))
            .header("Authorization", "Bearer " + DocumentUploadApiTest.token(role, subject))
            .header("Content-Type", "application/json")
            .method(
                method,
                body == null
                    ? HttpRequest.BodyPublishers.noBody()
                    : HttpRequest.BodyPublishers.ofString(body));
    if (ifMatch != null) {
      builder.header("If-Match", ifMatch);
    }
    var request = builder.build();
    try (var client = HttpClient.newHttpClient()) {
      return client.send(request, HttpResponse.BodyHandlers.ofString());
    }
  }

  private HttpResponse<String> download(String role, String subject, String id) throws Exception {
    return call("POST", role, subject, "/api/v1/documents/" + id + "/download-url", null);
  }

  private HttpResponse<String> release(String role, String subject, String id) throws Exception {
    return call("POST", role, subject, "/api/v1/documents/" + id + "/release", null);
  }

  private HttpResponse<String> error(String role, String subject, String id, String body)
      throws Exception {
    return call("PUT", role, subject, "/fhir/DocumentReference/" + id, body);
  }

  private HttpResponse<String> error(
      String role, String subject, String id, String body, String ifMatch) throws Exception {
    return call("PUT", role, subject, "/fhir/DocumentReference/" + id, body, ifMatch);
  }

  private HttpResponse<String> read(String role, String subject, String id) throws Exception {
    return call("GET", role, subject, "/fhir/DocumentReference/" + id, null);
  }

  private static String internalToken(String azp, String role) throws Exception {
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

  private HttpResponse<String> internalTimeline(String patient) throws Exception {
    var req =
        HttpRequest.newBuilder(
                URI.create(
                    "http://localhost:"
                        + env.getProperty("local.server.port")
                        + "/internal/v1/documents?patient="
                        + patient))
            .header("Authorization", "Bearer " + internalToken("svc-clinical", "internal.document"))
            .GET()
            .build();
    try (var client = HttpClient.newHttpClient()) {
      return client.send(req, HttpResponse.BodyHandlers.ofString());
    }
  }

  private static JsonNode json(HttpResponse<String> r) {
    return DocumentUploadApiTest.JSON.readTree(r.body());
  }

  private Document stored(String id) {
    return mongo.findById(id, Document.class, "document_references");
  }

  private void care() {
    DocumentUploadApiTest.CARE.add(DocumentUploadApiTest.DOCTOR + "|" + PATIENT_A);
  }

  private List<CloudEvent> events() {
    return mongo.findAll(Document.class, "outbox").stream()
        .map(d -> CloudEvents.parse(d.get("payload", Document.class).toJson()))
        // DOC-12: every emitted event matches its schema under contracts/events/.
        .peek(e -> assertThat(org.shp.events.EventSchemas.validate(e)).as(e.type()).isEmpty())
        .toList();
  }

  private void assertAudited(String action, String outcome) {
    assertThat(AUDIT.records())
        .extracting(AuditRecord::action, AuditRecord::outcome)
        .containsExactly(org.assertj.core.groups.Tuple.tuple(action, outcome));
  }

  private static final String ERROR_BODY =
      "{\"resourceType\":\"DocumentReference\",\"status\":\"entered-in-error\","
          + "\"reason\":\"Wrong patient\"}";

  // ---- D5 ----

  @Test
  @DisplayName("TC-AC-05.2: a patient gets a read link for an own released document, 5 minutes")
  void patientGetsAFiveMinuteLink() throws Exception {
    Instant before = Instant.now();
    var r = download("patient", "pat-a", RELEASED_A);
    assertThat(r.statusCode()).isEqualTo(200);
    var body = json(r);
    assertThat(body.get("url").asString()).contains("original.pdf");
    assertThat(body.get("fileName").asString()).isEqualTo("original.pdf");
    assertThat(body.get("contentType").asString()).isEqualTo("application/pdf");
    Instant expires = Instant.parse(body.get("expiresAt").asString());
    assertThat(Duration.between(before, expires))
        .isBetween(Duration.ofMinutes(5), Duration.ofMinutes(5).plusSeconds(30));
    assertThat(r.headers().firstValue("Cache-Control")).contains("no-store");
    assertAudited("download-url", "success");
  }

  @Test
  void patientCannotDownloadAnUnreleasedOrForeignDocument() throws Exception {
    assertThat(download("patient", "pat-a", UNRELEASED_A).statusCode()).isEqualTo(404);
    assertThat(download("patient", "pat-a", RELEASED_B).statusCode()).isEqualTo(404);
    assertThat(AUDIT.records())
        .extracting(AuditRecord::action, AuditRecord::outcome)
        .containsExactly(
            org.assertj.core.groups.Tuple.tuple("download-url", "denied"),
            org.assertj.core.groups.Tuple.tuple("download-url", "denied"));
  }

  private void linkToPatientB(String subject, String scope, Instant expiresAt) {
    DocumentUploadApiTest.LINKS.put(
        subject,
        new IdentityLink(
            "Patient",
            PATIENT_A,
            false,
            List.of(new LinkedProfile(PATIENT_B, "proxy", scope, expiresAt))));
  }

  @Test
  @DisplayName("TC-AC-PX.1: a booking-scope link sees no document of the relative; denials audited")
  void aBookingScopeLinkCannotOpenTheRelativesDocuments() throws Exception {
    linkToPatientB("proxy-booking", "booking", null);
    assertThat(download("patient", "proxy-booking", RELEASED_B).statusCode()).isEqualTo(404);
    assertThat(read("patient", "proxy-booking", RELEASED_B).statusCode()).isEqualTo(404);
    assertThat(AUDIT.records())
        .extracting(
            AuditRecord::action,
            AuditRecord::outcome,
            AuditRecord::onBehalfOf,
            AuditRecord::relationship)
        .containsExactly(
            org.assertj.core.groups.Tuple.tuple(
                "download-url", "denied", "Patient/" + PATIENT_B, "proxy"),
            org.assertj.core.groups.Tuple.tuple("read", "denied", "Patient/" + PATIENT_B, "proxy"));
  }

  @Test
  @DisplayName("ADR-0018: a records or full link opens released documents only, on behalf of")
  void aRecordsOrFullScopeLinkOpensReleasedDocumentsOnly() throws Exception {
    seed(UNRELEASED_B, PATIENT_B, "available", false);
    for (String scope : List.of("records", "full")) {
      AUDIT.clear();
      String sub = "proxy-" + scope;
      linkToPatientB(sub, scope, Instant.now().plus(Duration.ofDays(1)));
      assertThat(read("patient", sub, RELEASED_B).statusCode()).isEqualTo(200);
      assertThat(download("patient", sub, RELEASED_B).statusCode()).isEqualTo(200);
      assertThat(download("patient", sub, UNRELEASED_B).statusCode()).isEqualTo(404);
      assertThat(AUDIT.records())
          .extracting(AuditRecord::outcome)
          .containsExactly("success", "success", "denied");
      assertThat(AUDIT.records())
          .allSatisfy(a -> assertThat(a.onBehalfOf()).isEqualTo("Patient/" + PATIENT_B));
    }
  }

  @Test
  void anExpiredLinkOpensNoDocument() throws Exception {
    linkToPatientB("proxy-expired", "full", Instant.now().minusSeconds(60));
    assertThat(download("patient", "proxy-expired", RELEASED_B).statusCode()).isEqualTo(404);
    assertThat(read("patient", "proxy-expired", RELEASED_B).statusCode()).isEqualTo(404);
    assertThat(AUDIT.records()).hasSize(2).allMatch(a -> "denied".equals(a.outcome()));
  }

  @Test
  void aDoctorNeedsCareAndEveryCallIsAudited() throws Exception {
    var refused = download("doctor", "doc", UNRELEASED_A);
    assertThat(refused.statusCode()).isEqualTo(403);
    assertThat(json(refused).toString()).contains("break-glass-required");
    assertAudited("download-url", "denied");
    AUDIT.clear();
    care();
    assertThat(download("doctor", "doc", UNRELEASED_A).statusCode()).isEqualTo(200);
    assertThat(download("doctor", "doc", UNRELEASED_A).statusCode()).isEqualTo(200);
    assertThat(AUDIT.records()).hasSize(2).allMatch(a -> "success".equals(a.outcome()));
  }

  @Test
  void aRoleWithoutARuleIsRefusedAndAudited() throws Exception {
    assertThat(download("admin", "doc", RELEASED_A).statusCode()).isEqualTo(403);
    assertAudited("download-url", "denied");
  }

  @Test
  void onlyAnAvailableDocumentGetsALink() throws Exception {
    DocumentUploadApiTest.LINKS.put("nurse-1", new IdentityLink("Practitioner", "n", false));
    var pending = download("nurse", "nurse-1", PENDING_A);
    assertThat(pending.statusCode()).isEqualTo(409);
    assertThat(json(pending).toString()).contains("invalid-state-transition");
    assertThat(download("nurse", "nurse-1", "0192f8a4-0000-7000-8000-000000000000").statusCode())
        .isEqualTo(404);
  }

  // ---- D6 ----

  @Test
  @DisplayName("TC-AC-05.3: a doctor with care releases; document-released is in the outbox")
  void releaseSetsTheFlagAndEmitsTheEvent() throws Exception {
    care();
    var r = release("doctor", "doc", UNRELEASED_A);
    assertThat(r.statusCode()).isEqualTo(200);
    Document doc = stored(UNRELEASED_A);
    assertThat(doc.getBoolean("releasedToPatient")).isTrue();
    assertThat(doc.getString("releasedBy")).isEqualTo("doc");
    assertThat(doc.getDate("releasedAt")).isNotNull();
    assertThat(doc.get("versionId", Number.class).longValue()).isEqualTo(2L);
    assertThat(doc.getDate("lastUpdated"))
        .isAfter(Date.from(Instant.parse("2026-12-01T03:00:00Z")));
    assertThat(json(r).get("releasedToPatient").asBoolean()).isTrue();

    var events = events();
    assertThat(events).hasSize(1);
    var event = events.getFirst();
    assertThat(event.type()).isEqualTo("shp.document.document-released.v1");
    assertThat(event.subject()).isEqualTo("DocumentReference/" + UNRELEASED_A);
    assertThat(EventSchemas.validate(event)).isEmpty();
    assertThat(event.data().get("documentId").asString()).isEqualTo(UNRELEASED_A);
    assertThat(event.data().get("patientId").asString()).isEqualTo(PATIENT_A);
    assertThat(event.data().get("type").asString()).isEqualTo("11502-2");
    assertAudited("update", "success");

    // the patient can now download it
    assertThat(download("patient", "pat-a", UNRELEASED_A).statusCode()).isEqualTo(200);
  }

  @Test
  void aSecondReleaseOrANonAvailableDocumentIs409WithoutAnEvent() throws Exception {
    care();
    assertThat(release("doctor", "doc", RELEASED_A).statusCode()).isEqualTo(409);
    assertThat(release("doctor", "doc", PENDING_A).statusCode()).isEqualTo(409);
    assertThat(events()).isEmpty();
    assertThat(stored(PENDING_A).getBoolean("releasedToPatient")).isFalse();
  }

  @Test
  void releaseIsRefusedForPatientsNursesAndDoctorsWithoutCare() throws Exception {
    assertThat(release("patient", "pat-a", UNRELEASED_A).statusCode()).isEqualTo(403);
    assertThat(release("nurse", "nurse-1", UNRELEASED_A).statusCode()).isEqualTo(403);
    var noCare = release("doctor", "doc", UNRELEASED_A);
    assertThat(noCare.statusCode()).isEqualTo(403);
    assertThat(json(noCare).toString()).contains("no-care-relationship");
    assertThat(json(noCare).toString()).doesNotContain("break-glass-required");
    assertThat(AUDIT.records()).hasSize(3).allMatch(a -> "denied".equals(a.outcome()));
    assertThat(stored(UNRELEASED_A).getBoolean("releasedToPatient")).isFalse();
    assertThat(events()).isEmpty();
  }

  // ---- D7 ----

  @Test
  @DisplayName("D7: entered-in-error keeps the reason, bumps the version and blocks D5 and D6")
  void enteredInErrorBlocksDownloadAndRelease() throws Exception {
    care();
    var r = error("doctor", "doc", UNRELEASED_A, ERROR_BODY);
    assertThat(r.statusCode()).isEqualTo(200);
    assertThat(json(r).get("status").asString()).isEqualTo("entered-in-error");
    assertThat(r.headers().firstValue("ETag")).isPresent();
    Document doc = stored(UNRELEASED_A);
    assertThat(doc.get("resource", Document.class).getString("status"))
        .isEqualTo("entered-in-error");
    assertThat(doc.getString("enteredInErrorReason")).isEqualTo("Wrong patient");
    assertThat(doc.getString("enteredInErrorBy")).isEqualTo("doc");
    assertThat(doc.getDate("enteredInErrorAt")).isNotNull();
    assertThat(doc.get("versionId", Number.class).longValue()).isEqualTo(2L);
    assertAudited("update", "success");

    assertThat(download("doctor", "doc", UNRELEASED_A).statusCode()).isEqualTo(409);
    assertThat(release("doctor", "doc", UNRELEASED_A).statusCode()).isEqualTo(409);
    assertThat(error("doctor", "doc", UNRELEASED_A, ERROR_BODY).statusCode()).isEqualTo(409);
    assertThat(events()).isEmpty();
  }

  @Test
  void aReleasedDocumentCanBeEnteredInErrorAndThenNoLongerDownloaded() throws Exception {
    care();
    assertThat(error("doctor", "doc", RELEASED_A, ERROR_BODY).statusCode()).isEqualTo(200);
    assertThat(download("patient", "pat-a", RELEASED_A).statusCode()).isEqualTo(404);
  }

  @Test
  void enteredInErrorIsRefusedForOthersAndInvalidBodies() throws Exception {
    assertThat(error("patient", "pat-a", RELEASED_A, ERROR_BODY).statusCode()).isEqualTo(403);
    assertThat(error("nurse", "nurse-1", RELEASED_A, ERROR_BODY).statusCode()).isEqualTo(403);
    var noCare = error("doctor", "doc", RELEASED_A, ERROR_BODY);
    assertThat(noCare.statusCode()).isEqualTo(403);
    assertThat(json(noCare).toString()).contains("no-care-relationship");
    assertThat(json(noCare).toString()).doesNotContain("break-glass-required");
    assertThat(AUDIT.records()).hasSize(3).allMatch(a -> "denied".equals(a.outcome()));
    care();
    assertThat(error("doctor", "doc", RELEASED_A, "{\"status\":\"current\"}").statusCode())
        .isEqualTo(400);
    assertThat(error("doctor", "doc", RELEASED_A, null).statusCode()).isEqualTo(400);
    assertThat(stored(RELEASED_A).get("resource", Document.class).getString("status"))
        .isEqualTo("current");
  }

  @Test
  void enteredInErrorIsRefusedForNonUploaderDoctorWithCare() throws Exception {
    String otherDoctor = "0192f8a4-6c1e-7b2a-9f00-1a2b3c4d5e99";
    DocumentUploadApiTest.LINKS.put("doc-2", new IdentityLink("Practitioner", otherDoctor, false));
    DocumentUploadApiTest.CARE.add(otherDoctor + "|" + PATIENT_A);
    var refused = error("doctor", "doc-2", UNRELEASED_A, ERROR_BODY);
    assertThat(refused.statusCode()).isEqualTo(403);
    assertThat(json(refused).toString()).contains("forbidden");
    assertThat(stored(UNRELEASED_A).get("resource", Document.class).getString("status"))
        .isEqualTo("current");
    assertThat(stored(UNRELEASED_A).get("versionId", Number.class).longValue()).isEqualTo(1L);
    // The matrix allowed the call, the uploader check refused it: audited as error, not success.
    assertThat(AUDIT.records()).extracting(AuditRecord::outcome).containsExactly("error");
  }

  @Test
  void enteredInErrorRequiresIfMatchHeader() throws Exception {
    care();
    var missing = error("doctor", "doc", UNRELEASED_A, ERROR_BODY, null);
    assertThat(missing.statusCode()).isEqualTo(428);
    assertThat(stored(UNRELEASED_A).get("resource", Document.class).getString("status"))
        .isEqualTo("current");
  }

  @Test
  void enteredInErrorRejectsStaleIfMatchVersion() throws Exception {
    care();
    var stale = error("doctor", "doc", UNRELEASED_A, ERROR_BODY, "W/\"999\"");
    assertThat(stale.statusCode()).isEqualTo(412);
    assertThat(json(stale).toString()).contains("version-conflict");
    assertThat(stored(UNRELEASED_A).get("resource", Document.class).getString("status"))
        .isEqualTo("current");
    assertThat(stored(UNRELEASED_A).get("versionId", Number.class).longValue()).isEqualTo(1L);
  }

  @Test
  void enteredInErrorHidesReleasedDocumentFromPatientReadAndInternalTimeline() throws Exception {
    assertThat(read("patient", "pat-a", RELEASED_A).statusCode()).isEqualTo(200);
    var beforeTimeline = internalTimeline(PATIENT_A);
    assertThat(beforeTimeline.statusCode()).isEqualTo(200);
    assertThat(beforeTimeline.body())
        .contains(RELEASED_A)
        .contains(UNRELEASED_A)
        .contains(UNRELEASED_2)
        .doesNotContain(PENDING_A);

    care();
    assertThat(error("doctor", "doc", RELEASED_A, ERROR_BODY).statusCode()).isEqualTo(200);

    assertThat(read("patient", "pat-a", RELEASED_A).statusCode()).isEqualTo(404);
    var afterTimeline = internalTimeline(PATIENT_A);
    assertThat(afterTimeline.statusCode()).isEqualTo(200);
    assertThat(afterTimeline.body())
        .doesNotContain(RELEASED_A)
        .doesNotContain(PENDING_A)
        .contains(UNRELEASED_A)
        .contains(UNRELEASED_2);
    assertThat(json(afterTimeline).get("items")).hasSize(2);
  }
}
