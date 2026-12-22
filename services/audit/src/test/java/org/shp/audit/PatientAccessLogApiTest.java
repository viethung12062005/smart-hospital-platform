package org.shp.audit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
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
import java.util.function.Consumer;
import javax.crypto.spec.SecretKeySpec;
import org.bson.Document;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.shp.audit.app.BreakGlassReviewService;
import org.shp.audit.domain.PatientAccessLogEntry;
import org.shp.audit.infra.AuditSpool;
import org.shp.audit.infra.MongoBreakGlassReviewStore;
import org.shp.audit.infra.MongoPatientAccessLogStore;
import org.shp.audit.infra.PractitionerDirectoryClient;
import org.shp.data.mongo.MongoMessaging;
import org.shp.events.CloudEvent;
import org.shp.events.CloudEvents;
import org.shp.events.audit.AuditRecord;
import org.shp.security.ShpAuthProperties;
import org.shp.security.ShpJwt;
import org.shp.web.auth.IdentityLink;
import org.shp.web.auth.IdentityLinkClient;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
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
import org.springframework.messaging.Message;
import org.springframework.messaging.support.MessageBuilder;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mongodb.MongoDBContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * End-to-end verification of AC-AL.1, A7 ({@code GET /api/v1/audit/my-access-log}), and A8 ({@code
 * GET /internal/v1/patients/{id}/access-log}) over the real message consumer, MongoDB, and HTTP.
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {
      "shp.auth.authority=https://idp.test/realms/shp",
      "shp.auth.audience=svc-audit",
      "shp.audit-blob.instance=pal-it",
      "shp.patient-access-log.backfill-enabled=false"
    })
@Import(PatientAccessLogApiTest.Fakes.class)
@Testcontainers
class PatientAccessLogApiTest {

  @Container @ServiceConnection static final MongoDBContainer DB = AuditTestContainers.mongo();

  private static final byte[] KEY = randomKey();
  private static final JsonMapper JSON = JsonMapper.builder().build();

  private static final String PATIENT_A_SUB = "synthetic-patient-a";
  private static final String PATIENT_A_ID =
      UUID.nameUUIDFromBytes(PATIENT_A_SUB.getBytes(StandardCharsets.UTF_8)).toString();
  private static final String PATIENT_B_SUB = "synthetic-patient-b";
  private static final String PATIENT_B_ID =
      UUID.nameUUIDFromBytes(PATIENT_B_SUB.getBytes(StandardCharsets.UTF_8)).toString();
  private static final String DOCTOR_ID = "0192f8a4-6c1e-7b2a-9f00-1a2b3c4d5e99";

  @Autowired Environment env;
  @Autowired MongoTemplate mongo;
  @Autowired MongoPatientAccessLogStore accessLogStore;
  @Autowired MongoBreakGlassReviewStore reviewStore;
  @Autowired BreakGlassReviewService reviewService;
  @Autowired Clock clock;

  @Autowired
  @Qualifier("auditEvents")
  Consumer<Message<byte[]>> consumer;

  @TestConfiguration
  static class Fakes {

    @Bean
    @Primary
    IdentityLinkClient testLinks() {
      return subject ->
          Optional.of(
              new IdentityLink(
                  subject.startsWith("synthetic-patient") ? "Patient" : "Practitioner",
                  UUID.nameUUIDFromBytes(subject.getBytes(StandardCharsets.UTF_8)).toString(),
                  false));
    }

    @Bean
    @Primary
    PractitionerDirectoryClient testPractitioners() {
      return id ->
          DOCTOR_ID.equals(id)
              ? Optional.of(
                  new PractitionerDirectoryClient.Summary("BS. Nguyen Minh Anh", "Cardiology"))
              : Optional.empty();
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
    mongo.remove(new Query(), MongoPatientAccessLogStore.COLLECTION);
    mongo.remove(new Query(), MongoBreakGlassReviewStore.COLLECTION);
    mongo.remove(new Query(), AuditSpool.SPOOL);
    mongo.remove(new Query(), MongoMessaging.INBOX);
    mongo.remove(new Query(), MongoMessaging.OUTBOX);
  }

  @Test
  void doctorAccessAppearsForPatientThroughRealMessagePathAndIsIdempotent() throws Exception {
    UUID eventId = UUID.randomUUID();
    Instant accessedAt =
        clock.instant().minusSeconds(5).truncatedTo(java.time.temporal.ChronoUnit.MILLIS);

    CloudEvent event =
        auditEvent(
            eventId,
            accessedAt,
            "clinical",
            "read",
            "success",
            "doctor",
            "Practitioner/" + DOCTOR_ID,
            PATIENT_A_ID,
            "Encounter/enc-1",
            "TREAT",
            null);

    // Deliver twice through the real message consumer: must be idempotent.
    deliver(event);
    deliver(event);

    // Also deliver another patient's event and a denied event: neither must appear for Patient A.
    deliver(
        auditEvent(
            UUID.randomUUID(),
            accessedAt.plusSeconds(1),
            "clinical",
            "read",
            "success",
            "doctor",
            "Practitioner/" + DOCTOR_ID,
            PATIENT_B_ID,
            "Patient/" + PATIENT_B_ID,
            "TREAT",
            null));
    deliver(
        auditEvent(
            UUID.randomUUID(),
            accessedAt.plusSeconds(2),
            "clinical",
            "read",
            "denied",
            "doctor",
            "Practitioner/" + DOCTOR_ID,
            PATIENT_A_ID,
            "Patient/" + PATIENT_A_ID,
            "TREAT",
            "no-care-relationship"));

    var response = get("/api/v1/audit/my-access-log", userToken(PATIENT_A_SUB, "patient"));
    assertThat(response.statusCode()).isEqualTo(200);
    assertThat(response.headers().firstValue("Cache-Control")).contains("no-store");

    JsonNode body = JSON.readTree(response.body());
    JsonNode items = body.path("items");
    assertThat(items.size()).isEqualTo(1);
    assertThat(body.path("nextCursor").isNull()).isTrue();

    JsonNode item = items.get(0);
    assertThat(Instant.parse(item.path("occurredAt").asString())).isEqualTo(accessedAt);
    assertThat(item.path("actorRole").asString()).isEqualTo("doctor");
    assertThat(item.path("actorName").asString()).isEqualTo("BS. Nguyen Minh Anh");
    assertThat(item.path("department").asString()).isEqualTo("Cardiology");
    assertThat(item.path("action").asString()).isEqualTo("read");
    assertThat(item.path("purposeOfUse").asString()).isEqualTo("TREAT");
    assertThat(item.path("emergencyAccess").asBoolean()).isFalse();
    assertThat(item.path("dpoReviewStatus").isNull()).isTrue();

    // Forbidden fields must never be present in the response body.
    assertThat(response.body())
        .doesNotContain(
            "198.51.100",
            "SyntheticAgent",
            "no-care-relationship",
            "doctor-sub-1",
            "Encounter/enc-1");

    // Verify read audit record was emitted for PatientAccessLog.
    await()
        .atMost(Duration.ofSeconds(5))
        .untilAsserted(() -> {
          List<Document> auditDocs =
              mongo.find(
                  Query.query(Criteria.where("eventType").is("shp.audit.recorded.v1")),
                  Document.class,
                  MongoMessaging.OUTBOX);
          assertThat(auditDocs)
              .anySatisfy(doc -> {
                String json = doc.get("payload", Document.class).toJson();
                assertThat(json).contains("PatientAccessLog");
                assertThat(json).contains("PATRQT");
              });
        });
  }

  @Test
  void emergencyAccessShowsPendingThenReviewedAfterDpoAcknowledges() throws Exception {
    UUID bgEventId = UUID.randomUUID();
    Instant bgAt = clock.instant().minusSeconds(30);

    deliver(
        auditEvent(
            bgEventId,
            bgAt,
            "clinical",
            "break-glass-start",
            "success",
            "doctor",
            "Practitioner/" + DOCTOR_ID,
            PATIENT_A_ID,
            "Patient/" + PATIENT_A_ID,
            "ETREAT",
            "Confidential emergency reason that must never be shown to patient"));

    var beforeReview = get("/api/v1/audit/my-access-log", userToken(PATIENT_A_SUB, "patient"));
    assertThat(beforeReview.statusCode()).isEqualTo(200);
    JsonNode itemBefore = JSON.readTree(beforeReview.body()).path("items").get(0);
    assertThat(itemBefore.path("emergencyAccess").asBoolean()).isTrue();
    assertThat(itemBefore.path("purposeOfUse").asString()).isEqualTo("ETREAT");
    assertThat(itemBefore.path("dpoReviewStatus").asString()).isEqualTo("pending");
    assertThat(beforeReview.body()).doesNotContain("Confidential emergency reason");

    reviewService.acknowledge(bgEventId.toString(), "justified", "Reviewed by DPO", "dpo-sub");

    var afterReview = get("/api/v1/audit/my-access-log", userToken(PATIENT_A_SUB, "patient"));
    assertThat(afterReview.statusCode()).isEqualTo(200);
    JsonNode itemAfter = JSON.readTree(afterReview.body()).path("items").get(0);
    assertThat(itemAfter.path("dpoReviewStatus").asString()).isEqualTo("reviewed");
    assertThat(afterReview.body()).doesNotContain("Reviewed by DPO");
  }

  @Test
  void rejectsPatientIdOverrideAndNonPatientRoles() throws Exception {
    var overrideResp =
        get(
            "/api/v1/audit/my-access-log?patientId=" + PATIENT_B_ID,
            userToken(PATIENT_A_SUB, "patient"));
    assertThat(overrideResp.statusCode()).isEqualTo(400);
    assertThat(JSON.readTree(overrideResp.body()).path("code").asString())
        .isEqualTo("unsupported-parameter");

    for (String role : List.of("doctor", "nurse", "admin", "dpo")) {
      var denied = get("/api/v1/audit/my-access-log", userToken("staff-" + role, role));
      assertThat(denied.statusCode()).isEqualTo(403);
    }

    var unauth = get("/api/v1/audit/my-access-log", null);
    assertThat(unauth.statusCode()).isEqualTo(401);
  }

  @Test
  void supportsKeysetPagingAndFiltersOlderThan365Days() throws Exception {
    Instant now = clock.instant();
    for (int i = 0; i < 3; i++) {
      accessLogStore.add(
          new PatientAccessLogEntry(
              "ev-" + i,
              PATIENT_A_ID,
              now.minusSeconds(10L * (3 - i)),
              "doctor",
              "Practitioner/" + DOCTOR_ID,
              "read",
              "TREAT",
              false));
    }
    // Older than 365 days must not be returned.
    accessLogStore.add(
        new PatientAccessLogEntry(
            "ev-old",
            PATIENT_A_ID,
            now.minus(Duration.ofDays(366)),
            "doctor",
            "Practitioner/" + DOCTOR_ID,
            "read",
            "TREAT",
            false));

    var page1Resp = get("/api/v1/audit/my-access-log?limit=2", userToken(PATIENT_A_SUB, "patient"));
    assertThat(page1Resp.statusCode()).isEqualTo(200);
    JsonNode page1 = JSON.readTree(page1Resp.body());
    assertThat(page1.path("items").size()).isEqualTo(2);
    String cursor = page1.path("nextCursor").asString();
    assertThat(cursor).isNotBlank();

    var page2Resp =
        get(
            "/api/v1/audit/my-access-log?limit=2&cursor=" + cursor,
            userToken(PATIENT_A_SUB, "patient"));
    assertThat(page2Resp.statusCode()).isEqualTo(200);
    JsonNode page2 = JSON.readTree(page2Resp.body());
    assertThat(page2.path("items").size()).isEqualTo(1);
    assertThat(page2.path("nextCursor").isNull()).isTrue();

    var badCursor =
        get(
            "/api/v1/audit/my-access-log?cursor=not-a-valid-cursor",
            userToken(PATIENT_A_SUB, "patient"));
    assertThat(badCursor.statusCode()).isEqualTo(400);

    // Verify TTL index is created on patient_access_log.
    var indexes = mongo.indexOps(MongoPatientAccessLogStore.COLLECTION).getIndexInfo();
    assertThat(indexes).anyMatch(ix -> "ix_patient_access_log_ttl".equals(ix.getName()));
    assertThat(indexes).anyMatch(ix -> "ix_patient_access_log_patient_time".equals(ix.getName()));
  }

  @Test
  void internalEndpointAllowsSvcClinicalAndRejectsOthers() throws Exception {
    Instant now = clock.instant().minusSeconds(15);
    accessLogStore.add(
        new PatientAccessLogEntry(
            "ev-int-1",
            PATIENT_A_ID,
            now,
            "doctor",
            "Practitioner/" + DOCTOR_ID,
            "read",
            "TREAT",
            false));

    String path = "/internal/v1/patients/" + PATIENT_A_ID + "/access-log?limit=10";

    var ok = get(path, serviceToken("svc-clinical", "svc-audit", List.of("internal.audit")));
    assertThat(ok.statusCode()).isEqualTo(200);
    JsonNode body = JSON.readTree(ok.body());
    assertThat(body.path("items").size()).isEqualTo(1);
    assertThat(body.path("items").get(0).path("actorName").asString())
        .isEqualTo("BS. Nguyen Minh Anh");
    assertThat(body.path("items").get(0).path("department").asString()).isEqualTo("Cardiology");

    var wrongCaller = get(path, serviceToken("svc-ai", "svc-audit", List.of("internal.audit")));
    assertThat(wrongCaller.statusCode()).isEqualTo(403);

    var wrongRole =
        get(path, serviceToken("svc-clinical", "svc-audit", List.of("internal.clinical")));
    assertThat(wrongRole.statusCode()).isEqualTo(403);

    var userTok = get(path, userToken(PATIENT_A_SUB, "patient"));
    assertThat(userTok.statusCode()).isEqualTo(403);

    var noTok = get(path, null);
    assertThat(noTok.statusCode()).isEqualTo(401);
  }

  private void deliver(CloudEvent event) {
    byte[] payload = CloudEvents.toJson(event).getBytes(StandardCharsets.UTF_8);
    consumer.accept(MessageBuilder.withPayload(payload).build());
  }

  private static CloudEvent auditEvent(
      UUID eventId,
      Instant occurredAt,
      String service,
      String action,
      String outcome,
      String role,
      String fhirUser,
      String patientId,
      String resource,
      String purposeOfUse,
      String reason) {
    AuditRecord record =
        new AuditRecord(
            eventId,
            occurredAt,
            service,
            action,
            outcome,
            new AuditRecord.Actor("doctor-sub-1", role, fhirUser),
            null,
            null,
            UUID.fromString(patientId),
            resource,
            purposeOfUse,
            reason,
            "0123456789abcdef0123456789abcdef",
            new AuditRecord.Client("198.51.100.0", "SyntheticAgent/1.0"));
    return record.toCloudEvent(Clock.fixed(occurredAt, java.time.ZoneOffset.UTC));
  }

  private HttpResponse<String> get(String path, String token) throws Exception {
    int port = env.getRequiredProperty("local.server.port", Integer.class);
    var builder = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).GET();
    if (token != null) {
      builder.header("Authorization", "Bearer " + token);
    }
    return HttpClient.newHttpClient().send(builder.build(), HttpResponse.BodyHandlers.ofString());
  }

  private String userToken(String subject, String role) throws Exception {
    Instant now = clock.instant();
    var claims =
        new JWTClaimsSet.Builder()
            .issuer("https://idp.test/realms/shp")
            .subject(subject)
            .audience("shp-api")
            .issueTime(Date.from(now))
            .expirationTime(Date.from(now.plusSeconds(300)))
            .claim("roles", List.of(role))
            .claim("amr", List.of("pwd", "mfa"))
            .build();
    var jwt = new SignedJWT(new JWSHeader(JWSAlgorithm.HS256), claims);
    jwt.sign(new MACSigner(KEY));
    return jwt.serialize();
  }

  private String serviceToken(String azp, String aud, List<String> roles) throws Exception {
    Instant now = clock.instant();
    var claims =
        new JWTClaimsSet.Builder()
            .issuer("https://idp.test/realms/shp")
            .subject("service-account-" + azp)
            .audience(aud)
            .issueTime(Date.from(now))
            .expirationTime(Date.from(now.plusSeconds(300)))
            .claim("azp", azp)
            .claim("roles", roles)
            .build();
    var jwt = new SignedJWT(new JWSHeader(JWSAlgorithm.HS256), claims);
    jwt.sign(new MACSigner(KEY));
    return jwt.serialize();
  }

  private static byte[] randomKey() {
    byte[] k = new byte[32];
    new SecureRandom().nextBytes(k);
    return k;
  }
}
