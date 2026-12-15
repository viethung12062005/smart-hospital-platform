package org.shp.audit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import javax.crypto.spec.SecretKeySpec;
import org.bson.Document;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.shp.audit.domain.AuditQuery;
import org.shp.audit.domain.AuditQueryCursor;
import org.shp.audit.infra.AuditQueryBackend;
import org.shp.data.mongo.MongoMessaging;
import org.shp.events.CloudEvents;
import org.shp.events.EventSchemas;
import org.shp.security.ShpAuthProperties;
import org.shp.security.ShpJwt;
import org.shp.web.auth.IdentityLink;
import org.shp.web.auth.IdentityLinkClient;
import org.shp.web.errors.ShpException;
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

/** A1 over real HTTP, JWT authorization and the MongoDB audit outbox. */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {"shp.auth.authority=https://idp.test/realms/shp", "shp.auth.audience=shp-api"})
@Import(AuditQueryApiTest.Fakes.class)
@Testcontainers
class AuditQueryApiTest {

  @Container @ServiceConnection static final MongoDBContainer DB = AuditTestContainers.mongo();

  private static final byte[] KEY = randomKey();

  private static final JsonMapper JSON = JsonMapper.builder().build();

  private static final String PATIENT = "0192f8a4-6c1e-7b2a-9f00-1a2b3c4d5e02";

  private static final String REASON = "Synthetic emergency access";

  /** Bound for the asynchronous audit outbox writes (same budget as the former polling loops). */
  private static final Duration AUDIT_WAIT = Duration.ofSeconds(5);

  private static final Duration AUDIT_POLL = Duration.ofMillis(25);

  private static final String RANGE = "from=2026-11-01T00:00:00Z&to=2026-11-30T00:00:00Z";

  private static final String TIME = "2026-11-18T10:15:00Z";

  private static final AtomicInteger CALLS = new AtomicInteger();

  private static final AtomicReference<AuditQuery> LAST_QUERY = new AtomicReference<>();

  private static final AtomicReference<AuditQueryCursor.Position> LAST_POSITION =
      new AtomicReference<>();

  private static final AtomicReference<List<Map<String, Object>>> ROWS =
      new AtomicReference<>(List.of());

  private static final AtomicReference<Boolean> FAILING = new AtomicReference<>(false);

  @TestConfiguration
  static class Fakes {

    @Bean
    @Primary
    IdentityLinkClient testLinks() {
      return subject ->
          Optional.of(
              new IdentityLink(
                  subject.equals("synthetic-patient") ? "Patient" : "Practitioner",
                  java.util
                      .UUID
                      .nameUUIDFromBytes(subject.getBytes(StandardCharsets.UTF_8))
                      .toString(),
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

    @Bean
    @Primary
    AuditQueryBackend testQueryBackend() {
      return (query, position) -> {
        CALLS.incrementAndGet();

        LAST_QUERY.set(query);
        LAST_POSITION.set(position);

        if (FAILING.get()) {
          throw new ShpException("dependency-unavailable");
        }

        return ROWS.get();
      };
    }
  }

  @Autowired Environment env;

  @Autowired MongoTemplate mongo;

  @BeforeEach
  void reset() {
    CALLS.set(0);
    LAST_QUERY.set(null);
    LAST_POSITION.set(null);
    FAILING.set(false);

    ROWS.set(List.of(row(1)));

    mongo.remove(new Query(), MongoMessaging.OUTBOX);
  }

  private static byte[] randomKey() {
    byte[] key = new byte[32];

    new SecureRandom().nextBytes(key);

    return key;
  }

  private static String token(String... roles) {
    try {
      Instant now = Instant.now();

      var claims =
          new JWTClaimsSet.Builder()
              .issuer("https://idp.test/realms/shp")
              .subject("synthetic-" + roles[0])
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

  private HttpResponse<String> get(String bearer, String parameters) throws Exception {

    String url =
        "http://localhost:" + env.getProperty("local.server.port") + "/api/v1/audit/events";

    if (parameters != null && !parameters.isBlank()) {
      url += "?" + parameters;
    }

    var request = HttpRequest.newBuilder(URI.create(url)).GET();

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

  private static String id(int number) {
    return "00000000-0000-0000-0000-%012d".formatted(number);
  }

  private static Map<String, Object> row(int number) {
    Map<String, Object> row = new LinkedHashMap<>();

    row.put("EventId", id(number));
    row.put("TimeGenerated", TIME);
    row.put("Service", "clinical");
    row.put("Action", "read");
    row.put("Outcome", "success");
    row.put("ActorSubject", "synthetic-doctor");
    row.put("ActorRole", "doctor");
    row.put("ActorFhirUser", "Practitioner/synthetic-doctor");
    row.put("PatientId", PATIENT);
    row.put("Resource", "Patient");
    row.put("PurposeOfUse", "ETREAT");
    row.put("Reason", REASON);
    row.put("TraceId", "synthetic-trace");
    row.put("ClientIp", "10.1.2.x");

    return row;
  }

  /**
   * Wait for the shared interceptor's afterCompletion audit, which can finish after the HTTP
   * response reaches the client.
   */
  private List<Document> audits(String subject) {

    Query query =
        Query.query(
            Criteria.where("eventType")
                .is("shp.audit.recorded.v1")
                .and("payload.data.service")
                .is("audit")
                .and("payload.data.actor.subject")
                .is(subject));

    return await()
        .atMost(AUDIT_WAIT)
        .pollInterval(AUDIT_POLL)
        .until(
            () -> mongo.find(query, Document.class, MongoMessaging.OUTBOX),
            docs -> !docs.isEmpty());
  }

  private Document assertAudit(String subject, String outcome) throws Exception {

    var events = audits(subject);

    assertThat(events).hasSize(1);

    Document payload = events.getFirst().get("payload", Document.class);

    assertThat(EventSchemas.validate(CloudEvents.parse(payload.toJson()))).isEmpty();

    Document data = payload.get("data", Document.class);

    assertThat(data.getString("action")).isEqualTo("audit-query");

    assertThat(data.getString("outcome")).isEqualTo(outcome);

    assertThat(data.getString("resource")).startsWith("Audit");

    return data;
  }

  @Test
  void dpoCanReadAuditRecordsAndSeeTheReason() throws Exception {

    var response = get(token("dpo"), RANGE);

    assertThat(response.statusCode()).isEqualTo(200);

    var body = json(response);

    assertThat(body.path("items").size()).isEqualTo(1);

    assertThat(body.path("items").get(0).path("reason").asString()).isEqualTo(REASON);

    assertThat(body.path("nextCursor").isNull()).isTrue();

    assertAudit("synthetic-dpo", "success");
  }

  @Test
  void dpoCanFilterByAuditQueryAction() throws Exception {
    var response = get(token("dpo"), RANGE + "&action=audit-query");

    assertThat(response.statusCode()).isEqualTo(200);
    assertThat(LAST_QUERY.get().actions()).containsExactly("audit-query");
    assertAudit("synthetic-dpo", "success");
  }

  @Test
  void dpoCanFilterByRescheduleAction() throws Exception {
    var response = get(token("dpo"), RANGE + "&action=reschedule");

    assertThat(response.statusCode()).isEqualTo(200);
    assertThat(LAST_QUERY.get().actions()).containsExactly("reschedule");
    assertAudit("synthetic-dpo", "success");
  }

  @Test
  void adminCanReadButNeverReceivesReason() throws Exception {

    var response = get(token("admin"), RANGE);

    assertThat(response.statusCode()).isEqualTo(200);

    var item = json(response).path("items").get(0);

    assertThat(item.has("reason")).isFalse();

    assertThat(response.body()).doesNotContain(REASON);

    assertAudit("synthetic-admin", "success");
  }

  @Test
  void adminPatientFilterIsForbiddenAndAudited() throws Exception {

    var response = get(token("admin"), RANGE + "&patientId=" + PATIENT);

    assertThat(response.statusCode()).isEqualTo(403);

    assertThat(json(response).path("code").asString()).isEqualTo("forbidden");

    assertThat(CALLS.get()).isZero();

    assertPatientFilterDenied("synthetic-admin");
  }

  @Test
  void adminAndDpoPatientFilterIsForbiddenBeforeBackendAccess() throws Exception {

    var response = get(token("admin", "dpo"), RANGE + "&patientId=" + PATIENT);

    assertThat(response.statusCode()).isEqualTo(403);

    assertThat(json(response).path("code").asString()).isEqualTo("forbidden");

    assertThat(CALLS.get()).isZero();

    assertPatientFilterDenied("synthetic-admin");
  }

  private void assertPatientFilterDenied(String subject) throws Exception {

    Query denialQuery =
        Query.query(
            Criteria.where("eventType")
                .is("shp.audit.recorded.v1")
                .and("payload.data.service")
                .is("audit")
                .and("payload.data.actor.subject")
                .is(subject));

    await()
        .atMost(AUDIT_WAIT)
        .pollInterval(AUDIT_POLL)
        .until(() -> mongo.count(denialQuery, MongoMessaging.OUTBOX) >= 2);

    var events = mongo.find(denialQuery, Document.class, MongoMessaging.OUTBOX);

    assertThat(events).hasSize(2);

    for (var event : events) {
      assertThat(
              EventSchemas.validate(
                  CloudEvents.parse(event.get("payload", Document.class).toJson())))
          .isEmpty();
    }

    var records =
        events.stream()
            .map(event -> event.get("payload", Document.class).get("data", Document.class))
            .toList();

    assertThat(records)
        .extracting(record -> record.getString("outcome"))
        .containsExactlyInAnyOrder("denied", "error");

    assertThat(records)
        .allSatisfy(record -> {
          assertThat(record.getString("action")).isEqualTo("audit-query");
          assertThat(record.getString("resource")).startsWith("Audit");
          assertThat(record.getString("resource")).doesNotContain(PATIENT);
        });

    var denied =
        records.stream()
            .filter(record -> "denied".equals(record.getString("outcome")))
            .findFirst()
            .orElseThrow();

    assertThat(denied.getString("reason")).isEqualTo("role-not-allowed");

    assertThat(denied.getString("resource")).isEqualTo("Audit?patientId");

    assertThat(denied.get("patientId")).isNull();
  }

  @Test
  void dpoCanQueryByPatientAndActor() throws Exception {

    var response = get(token("dpo"), RANGE + "&patientId=" + PATIENT + "&actor=synthetic-doctor");

    assertThat(response.statusCode()).isEqualTo(200);

    assertThat(LAST_QUERY.get().patientId().toString()).isEqualTo(PATIENT);

    assertThat(LAST_QUERY.get().actor()).isEqualTo("synthetic-doctor");

    Query query =
        Query.query(
            Criteria.where("eventType")
                .is("shp.audit.recorded.v1")
                .and("payload.data.service")
                .is("audit")
                .and("payload.data.actor.subject")
                .is("synthetic-dpo"));

    await()
        .atMost(AUDIT_WAIT)
        .pollInterval(AUDIT_POLL)
        .until(() -> mongo.count(query, MongoMessaging.OUTBOX) >= 2);

    var events = mongo.find(query, Document.class, MongoMessaging.OUTBOX);

    assertThat(events).hasSize(2);

    for (var event : events) {
      assertThat(
              EventSchemas.validate(
                  CloudEvents.parse(event.get("payload", Document.class).toJson())))
          .isEmpty();
    }

    var records =
        events.stream()
            .map(event -> event.get("payload", Document.class).get("data", Document.class))
            .toList();

    assertThat(records)
        .allSatisfy(record -> {
          assertThat(record.getString("action")).isEqualTo("audit-query");
          assertThat(record.getString("outcome")).isEqualTo("success");
          assertThat(record.getString("resource")).doesNotContain(PATIENT, "synthetic-doctor");
        });

    var filterDecisionAudit =
        records.stream()
            .filter(record -> "Audit?patientId".equals(record.getString("resource")))
            .findFirst()
            .orElseThrow();

    assertThat(filterDecisionAudit.get("patientId")).isNull();

    assertThat(records)
        .anySatisfy(
            record -> assertThat(record.getString("resource")).contains("patientId", "actor"));
  }

  @Test
  void doctorIsForbiddenAndTheDenialIsAudited() throws Exception {

    var response = get(token("doctor"), RANGE);

    assertThat(response.statusCode()).isEqualTo(403);
    assertThat(CALLS.get()).isZero();

    assertAudit("synthetic-doctor", "denied");
  }

  @Test
  void nurseAndPatientAreForbidden() throws Exception {

    assertThat(get(token("nurse"), RANGE).statusCode()).isEqualTo(403);

    assertThat(get(token("patient"), RANGE).statusCode()).isEqualTo(403);

    assertThat(CALLS.get()).isZero();

    assertAudit("synthetic-nurse", "denied");
    assertAudit("synthetic-patient", "denied");
  }

  @Test
  void anonymousCallerIsUnauthenticated() throws Exception {

    assertThat(get(null, RANGE).statusCode()).isEqualTo(401);

    assertThat(CALLS.get()).isZero();
  }

  @Test
  void invalidTokenIsUnauthenticated() throws Exception {

    assertThat(get("invalid-token", RANGE).statusCode()).isEqualTo(401);

    assertThat(CALLS.get()).isZero();
  }

  @Test
  void missingFromReturns400AndIsAudited() throws Exception {

    var response = get(token("dpo"), "to=2026-11-30T00:00:00Z");

    assertThat(response.statusCode()).isEqualTo(400);

    assertThat(json(response).path("code").asString()).isEqualTo("validation-failed");

    assertThat(CALLS.get()).isZero();

    assertAudit("synthetic-dpo", "error");
  }

  @Test
  void missingToReturns400() throws Exception {

    var response = get(token("dpo"), "from=2026-11-01T00:00:00Z");

    assertThat(response.statusCode()).isEqualTo(400);
    assertThat(CALLS.get()).isZero();

    assertAudit("synthetic-dpo", "error");
  }

  @Test
  void aRangeOverNinetyDaysReturns400() throws Exception {

    var response = get(token("dpo"), "from=2026-08-01T00:00:00Z" + "&to=2026-11-30T00:00:00Z");

    assertThat(response.statusCode()).isEqualTo(400);
    assertThat(CALLS.get()).isZero();

    assertAudit("synthetic-dpo", "error");
  }

  @Test
  void exactlyNinetyDaysIsAccepted() throws Exception {

    var response = get(token("dpo"), "from=2026-09-01T00:00:00Z" + "&to=2026-11-30T00:00:00Z");

    assertThat(response.statusCode()).isEqualTo(200);
    assertThat(CALLS.get()).isEqualTo(1);

    assertAudit("synthetic-dpo", "success");
  }

  @Test
  void unsupportedParameterReturns400() throws Exception {

    var response = get(token("dpo"), RANGE + "&offset=100");

    assertThat(response.statusCode()).isEqualTo(400);

    assertThat(json(response).path("code").asString()).isEqualTo("unsupported-parameter");

    assertThat(CALLS.get()).isZero();

    assertAudit("synthetic-dpo", "error");
  }

  @Test
  void excessiveLimitReturns400() throws Exception {

    var response = get(token("dpo"), RANGE + "&limit=201");

    assertThat(response.statusCode()).isEqualTo(400);
    assertThat(CALLS.get()).isZero();

    assertAudit("synthetic-dpo", "error");
  }

  @Test
  void commaSeparatedFiltersArePassedToTheBackend() throws Exception {

    var response =
        get(
            token("dpo"),
            RANGE
                + "&action=read,search"
                + "&outcome=success,denied"
                + "&purposeOfUse=TREAT,ETREAT");

    assertThat(response.statusCode()).isEqualTo(200);

    var query = LAST_QUERY.get();

    assertThat(query.actions()).containsExactlyInAnyOrder("read", "search");

    assertThat(query.outcomes()).containsExactlyInAnyOrder("success", "denied");

    assertThat(query.purposes()).containsExactlyInAnyOrder("TREAT", "ETREAT");

    assertAudit("synthetic-dpo", "success");
  }

  @Test
  void aBackendFailureReturns503AndIsAudited() throws Exception {

    FAILING.set(true);

    var response = get(token("dpo"), RANGE);

    assertThat(response.statusCode()).isEqualTo(503);

    assertThat(json(response).path("code").asString()).isEqualTo("dependency-unavailable");

    assertAudit("synthetic-dpo", "error");
  }

  @Test
  void auditResponsesMustNotBeCached() throws Exception {

    var response = get(token("dpo"), RANGE);

    assertThat(response.statusCode()).isEqualTo(200);

    assertThat(response.headers().firstValue("Cache-Control").orElse("")).contains("no-store");

    assertAudit("synthetic-dpo", "success");
  }

  @Test
  void anEmptyResultReturnsAnEmptyPage() throws Exception {

    ROWS.set(List.of());

    var response = get(token("dpo"), RANGE);

    assertThat(response.statusCode()).isEqualTo(200);

    assertThat(json(response).path("items").size()).isZero();

    assertThat(json(response).path("nextCursor").isNull()).isTrue();

    assertAudit("synthetic-dpo", "success");
  }

  @Test
  void keysetCursorIsReturnedAndAcceptedOnTheNextPage() throws Exception {

    ROWS.set(List.of(row(3), row(2), row(1)));

    var first = get(token("dpo"), RANGE + "&limit=2");

    assertThat(first.statusCode()).isEqualTo(200);

    var body = json(first);

    assertThat(body.path("items").size()).isEqualTo(2);

    String cursor = body.path("nextCursor").asString();

    assertThat(cursor).isNotBlank();

    assertAudit("synthetic-dpo", "success");

    ROWS.set(List.of(row(1)));

    var second =
        get(
            token("dpo"),
            RANGE + "&limit=2&cursor=" + URLEncoder.encode(cursor, StandardCharsets.UTF_8));

    assertThat(second.statusCode()).isEqualTo(200);

    assertThat(json(second).path("items").size()).isEqualTo(1);

    assertThat(json(second).path("items").get(0).path("eventId").asString()).isEqualTo(id(1));

    assertThat(json(second).path("nextCursor").isNull()).isTrue();

    assertThat(LAST_POSITION.get().eventId().toString()).isEqualTo(id(2));

    // Wait for the audit of the second request as well.
    Query auditQuery =
        Query.query(
            Criteria.where("eventType")
                .is("shp.audit.recorded.v1")
                .and("payload.data.actor.subject")
                .is("synthetic-dpo"));

    await()
        .atMost(AUDIT_WAIT)
        .pollInterval(AUDIT_POLL)
        .until(() -> mongo.count(auditQuery, MongoMessaging.OUTBOX) >= 2);

    assertThat(mongo.count(auditQuery, MongoMessaging.OUTBOX)).isEqualTo(2);
  }

  @Test
  void aMalformedCursorReturns400BeforeQuerying() throws Exception {

    var response = get(token("dpo"), RANGE + "&cursor=invalid");

    assertThat(response.statusCode()).isEqualTo(400);
    assertThat(CALLS.get()).isZero();

    assertAudit("synthetic-dpo", "error");
  }

  @Test
  void anAccountWithBothRolesUsesTheRestrictedView() throws Exception {

    var response = get(token("admin", "dpo"), RANGE);

    assertThat(response.statusCode()).isEqualTo(200);

    assertThat(json(response).path("items").get(0).has("reason")).isFalse();

    assertAudit("synthetic-admin", "success");
  }
}
