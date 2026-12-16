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
import javax.crypto.spec.SecretKeySpec;
import org.bson.Document;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.shp.audit.domain.BreakGlassReview;
import org.shp.audit.infra.MongoBreakGlassReviewStore;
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
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mongodb.MongoDBContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** AUD-07 / A5 over real HTTP, JWT authorization and MongoDB. */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {"shp.auth.authority=https://idp.test/realms/shp", "shp.auth.audience=shp-api"})
@Import(BreakGlassReviewApiTest.Fakes.class)
@Testcontainers
class BreakGlassReviewApiTest {

  @Container @ServiceConnection static final MongoDBContainer DB = AuditTestContainers.mongo();

  private static final byte[] KEY = randomKey();

  private static final JsonMapper JSON = JsonMapper.builder().build();

  private static final Instant NOW = Instant.parse("2026-12-12T15:00:00Z");

  private static final String PATIENT = "0192f8a4-6c1e-7b2a-9f00-1a2b3c4d5e02";

  private static final String REASON = "Synthetic emergency access reason for testing.";

  private static final String PATH = "/api/v1/audit/break-glass";

  @Autowired Environment env;
  @Autowired MongoTemplate mongo;
  @Autowired MongoBreakGlassReviewStore store;

  private String reviewId;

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
    mongo.remove(new Query(), MongoBreakGlassReviewStore.COLLECTION);

    reviewId = UUID.randomUUID().toString();

    store.add(review(reviewId, NOW));
  }

  @Test
  void dpoCanReadPendingReviewAndReason() throws Exception {
    String subject = subject("dpo");

    var response = get(token(subject, "dpo"), "");

    assertThat(response.statusCode()).isEqualTo(200);

    JsonNode items = json(response).path("items");

    assertThat(items.size()).isEqualTo(1);

    JsonNode item = items.get(0);

    assertThat(item.path("id").asString()).isEqualTo(reviewId);

    assertThat(item.path("patientId").asString()).isEqualTo(PATIENT);

    assertThat(item.path("reason").asString()).isEqualTo(REASON);

    assertThat(item.path("status").asString()).isEqualTo("new");

    assertAudit(subject, "success");
  }

  @Test
  void adminCanReadButCannotSeeReason() throws Exception {
    String subject = subject("admin");

    var response = get(token(subject, "admin"), "");

    assertThat(response.statusCode()).isEqualTo(200);

    JsonNode item = json(response).path("items").get(0);

    assertThat(item.path("id").asString()).isEqualTo(reviewId);

    assertThat(item.has("reason")).isFalse();
    assertThat(response.body()).doesNotContain(REASON);

    assertAudit(subject, "success");
  }

  @Test
  void adminWithDpoRoleUsesRestrictedView() throws Exception {
    String subject = subject("admin");

    var response = get(token(subject, "admin", "dpo"), "");

    assertThat(response.statusCode()).isEqualTo(200);

    assertThat(json(response).path("items").get(0).has("reason")).isFalse();

    assertThat(response.body()).doesNotContain(REASON);

    assertAudit(subject, "success");
  }

  @Test
  void dpoWithAdminRoleUsesRestrictedView() throws Exception {
    String subject = subject("dpo");

    var response = get(token(subject, "dpo", "admin"), "");

    assertThat(response.statusCode()).isEqualTo(200);

    assertThat(json(response).path("items").get(0).has("reason")).isFalse();

    assertThat(response.body()).doesNotContain(REASON);

    assertAudit(subject, "success");
  }

  @Test
  void doctorIsForbiddenAndDenialIsAudited() throws Exception {
    assertForbidden("doctor");
  }

  @Test
  void nurseIsForbiddenAndDenialIsAudited() throws Exception {
    assertForbidden("nurse");
  }

  @Test
  void patientIsForbiddenAndDenialIsAudited() throws Exception {
    assertForbidden("patient");
  }

  @Test
  void anonymousCallerIsUnauthenticated() throws Exception {
    var response = get(null, "");

    assertThat(response.statusCode()).isEqualTo(401);
    assertThat(response.body()).doesNotContain(REASON);
  }

  @Test
  void invalidTokenIsUnauthenticated() throws Exception {
    var response = get("invalid-token", "");

    assertThat(response.statusCode()).isEqualTo(401);
    assertThat(response.body()).doesNotContain(REASON);
  }

  @Test
  void acknowledgedReviewsAreNotReturned() throws Exception {
    store.acknowledge(reviewId, "justified", "Reviewed", "dpo-demo", NOW.plusSeconds(60));

    var response = get(token(subject("dpo"), "dpo"), "");

    assertThat(response.statusCode()).isEqualTo(200);

    assertThat(json(response).path("items").size()).isZero();
  }

  @Test
  void pendingReviewsAreOrderedByOccurrence() throws Exception {
    String older = UUID.randomUUID().toString();
    String newer = UUID.randomUUID().toString();

    store.add(review(older, NOW.minusSeconds(60)));
    store.add(review(newer, NOW.plusSeconds(60)));

    var response = get(token(subject("dpo"), "dpo"), "");

    assertThat(response.statusCode()).isEqualTo(200);

    JsonNode items = json(response).path("items");

    assertThat(items.size()).isEqualTo(3);
    assertThat(items.get(0).path("id").asString()).isEqualTo(newer);
    assertThat(items.get(1).path("id").asString()).isEqualTo(reviewId);
    assertThat(items.get(2).path("id").asString()).isEqualTo(older);
  }

  @Test
  void requestedLimitIsApplied() throws Exception {
    String newer = UUID.randomUUID().toString();

    store.add(review(newer, NOW.plusSeconds(60)));

    var response = get(token(subject("dpo"), "dpo"), "?limit=1");

    assertThat(response.statusCode()).isEqualTo(200);

    JsonNode items = json(response).path("items");

    assertThat(items.size()).isEqualTo(1);

    assertThat(items.get(0).path("id").asString()).isEqualTo(newer);
  }

  @Test
  void excessiveLimitReturns400AndIsAudited() throws Exception {
    String subject = subject("dpo");

    var response = get(token(subject, "dpo"), "?limit=201");

    assertThat(response.statusCode()).isEqualTo(400);

    assertThat(json(response).path("code").asString()).isEqualTo("validation-failed");

    assertAudit(subject, "error");
  }

  @Test
  void zeroLimitReturns400AndIsAudited() throws Exception {
    String subject = subject("dpo");

    var response = get(token(subject, "dpo"), "?limit=0");

    assertThat(response.statusCode()).isEqualTo(400);

    assertAudit(subject, "error");
  }

  @Test
  void negativeLimitReturns400() throws Exception {
    var response = get(token(subject("dpo"), "dpo"), "?limit=-1");

    assertThat(response.statusCode()).isEqualTo(400);
  }

  @Test
  void auditResponsesMustNotBeCached() throws Exception {
    var response = get(token(subject("dpo"), "dpo"), "");

    assertThat(response.statusCode()).isEqualTo(200);

    assertThat(response.headers().firstValue("Cache-Control").orElse("")).contains("no-store");
  }

  @Test
  void dpoCanAcknowledgeReview() throws Exception {
    String subject = subject("dpo");

    var response =
        put(token(subject, "dpo"), reviewId, "justified", "Emergency access was appropriate");

    assertThat(response.statusCode()).isEqualTo(200);

    JsonNode body = json(response);

    assertThat(body.path("id").asString()).isEqualTo(reviewId);

    assertThat(body.path("status").asString()).isEqualTo("acknowledged");

    assertThat(body.path("decision").asString()).isEqualTo("justified");

    assertThat(body.path("reviewedBy").asString()).isEqualTo(subject);

    assertThat(body.path("reviewedAt").asString()).isNotBlank();

    var saved = store.find(reviewId).orElseThrow();

    assertThat(saved.status()).isEqualTo("acknowledged");
    assertThat(saved.decision()).isEqualTo("justified");
    assertThat(saved.reviewedBy()).isEqualTo(subject);
    assertThat(saved.note()).isEqualTo("Emergency access was appropriate");

    assertThat(response.headers().firstValue("Cache-Control").orElse("")).contains("no-store");

    assertReviewAudit(subject, "success", "Emergency access was appropriate");
  }

  @Test
  void dpoCanMarkReviewUnjustified() throws Exception {
    String subject = subject("dpo");

    var response =
        put(token(subject, "dpo"), reviewId, "unjustified", "Insufficient justification");

    assertThat(response.statusCode()).isEqualTo(200);

    var saved = store.find(reviewId).orElseThrow();

    assertThat(saved.decision()).isEqualTo("unjustified");
    assertThat(saved.status()).isEqualTo("acknowledged");

    assertReviewAudit(subject, "success", "Insufficient justification");
  }

  @Test
  void adminCannotAcknowledgeReview() throws Exception {
    assertPutForbidden("admin");
  }

  @Test
  void doctorCannotAcknowledgeReview() throws Exception {
    assertPutForbidden("doctor");
  }

  @Test
  void nurseCannotAcknowledgeReview() throws Exception {
    assertPutForbidden("nurse");
  }

  @Test
  void patientCannotAcknowledgeReview() throws Exception {
    assertPutForbidden("patient");
  }

  @Test
  void anonymousCallerCannotAcknowledgeReview() throws Exception {

    var response = put(null, reviewId, "justified", "Reviewed");

    assertThat(response.statusCode()).isEqualTo(401);

    assertThat(store.find(reviewId).orElseThrow().status()).isEqualTo("new");
  }

  @Test
  void invalidTokenCannotAcknowledgeReview() throws Exception {

    var response = put("invalid-token", reviewId, "justified", "Reviewed");

    assertThat(response.statusCode()).isEqualTo(401);

    assertThat(store.find(reviewId).orElseThrow().status()).isEqualTo("new");
  }

  @Test
  void invalidDecisionReturns400() throws Exception {
    String subject = subject("dpo");

    var response = put(token(subject, "dpo"), reviewId, "invalid", "Reviewed");

    assertThat(response.statusCode()).isEqualTo(400);

    assertThat(store.find(reviewId).orElseThrow().status()).isEqualTo("new");

    assertReviewAudit(subject, "error", null);
  }

  @Test
  void missingNoteReturns400() throws Exception {
    String subject = subject("dpo");

    var response = put(token(subject, "dpo"), reviewId, "justified", null);

    assertThat(response.statusCode()).isEqualTo(400);

    assertThat(store.find(reviewId).orElseThrow().status()).isEqualTo("new");

    assertReviewAudit(subject, "error", null);
  }

  @Test
  void blankNoteReturns400() throws Exception {
    var response = put(token(subject("dpo"), "dpo"), reviewId, "justified", "   ");

    assertThat(response.statusCode()).isEqualTo(400);

    assertThat(store.find(reviewId).orElseThrow().status()).isEqualTo("new");
  }

  @Test
  void unknownReviewReturns404() throws Exception {
    String subject = subject("dpo");

    var response =
        put(token(subject, "dpo"), UUID.randomUUID().toString(), "justified", "Reviewed");

    assertThat(response.statusCode()).isEqualTo(404);

    assertReviewAudit(subject, "error", null);
  }

  @Test
  void secondAcknowledgementWithStaleVersionReturns412() throws Exception {

    var first = put(token(subject("dpo"), "dpo"), reviewId, "justified", "First decision");

    assertThat(first.statusCode()).isEqualTo(200);

    String secondSubject = subject("dpo");

    var second = put(token(secondSubject, "dpo"), reviewId, "unjustified", "Second decision");

    assertThat(second.statusCode()).isEqualTo(412);

    var saved = store.find(reviewId).orElseThrow();

    assertThat(saved.decision()).isEqualTo("justified");
    assertThat(saved.note()).isEqualTo("First decision");

    assertReviewAudit(secondSubject, "error", "Second decision");
  }

  @Test
  void concurrentHttpReviewsAllowOnlyOneWinner() throws Exception {

    var ready = new java.util.concurrent.CountDownLatch(2);
    var start = new java.util.concurrent.CountDownLatch(1);

    String firstSubject = subject("dpo");
    String secondSubject = subject("dpo");

    try (var executor = java.util.concurrent.Executors.newFixedThreadPool(2)) {

      var first =
          executor.submit(() -> {
            ready.countDown();
            start.await();

            return put(token(firstSubject, "dpo"), reviewId, "justified", "First decision");
          });

      var second =
          executor.submit(() -> {
            ready.countDown();
            start.await();

            return put(token(secondSubject, "dpo"), reviewId, "unjustified", "Second decision");
          });

      boolean bothReady = ready.await(5, java.util.concurrent.TimeUnit.SECONDS);

      start.countDown();

      assertThat(bothReady).isTrue();

      var a = first.get(20, java.util.concurrent.TimeUnit.SECONDS);

      var b = second.get(20, java.util.concurrent.TimeUnit.SECONDS);

      assertThat(List.of(a.statusCode(), b.statusCode())).containsExactlyInAnyOrder(200, 412);

      var saved = store.find(reviewId).orElseThrow();

      assertThat(saved.status()).isEqualTo("acknowledged");

      if (a.statusCode() == 200) {
        assertThat(saved.reviewedBy()).isEqualTo(firstSubject);

        assertThat(saved.decision()).isEqualTo("justified");
      } else {
        assertThat(saved.reviewedBy()).isEqualTo(secondSubject);

        assertThat(saved.decision()).isEqualTo("unjustified");
      }
    }
  }

  @Test
  void missingIfMatchReturns428() throws Exception {
    String subject = subject("dpo");

    var response = put(token(subject, "dpo"), reviewId, "justified", "Reviewed", null);

    assertThat(response.statusCode()).isEqualTo(428);
    assertThat(json(response).path("code").asString()).isEqualTo("precondition-required");

    assertThat(store.find(reviewId).orElseThrow().status()).isEqualTo("new");

    Query query =
        Query.query(
            Criteria.where("eventType")
                .is("shp.audit.recorded.v1")
                .and("payload.data.actor.subject")
                .is(subject));

    assertThat(mongo.count(query, MongoMessaging.OUTBOX)).isZero();
  }

  @Test
  void malformedIfMatchReturns412() throws Exception {
    for (String header : List.of("*", "\"1\"", "W/\"abc\"")) {
      var response = put(token(subject("dpo"), "dpo"), reviewId, "justified", "Reviewed", header);

      assertThat(response.statusCode()).isEqualTo(412);
      assertThat(json(response).path("code").asString()).isEqualTo("version-conflict");
    }

    assertThat(store.find(reviewId).orElseThrow().status()).isEqualTo("new");
  }

  @Test
  void wrongVersionReturns412WithoutUpdatingReview() throws Exception {

    String subject = subject("dpo");

    var response = put(token(subject, "dpo"), reviewId, "justified", "Reviewed", "W/\"2\"");

    assertThat(response.statusCode()).isEqualTo(412);

    assertThat(json(response).path("code").asString()).isEqualTo("version-conflict");

    var saved = store.find(reviewId).orElseThrow();

    assertThat(saved.status()).isEqualTo("new");
    assertThat(saved.version()).isEqualTo(1L);

    assertReviewAudit(subject, "error", "Reviewed");
  }

  @Test
  void acknowledgedReviewWithCurrentVersionReturns409() throws Exception {

    var first = put(token(subject("dpo"), "dpo"), reviewId, "justified", "Original decision");

    assertThat(first.statusCode()).isEqualTo(200);

    String subject = subject("dpo");

    var second = put(token(subject, "dpo"), reviewId, "unjustified", "Second decision", "W/\"2\"");

    assertThat(second.statusCode()).isEqualTo(409);

    assertThat(json(second).path("code").asString()).isEqualTo("invalid-state-transition");

    var saved = store.find(reviewId).orElseThrow();

    assertThat(saved.version()).isEqualTo(2L);
    assertThat(saved.decision()).isEqualTo("justified");
    assertThat(saved.note()).isEqualTo("Original decision");

    assertReviewAudit(subject, "error", "Second decision");
  }

  @Test
  void getReturnsCurrentReviewVersion() throws Exception {
    var response = get(token(subject("dpo"), "dpo"), "");

    assertThat(response.statusCode()).isEqualTo(200);

    assertThat(json(response).path("items").get(0).path("version").asLong()).isEqualTo(1L);
  }

  @Test
  void successfulPutReturnsNewVersionAndETag() throws Exception {

    var response = put(token(subject("dpo"), "dpo"), reviewId, "justified", "Reviewed");

    assertThat(response.statusCode()).isEqualTo(200);

    assertThat(json(response).path("version").asLong()).isEqualTo(2L);

    assertThat(response.headers().firstValue("ETag")).hasValue("W/\"2\"");

    assertThat(store.find(reviewId).orElseThrow().version()).isEqualTo(2L);
  }

  private void assertPutForbidden(String role) throws Exception {

    String subject = subject(role);

    var response = put(token(subject, role), reviewId, "justified", "Unauthorized review");

    assertThat(response.statusCode()).isEqualTo(403);

    assertThat(store.find(reviewId).orElseThrow().status()).isEqualTo("new");

    assertReviewAudit(subject, "denied", "Unauthorized review");
  }

  private void assertReviewAudit(String subject, String outcome, String privateNote) {

    Query query =
        Query.query(
            Criteria.where("eventType")
                .is("shp.audit.recorded.v1")
                .and("payload.data.service")
                .is("audit")
                .and("payload.data.actor.subject")
                .is(subject));

    await()
        .atMost(Duration.ofSeconds(10))
        .untilAsserted(() -> {
          List<Document> events = mongo.find(query, Document.class, MongoMessaging.OUTBOX);

          assertThat(events).hasSize(1);

          Document payload = events.getFirst().get("payload", Document.class);

          assertThat(EventSchemas.validate(CloudEvents.parse(payload.toJson()))).isEmpty();

          Document data = payload.get("data", Document.class);

          assertThat(data.getString("action")).isEqualTo("update");

          assertThat(data.getString("outcome")).isEqualTo(outcome);

          assertThat(data.getString("resource")).startsWith("Audit");

          assertThat(data.toJson()).doesNotContain(REASON);

          if (privateNote != null) {
            assertThat(data.toJson()).doesNotContain(privateNote);
          }
        });
  }

  private HttpResponse<String> put(String bearer, String id, String decision, String note)
      throws Exception {

    return put(bearer, id, decision, note, "W/\"1\"");
  }

  private HttpResponse<String> put(
      String bearer, String id, String decision, String note, String ifMatch) throws Exception {

    var body = new java.util.LinkedHashMap<String, Object>();

    body.put("decision", decision);
    body.put("note", note);

    URI uri =
        URI.create("http://localhost:" + env.getProperty("local.server.port") + PATH + "/" + id);

    var request =
        HttpRequest.newBuilder(uri)
            .header("Content-Type", "application/json")
            .PUT(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)));

    if (ifMatch != null) {
      request.header("If-Match", ifMatch);
    }

    if (bearer != null) {
      request.header("Authorization", "Bearer " + bearer);
    }

    try (var client = HttpClient.newHttpClient()) {
      return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }
  }

  private void assertForbidden(String role) throws Exception {
    String subject = subject(role);

    var response = get(token(subject, role), "");

    assertThat(response.statusCode()).isEqualTo(403);
    assertThat(response.body()).doesNotContain(REASON);

    assertAudit(subject, "denied");
  }

  private void assertAudit(String subject, String outcome) {

    Query query =
        Query.query(
            Criteria.where("eventType")
                .is("shp.audit.recorded.v1")
                .and("payload.data.service")
                .is("audit")
                .and("payload.data.actor.subject")
                .is(subject));

    await()
        .atMost(Duration.ofSeconds(10))
        .untilAsserted(() -> {
          List<Document> events = mongo.find(query, Document.class, MongoMessaging.OUTBOX);

          assertThat(events).hasSize(1);

          Document payload = events.getFirst().get("payload", Document.class);

          assertThat(EventSchemas.validate(CloudEvents.parse(payload.toJson()))).isEmpty();

          Document data = payload.get("data", Document.class);

          assertThat(data.getString("outcome")).isEqualTo(outcome);

          assertThat(data.getString("resource")).startsWith("Audit");

          assertThat(data.toJson()).doesNotContain(REASON);
        });
  }

  private HttpResponse<String> get(String bearer, String suffix) throws Exception {

    URI uri =
        URI.create("http://localhost:" + env.getProperty("local.server.port") + PATH + suffix);

    var request = HttpRequest.newBuilder(uri).GET();

    if (bearer != null) {
      request.header("Authorization", "Bearer " + bearer);
    }

    try (var client = HttpClient.newHttpClient()) {
      return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }
  }

  private static JsonNode json(HttpResponse<String> response) {
    return JSON.readTree(response.body());
  }

  private static String subject(String role) {
    return "synthetic-" + role + "-" + UUID.randomUUID();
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

  private static BreakGlassReview review(String id, Instant occurredAt) {

    return new BreakGlassReview(
        id,
        PATIENT,
        "synthetic-doctor",
        "Practitioner/doctor-demo",
        REASON,
        occurredAt,
        "new",
        null,
        null,
        null,
        null);
  }
}
