package org.shp.audit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.when;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import javax.crypto.spec.SecretKeySpec;
import org.bson.Document;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.shp.audit.app.AuditExportJob;
import org.shp.audit.infra.AuditExportBlobStore;
import org.shp.audit.infra.AuditExportRepository;
import org.shp.data.mongo.MongoMessaging;
import org.shp.events.CloudEvents;
import org.shp.events.EventSchemas;
import org.shp.security.ShpAuthProperties;
import org.shp.security.ShpJwt;
import org.shp.web.auth.IdentityLink;
import org.shp.web.auth.IdentityLinkClient;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.core.env.Environment;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mongodb.MongoDBContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** A2/A3 over real HTTP, JWT authorization and MongoDB. */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {"shp.auth.authority=https://idp.test/realms/shp", "shp.auth.audience=shp-api"})
@Import(AuditExportApiTest.Fakes.class)
@Testcontainers
class AuditExportApiTest {

  @Container @ServiceConnection static final MongoDBContainer DB = AuditTestContainers.mongo();

  private static final JsonMapper JSON = JsonMapper.builder().build();

  private static final byte[] KEY = randomKey();

  private static final String OWNER = "synthetic-owner";

  private static final String PURPOSE = "Synthetic regulatory report";

  private static final String PATIENT = "0192f8a4-6c1e-7b2a-9f00-1a2b3c4d5e02";

  private static final String BODY =
      """
      {
        "from":"2025-12-01T00:00:00Z",
        "to":"2026-12-02T00:00:00Z",
        "format":"csv",
        "purpose":"Synthetic regulatory report"
      }
      """;

  @Autowired Environment env;
  @Autowired MongoTemplate mongo;
  @Autowired AuditExportRepository repository;

  @MockitoBean AuditExportJob worker;
  @MockitoBean AuditExportBlobStore store;

  @TestConfiguration
  static class Fakes {

    @Bean
    @Primary
    IdentityLinkClient testLinks() {

      return subject ->
          Optional.of(
              new IdentityLink(
                  "Practitioner",
                  UUID.nameUUIDFromBytes(subject.getBytes(StandardCharsets.UTF_8)).toString(),
                  false));
    }

    @Bean
    JwtDecoder testJwtDecoder(ShpAuthProperties props, Clock clock) {

      var decoder =
          NimbusJwtDecoder.withSecretKey(new SecretKeySpec(KEY, "HmacSHA256"))
              .macAlgorithm(MacAlgorithm.HS256)
              .build();

      decoder.setJwtValidator(ShpJwt.validator(props, clock));

      return decoder;
    }
  }

  @BeforeEach
  void reset() {

    mongo.remove(new Query(), AuditExportRepository.COLLECTION);

    mongo.remove(new Query(), MongoMessaging.OUTBOX);
  }

  private static byte[] randomKey() {

    byte[] key = new byte[32];

    new SecureRandom().nextBytes(key);

    return key;
  }

  private static String token(String subject, String... roles) {

    try {

      Instant now = Instant.now();

      var claims =
          new JWTClaimsSet.Builder()
              .issuer("https://idp.test/realms/shp")
              .subject(subject)
              .audience("shp-api")
              .claim("roles", List.of(roles))
              .claim("amr", List.of("pwd", "mfa"))
              .issueTime(Date.from(now.minusSeconds(60)))
              .notBeforeTime(Date.from(now.minusSeconds(60)))
              .expirationTime(Date.from(now.plusSeconds(600)))
              .build();

      var jwt = new SignedJWT(new JWSHeader(JWSAlgorithm.HS256), claims);

      jwt.sign(new MACSigner(KEY));

      return jwt.serialize();

    } catch (Exception e) {

      throw new IllegalStateException(e);
    }
  }

  private HttpResponse<String> call(String method, String bearer, String path, String body)
      throws Exception {

    String url =
        "http://localhost:" + env.getProperty("local.server.port") + "/api/v1/audit/exports" + path;

    var request = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(30));

    if (bearer != null) {

      request.header("Authorization", "Bearer " + bearer);
    }

    if ("POST".equals(method)) {

      request.header("Content-Type", "application/json");

      request.POST(HttpRequest.BodyPublishers.ofString(body));

    } else {

      request.GET();
    }

    try (var client = HttpClient.newHttpClient()) {

      return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }
  }

  private HttpResponse<String> post(String bearer, String body) throws Exception {

    return call("POST", bearer, "", body);
  }

  private HttpResponse<String> get(String bearer, String id) throws Exception {

    return call("GET", bearer, "/" + id, null);
  }

  private HttpResponse<String> download(String bearer, String id) throws Exception {

    return call("GET", bearer, "/" + id + "/download", null);
  }

  private static JsonNode json(HttpResponse<String> response) {

    return JSON.readTree(response.body());
  }

  private String create(String... roles) throws Exception {

    var response = post(token(OWNER, roles), BODY);

    assertThat(response.statusCode()).isEqualTo(202);

    return json(response).path("exportId").asString();
  }

  private static String withPatient() {

    return BODY.replace(
        "\"format\":\"csv\"", "\"patientId\":\"" + PATIENT + "\",\"format\":\"csv\"");
  }

  private void assertNoJobs() {

    assertThat(mongo.count(new Query(), AuditExportRepository.COLLECTION)).isZero();
  }

  @Test
  void dpoCanCreateExportForExactly366Days() throws Exception {

    String id = create("dpo");

    var job = repository.findOwned(id, OWNER).orElseThrow();

    assertThat(job.hideReason()).isFalse();

    assertThat(Duration.between(job.request().from(), job.request().to()))
        .isEqualTo(Duration.ofDays(366));
  }

  @Test
  void adminCreatesRestrictedExport() throws Exception {

    String id = create("admin");

    assertThat(repository.findOwned(id, OWNER).orElseThrow().hideReason()).isTrue();
  }

  @Test
  void mixedRoleUsesRestrictedExport() throws Exception {

    String id = create("dpo", "admin");

    assertThat(repository.findOwned(id, OWNER).orElseThrow().hideReason()).isTrue();
  }

  @Test
  void rejectsRangeOver366Days() throws Exception {

    var response = post(token(OWNER, "dpo"), BODY.replace("2026-12-02", "2026-12-03"));

    assertThat(response.statusCode()).isEqualTo(400);

    assertNoJobs();
  }

  @Test
  void rejectsMissingPurpose() throws Exception {

    var response =
        post(
            token(OWNER, "dpo"),
            BODY.replace(",\n  \"purpose\":\"Synthetic regulatory report\"", ""));

    assertThat(response.statusCode()).isEqualTo(400);

    assertNoJobs();
  }

  @Test
  void rejectsBlankPurpose() throws Exception {

    var response = post(token(OWNER, "dpo"), BODY.replace(PURPOSE, "   "));

    assertThat(response.statusCode()).isEqualTo(400);

    assertNoJobs();
  }

  @Test
  void rejectsNonStringPurpose() throws Exception {

    var response = post(token(OWNER, "dpo"), BODY.replace("\"" + PURPOSE + "\"", "123"));

    assertThat(response.statusCode()).isEqualTo(400);

    assertNoJobs();
  }

  @Test
  void rejectsInvalidFormat() throws Exception {

    var response = post(token(OWNER, "dpo"), BODY.replace("\"csv\"", "\"pdf\""));

    assertThat(response.statusCode()).isEqualTo(400);

    assertNoJobs();
  }

  @Test
  void rejectsMissingFrom() throws Exception {

    var response =
        post(token(OWNER, "dpo"), BODY.replace("\"from\":\"2025-12-01T00:00:00Z\",", ""));

    assertThat(response.statusCode()).isEqualTo(400);

    assertNoJobs();
  }

  @Test
  void rejectsMalformedTimestamp() throws Exception {

    var response = post(token(OWNER, "dpo"), BODY.replace("2025-12-01T00:00:00Z", "invalid"));

    assertThat(response.statusCode()).isEqualTo(400);

    assertNoJobs();
  }

  @Test
  void rejectsUnknownRequestField() throws Exception {

    var response =
        post(
            token(OWNER, "dpo"),
            BODY.replace("\"format\":\"csv\"", "\"format\":\"csv\",\"owner\":\"another-user\""));

    assertThat(response.statusCode()).isEqualTo(400);

    assertNoJobs();
  }

  @Test
  void dpoCanExportByPatient() throws Exception {

    var response = post(token(OWNER, "dpo"), withPatient());

    assertThat(response.statusCode()).isEqualTo(202);

    String id = json(response).path("exportId").asString();

    assertThat(repository.findOwned(id, OWNER).orElseThrow().request().patientId())
        .isEqualTo(UUID.fromString(PATIENT));
  }

  @Test
  void adminCannotExportByPatient() throws Exception {

    var response = post(token(OWNER, "admin"), withPatient());

    assertThat(response.statusCode()).isEqualTo(403);

    assertNoJobs();
  }

  @Test
  void mixedRoleCannotExportByPatient() throws Exception {

    var response = post(token(OWNER, "admin", "dpo"), withPatient());

    assertThat(response.statusCode()).isEqualTo(403);

    assertNoJobs();
  }

  @Test
  void clinicalRolesCannotCreateExport() throws Exception {

    for (String role : List.of("patient", "doctor", "nurse")) {

      var response = post(token(OWNER, role), BODY);

      assertThat(response.statusCode()).isEqualTo(403);
    }

    assertNoJobs();
  }

  @Test
  void unauthenticatedRequestIsRejected() throws Exception {

    assertThat(post(null, BODY).statusCode()).isEqualTo(401);

    assertNoJobs();
  }

  @Test
  void fourthConcurrentExportReturns429() throws Exception {

    create("dpo");
    create("dpo");
    create("dpo");

    var response = post(token(OWNER, "dpo"), BODY);

    assertThat(response.statusCode()).isEqualTo(429);

    assertThat(json(response).path("code").asString()).isEqualTo("rate-limited");
  }

  @Test
  void quotaIsSeparateForEachUser() throws Exception {

    create("dpo");
    create("dpo");
    create("dpo");

    var response = post(token("another-user", "dpo"), BODY);

    assertThat(response.statusCode()).isEqualTo(202);
  }

  @Test
  void pendingExportHasNoDownloadLink() throws Exception {

    String id = create("dpo");

    var response = get(token(OWNER, "dpo"), id);

    assertThat(response.statusCode()).isEqualTo(200);

    assertThat(json(response).path("status").asString()).isEqualTo("PENDING");

    assertThat(json(response).path("downloadUrl").isNull() || !json(response).has("downloadUrl"))
        .isTrue();
  }

  @Test
  void runningExportHasNoDownloadLink() throws Exception {

    String id = create("dpo");

    repository.claimNext().orElseThrow();

    var response = get(token(OWNER, "dpo"), id);

    assertThat(response.statusCode()).isEqualTo(200);

    assertThat(json(response).path("status").asString()).isEqualTo("RUNNING");

    assertThat(json(response).path("downloadUrl").isNull() || !json(response).has("downloadUrl"))
        .isTrue();
  }

  @Test
  void unknownExportReturns404() throws Exception {

    var response = get(token(OWNER, "dpo"), UUID.randomUUID().toString());

    assertThat(response.statusCode()).isEqualTo(404);
  }

  @Test
  void malformedExportIdReturns404() throws Exception {

    assertThat(get(token(OWNER, "dpo"), "invalid-id").statusCode()).isEqualTo(404);
  }

  @Test
  void anotherUserCannotReadExport() throws Exception {

    String id = create("dpo");

    assertThat(get(token("another-user", "dpo"), id).statusCode()).isEqualTo(404);
  }

  @Test
  void clinicalRolesCannotReadExport() throws Exception {

    String id = create("dpo");

    for (String role : List.of("patient", "doctor", "nurse")) {

      assertThat(get(token(OWNER, role), id).statusCode()).isEqualTo(403);
    }
  }

  @Test
  void downgradedDpoCannotReadUnredactedExport() throws Exception {

    String id = create("dpo");

    assertThat(get(token(OWNER, "admin"), id).statusCode()).isEqualTo(403);
  }

  @Test
  void completedExportReturnsFiveMinuteDownloadLink() throws Exception {

    String id = create("dpo");

    repository.claimNext().orElseThrow();

    String blobName = id + ".csv";

    assertThat(repository.complete(id, blobName, 25)).isTrue();

    var job = repository.findOwned(id, OWNER).orElseThrow();

    Instant expiry = Instant.now().plusSeconds(300);

    String url = "https://synthetic.example/audit-exports/" + blobName + "?sp=r&sig=synthetic";

    when(store.downloadUrl(blobName, job.expiresAt()))
        .thenReturn(new AuditExportBlobStore.SignedUrl(url, expiry));

    var response = get(token(OWNER, "dpo"), id);

    assertThat(response.statusCode()).isEqualTo(200);

    var result = json(response);

    assertThat(result.path("status").asString()).isEqualTo("COMPLETED");

    assertThat(result.path("downloadUrl").asString()).isEqualTo(url);

    assertThat(result.path("downloadExpiresAt").asString()).isEqualTo(expiry.toString());
  }

  @Test
  void failedExportReturnsErrorWithoutDownloadLink() throws Exception {

    String id = create("dpo");

    repository.claimNext().orElseThrow();

    repository.fail(id, "dependency-unavailable");

    var response = get(token(OWNER, "dpo"), id);

    assertThat(response.statusCode()).isEqualTo(200);

    assertThat(json(response).path("status").asString()).isEqualTo("FAILED");

    assertThat(json(response).path("errorCode").asString()).isEqualTo("dependency-unavailable");

    assertThat(json(response).path("downloadUrl").isNull() || !json(response).has("downloadUrl"))
        .isTrue();
  }

  @Test
  void expiredExportDoesNotReturnDownloadLink() throws Exception {

    String id = create("dpo");

    repository.claimNext().orElseThrow();

    repository.complete(id, id + ".csv", 10);

    mongo.updateFirst(
        Query.query(Criteria.where("_id").is(id)),
        new Update().set("expiresAt", Date.from(Instant.now().minusSeconds(60))),
        AuditExportRepository.COLLECTION);

    var response = get(token(OWNER, "dpo"), id);

    assertThat(response.statusCode()).isEqualTo(200);

    assertThat(json(response).path("status").asString()).isEqualTo("EXPIRED");

    assertThat(json(response).path("downloadUrl").isNull() || !json(response).has("downloadUrl"))
        .isTrue();
  }

  @Test
  void exportResponsesCannotBeCached() throws Exception {

    var response = post(token(OWNER, "dpo"), BODY);

    assertThat(response.statusCode()).isEqualTo(202);

    assertThat(response.headers().firstValue("Cache-Control").orElse("")).contains("no-store");

    String id = json(response).path("exportId").asString();

    var status = get(token(OWNER, "dpo"), id);

    assertThat(status.headers().firstValue("Cache-Control").orElse("")).contains("no-store");
  }

  @Test
  void exportIsAuditedWithEnteredPurpose() throws Exception {

    create("dpo");

    Query query =
        Query.query(
            Criteria.where("eventType")
                .is("shp.audit.recorded.v1")
                .and("payload.data.actor.subject")
                .is(OWNER)
                .and("payload.data.action")
                .is("export")
                .and("payload.data.outcome")
                .is("success")
                .and("payload.data.reason")
                .is(PURPOSE));

    await()
        .atMost(Duration.ofSeconds(5))
        .pollInterval(Duration.ofMillis(25))
        .until(() -> mongo.count(query, MongoMessaging.OUTBOX) > 0);

    Document event = mongo.findOne(query, Document.class, MongoMessaging.OUTBOX);

    assertThat(event).isNotNull();

    Document payload = event.get("payload", Document.class);

    assertThat(EventSchemas.validate(CloudEvents.parse(payload.toJson()))).isEmpty();

    Document data = payload.get("data", Document.class);

    assertThat(data.getString("action")).isEqualTo("export");

    assertThat(data.getString("reason")).isEqualTo(PURPOSE);

    assertThat(data.getString("service")).isEqualTo("audit");
  }

  @Test
  void createsAndDownloadsRealCsv() throws Exception {

    try (var azurite = AuditTestContainers.azurite()) {

      azurite.start();

      var blobService =
          new com.azure.storage.blob.BlobServiceClientBuilder()
              .connectionString(AuditTestContainers.connectionString(azurite))
              .buildClient();

      var container = blobService.getBlobContainerClient("audit-" + UUID.randomUUID());

      container.create();

      Clock clock = Clock.systemUTC();

      var worm = new org.shp.audit.infra.WormAuditLog(container, "audit-test", clock);

      String eventId = UUID.randomUUID().toString();

      String line =
          new Document("eventId", eventId)
              .append("occurredAt", "2026-11-18T10:00:00Z")
              .append("service", "clinical")
              .append("action", "read")
              .append("outcome", "success")
              .append("actor", new Document("subject", "synthetic-doctor").append("role", "doctor"))
              .append("resource", "Encounter/synthetic")
              .append("purposeOfUse", "TREAT")
              .append("reason", "Synthetic emergency")
              .toJson();

      worm.append(List.of(line));

      var actualStore = new AuditExportBlobStore(blobService, false, true, clock);

      var actualSource = new org.shp.audit.infra.WormAuditExportSource(container, mongo);

      var actualWriter = new org.shp.audit.infra.AuditCsvWriter();

      String id = create("dpo");

      try (var actualWorker =
          new AuditExportJob(repository, actualSource, actualWriter, () -> actualStore, clock)) {

        actualWorker.runOnce();
      }

      var completed = repository.findOwned(id, OWNER).orElseThrow();

      assertThat(completed.status().name()).isEqualTo("COMPLETED");

      assertThat(completed.rowCount()).isEqualTo(1L);

      when(store.downloadUrl(completed.blobName(), completed.expiresAt()))
          .thenAnswer(
              invocation -> actualStore.downloadUrl(completed.blobName(), completed.expiresAt()));

      var response = get(token(OWNER, "dpo"), id);

      assertThat(response.statusCode()).isEqualTo(200);

      var result = json(response);

      assertThat(result.path("status").asString()).isEqualTo("COMPLETED");

      String url = result.path("downloadUrl").asString();

      assertThat(url).isNotBlank();

      try (var client = HttpClient.newHttpClient()) {

        var download =
            client.send(
                HttpRequest.newBuilder(URI.create(url)).GET().build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));

        assertThat(download.statusCode()).isEqualTo(200);

        assertThat(download.body())
            .contains(eventId)
            .contains("synthetic-doctor")
            .contains("Synthetic emergency")
            .contains("eventId");
      }
    }
  }

  @Test
  void completedExportStreamsCsvWithHeadersAndAuditRecord() throws Exception {

    String id = create("dpo");

    repository.claimNext().orElseThrow();

    String blobName = id + ".csv";

    assertThat(repository.complete(id, blobName, 1)).isTrue();

    var job = repository.findOwned(id, OWNER).orElseThrow();

    String csv = "eventId,occurredAt\nevt-1,2026-11-18T10:00:00Z\n";

    when(store.openStream(blobName, job.expiresAt()))
        .thenReturn(new ByteArrayInputStream(csv.getBytes(StandardCharsets.UTF_8)));

    var response = download(token(OWNER, "dpo"), id);

    assertThat(response.statusCode()).isEqualTo(200);

    assertThat(response.headers().firstValue("Content-Type").orElse("")).contains("text/csv");

    assertThat(response.headers().firstValue("Content-Disposition").orElse(""))
        .isEqualTo("attachment; filename=\"audit-export.csv\"");

    assertThat(response.headers().firstValue("Cache-Control").orElse("")).isEqualTo("no-store");

    assertThat(response.body()).isEqualTo(csv);

    Query query =
        Query.query(
            Criteria.where("eventType")
                .is("shp.audit.recorded.v1")
                .and("payload.data.actor.subject")
                .is(OWNER)
                .and("payload.data.action")
                .is("download-url")
                .and("payload.data.outcome")
                .is("success")
                .and("payload.data.resource")
                .is("Audit/" + id)
                .and("payload.data.reason")
                .is(PURPOSE));

    await()
        .atMost(Duration.ofSeconds(5))
        .pollInterval(Duration.ofMillis(25))
        .until(() -> mongo.count(query, MongoMessaging.OUTBOX) > 0);

    Document event = mongo.findOne(query, Document.class, MongoMessaging.OUTBOX);

    assertThat(event).isNotNull();

    Document payload = event.get("payload", Document.class);

    assertThat(EventSchemas.validate(CloudEvents.parse(payload.toJson()))).isEmpty();
  }

  @Test
  void downloadRejectsNonOwnerAndUnauthorizedCallers() throws Exception {

    String id = create("dpo");

    repository.claimNext().orElseThrow();

    assertThat(repository.complete(id, id + ".csv", 1)).isTrue();

    assertThat(download(null, id).statusCode()).isEqualTo(401);

    assertThat(download(token("another-user", "dpo"), id).statusCode()).isEqualTo(404);

    assertThat(download(token(OWNER, "patient"), id).statusCode()).isEqualTo(403);

    assertThat(download(token(OWNER, "admin"), id).statusCode()).isEqualTo(403);
  }

  @Test
  void downloadRejectsUnreadyAndExpiredExports() throws Exception {

    String unreadyId = create("dpo");

    assertThat(download(token(OWNER, "dpo"), unreadyId).statusCode()).isEqualTo(409);

    repository.claimNext().orElseThrow();

    assertThat(download(token(OWNER, "dpo"), unreadyId).statusCode()).isEqualTo(409);

    repository.fail(unreadyId, "dependency-unavailable");

    assertThat(download(token(OWNER, "dpo"), unreadyId).statusCode()).isEqualTo(409);

    String expiredId = create("dpo");

    repository.claimNext().orElseThrow();

    assertThat(repository.complete(expiredId, expiredId + ".csv", 1)).isTrue();

    mongo.updateFirst(
        Query.query(Criteria.where("_id").is(expiredId)),
        new Update().set("expiresAt", Date.from(Instant.now().minusSeconds(60))),
        AuditExportRepository.COLLECTION);

    assertThat(download(token(OWNER, "dpo"), expiredId).statusCode()).isEqualTo(404);

    assertThat(download(token(OWNER, "dpo"), UUID.randomUUID().toString()).statusCode())
        .isEqualTo(404);
  }
}
