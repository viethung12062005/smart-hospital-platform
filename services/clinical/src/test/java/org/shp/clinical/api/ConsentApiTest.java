package org.shp.clinical.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import org.bson.Document;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.shp.clinical.ClinicalApiTestBase;
import org.shp.clinical.app.ConsentService;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * End-to-end HTTP + MongoDB replica set tests for C32, C33, C34 ({@code manage-consent}, AC-CS.1).
 */
class ConsentApiTest extends ClinicalApiTestBase {
  private static final ObjectMapper JSON = new ObjectMapper();
  private static final byte[] KEY =
      "test-only-signing-key-32-bytes-minimum!!".getBytes(StandardCharsets.UTF_8);

  private String patientId;
  private String childId;
  private String proxyPatientId;
  private String otherPatientId;
  private String patSub;

  @BeforeEach
  void setUpConsents() {
    mongo.remove(new Query(), ConsentService.COLLECTION);
    patientId = UUID.randomUUID().toString();
    childId = UUID.randomUUID().toString();
    proxyPatientId = UUID.randomUUID().toString();
    otherPatientId = UUID.randomUUID().toString();
    patSub = "sub-pat-" + patientId;

    link(patSub, "Patient/" + patientId);
    link("sub-other-" + otherPatientId, "Patient/" + otherPatientId);
    link("sub-doc", "Practitioner/" + UUID.randomUUID());
    link("sub-nur", "Practitioner/" + UUID.randomUUID());
    link("sub-adm", "Practitioner/" + UUID.randomUUID());
    link("sub-dpo", "Practitioner/" + UUID.randomUUID());

    // Guardian link (under-16 child, full authority)
    mongo.insert(
        new Document("_id", UUID.randomUUID().toString())
            .append("accountSub", patSub)
            .append("patientId", childId)
            .append("relationship", "guardian")
            .append("scope", "full")
            .append("status", "active")
            .append("createdAt", Date.from(Instant.now())),
        "profile_links");

    // Adult proxy link (records scope — cannot manage AI consent per 15 §8)
    mongo.insert(
        new Document("_id", UUID.randomUUID().toString())
            .append("accountSub", patSub)
            .append("patientId", proxyPatientId)
            .append("relationship", "proxy")
            .append("scope", "records")
            .append("status", "active")
            .append("expiresAt", Date.from(Instant.now().plus(Duration.ofDays(30))))
            .append("createdAt", Date.from(Instant.now())),
        "profile_links");
  }

  @Test
  void defaultNotGranted_thenVersionedGrantAndWithdraw_neverOverwritten() throws Exception {
    String patToken = token(patSub, "patient");

    // Default state: not granted, ETag W/"0"
    var initial =
        call("GET", "/api/v1/clinical/patients/" + patientId + "/consents", patToken, null);
    assertThat(initial.statusCode()).isEqualTo(200);
    assertThat(initial.headers().firstValue("ETag")).contains("W/\"0\"");
    JsonNode initialBody = JSON.readTree(initial.body());
    assertThat(initialBody.path("current").path("ai-processing").isNull()).isTrue();
    assertThat(initialBody.path("history")).isEmpty();

    // Internal check also reports granted=false, version=0
    var check0 =
        call(
            "GET",
            "/internal/v1/patients/" + patientId + "/consents/check?purpose=ai-processing",
            serviceToken("svc-ai", "internal.clinical"),
            null);
    assertThat(check0.statusCode()).isEqualTo(200);
    assertThat(JSON.readTree(check0.body()).path("granted").asBoolean()).isFalse();
    assertThat(JSON.readTree(check0.body()).path("version").asInt()).isEqualTo(0);

    // Missing If-Match -> 428 precondition-required
    String grantBody =
        "{\"purpose\":\"ai-processing\",\"status\":\"granted\",\"termsVersion\":\"2026-12-v1\"}";
    var noIfMatch =
        call("POST", "/api/v1/clinical/patients/" + patientId + "/consents", patToken, grantBody);
    assertThat(noIfMatch.statusCode()).isEqualTo(428);
    assertThat(JSON.readTree(noIfMatch.body()).path("code").asString())
        .isEqualTo("precondition-required");

    // Grant v1 with If-Match: W/"0"
    var grant =
        call(
            "POST",
            "/api/v1/clinical/patients/" + patientId + "/consents",
            patToken,
            grantBody,
            "If-Match",
            "W/\"0\"");
    assertThat(grant.statusCode()).isEqualTo(201);
    assertThat(grant.headers().firstValue("ETag")).contains("W/\"1\"");
    JsonNode v1 = JSON.readTree(grant.body());
    assertThat(v1.path("version").asInt()).isEqualTo(1);
    assertThat(v1.path("status").asString()).isEqualTo("granted");
    assertThat(v1.path("termsVersion").asString()).isEqualTo("2026-12-v1");

    // Internal check immediately reflects granted=true (for both svc-ai and svc-ml)
    var check1 =
        call(
            "GET",
            "/internal/v1/patients/" + patientId + "/consents/check?purpose=ai-processing",
            serviceToken("svc-ml", "internal.clinical"),
            null);
    assertThat(check1.statusCode()).isEqualTo(200);
    assertThat(JSON.readTree(check1.body()).path("granted").asBoolean()).isTrue();
    assertThat(JSON.readTree(check1.body()).path("version").asInt()).isEqualTo(1);

    // Stale If-Match W/"0" -> 412 version-conflict
    String withdrawBody =
        "{\"purpose\":\"ai-processing\",\"status\":\"withdrawn\",\"termsVersion\":\"2026-12-v1\"}";
    var stale =
        call(
            "POST",
            "/api/v1/clinical/patients/" + patientId + "/consents",
            patToken,
            withdrawBody,
            "If-Match",
            "W/\"0\"");
    assertThat(stale.statusCode()).isEqualTo(412);
    assertThat(JSON.readTree(stale.body()).path("code").asString()).isEqualTo("version-conflict");

    // Withdraw v2 with If-Match: W/"1"
    var withdraw =
        call(
            "POST",
            "/api/v1/clinical/patients/" + patientId + "/consents",
            patToken,
            withdrawBody,
            "If-Match",
            "W/\"1\"");
    assertThat(withdraw.statusCode()).isEqualTo(201);
    assertThat(withdraw.headers().firstValue("ETag")).contains("W/\"2\"");

    // History retains BOTH immutable versions (v2 newest, v1 preserved)
    var after = call("GET", "/api/v1/clinical/patients/" + patientId + "/consents", patToken, null);
    assertThat(after.statusCode()).isEqualTo(200);
    assertThat(after.headers().firstValue("ETag")).contains("W/\"2\"");
    JsonNode afterBody = JSON.readTree(after.body());
    assertThat(afterBody.path("current").path("ai-processing").path("status").asString())
        .isEqualTo("withdrawn");
    assertThat(afterBody.path("history")).hasSize(2);
    assertThat(afterBody.path("history").get(0).path("version").asInt()).isEqualTo(2);
    assertThat(afterBody.path("history").get(1).path("version").asInt()).isEqualTo(1);
    assertThat(afterBody.path("history").get(1).path("status").asString()).isEqualTo("granted");

    // Outbox contains 2 E13 consent-changed events + audit events
    List<Document> consentEvents =
        mongo.find(
            Query.query(Criteria.where("eventType").is(ConsentService.CONSENT_CHANGED_TYPE)),
            Document.class,
            "outbox");
    assertThat(consentEvents).hasSize(2);

    // Internal check immediately reflects withdrawn (granted=false, version=2)
    var check2 =
        call(
            "GET",
            "/internal/v1/patients/" + patientId + "/consents/check?purpose=ai-processing",
            serviceToken("svc-ai", "internal.clinical"),
            null);
    assertThat(check2.statusCode()).isEqualTo(200);
    assertThat(JSON.readTree(check2.body()).path("granted").asBoolean()).isFalse();
    assertThat(JSON.readTree(check2.body()).path("version").asInt()).isEqualTo(2);
  }

  @Test
  void concurrentChanges_exactlyOneWins_otherGets412() throws Exception {
    String patToken = token(patSub, "patient");
    String grantBody =
        "{\"purpose\":\"ai-processing\",\"status\":\"granted\",\"termsVersion\":\"2026-12-v1\"}";
    var pool = Executors.newFixedThreadPool(2);
    try {
      Callable<Integer> req =
          () ->
              call(
                      "POST",
                      "/api/v1/clinical/patients/" + patientId + "/consents",
                      patToken,
                      grantBody,
                      "If-Match",
                      "W/\"0\"")
                  .statusCode();
      var futures = pool.invokeAll(List.of(req, req));
      List<Integer> codes = List.of(futures.get(0).get(), futures.get(1).get());
      assertThat(codes).containsExactlyInAnyOrder(201, 412);
    } finally {
      pool.shutdownNow();
    }
    long count =
        mongo.count(
            Query.query(Criteria.where("patientId").is(patientId)), ConsentService.COLLECTION);
    assertThat(count).isEqualTo(1);
  }

  @Test
  void authorization_guardianAllowedWithOnBehalfOf_proxyAndStaffDenied_otherPatient404_allAudited()
      throws Exception {
    String patToken = token(patSub, "patient");
    String grantBody =
        "{\"purpose\":\"ai-processing\",\"status\":\"granted\",\"termsVersion\":\"2026-12-v1\"}";

    // Guardian may read & grant for child under 16
    var guardianRead =
        call("GET", "/api/v1/clinical/patients/" + childId + "/consents", patToken, null);
    assertThat(guardianRead.statusCode()).isEqualTo(200);
    var guardianGrant =
        call(
            "POST",
            "/api/v1/clinical/patients/" + childId + "/consents",
            patToken,
            grantBody,
            "If-Match",
            "W/\"0\"");
    assertThat(guardianGrant.statusCode()).isEqualTo(201);
    JsonNode guardianSaved = JSON.readTree(guardianGrant.body());
    assertThat(guardianSaved.path("onBehalfOf").asString()).isEqualTo("Patient/" + childId);
    assertThat(guardianSaved.path("relationship").asString()).isEqualTo("guardian");

    // Adult proxy delegate -> 403 forbidden
    var proxyRead =
        call("GET", "/api/v1/clinical/patients/" + proxyPatientId + "/consents", patToken, null);
    assertThat(proxyRead.statusCode()).isEqualTo(403);
    var proxyWrite =
        call(
            "POST",
            "/api/v1/clinical/patients/" + proxyPatientId + "/consents",
            patToken,
            grantBody,
            "If-Match",
            "W/\"0\"");
    assertThat(proxyWrite.statusCode()).isEqualTo(403);

    // Unrelated patient -> 404 not-found (does not reveal existence)
    var otherRead =
        call("GET", "/api/v1/clinical/patients/" + otherPatientId + "/consents", patToken, null);
    assertThat(otherRead.statusCode()).isEqualTo(404);
    var otherWrite =
        call(
            "POST",
            "/api/v1/clinical/patients/" + otherPatientId + "/consents",
            patToken,
            grantBody,
            "If-Match",
            "W/\"0\"");
    assertThat(otherWrite.statusCode()).isEqualTo(404);

    // Staff roles (doctor, nurse, admin, dpo) -> 403 forbidden
    for (String[] staff :
        List.of(
            new String[] {"sub-doc", "doctor"},
            new String[] {"sub-nur", "nurse"},
            new String[] {"sub-adm", "admin"},
            new String[] {"sub-dpo", "dpo"})) {
      String tok = token(staff[0], staff[1]);
      assertThat(
              call("GET", "/api/v1/clinical/patients/" + patientId + "/consents", tok, null)
                  .statusCode())
          .isEqualTo(403);
      assertThat(
              call(
                      "POST",
                      "/api/v1/clinical/patients/" + patientId + "/consents",
                      tok,
                      grantBody,
                      "If-Match",
                      "W/\"0\"")
                  .statusCode())
          .isEqualTo(403);
    }

    // Internal check rejects user tokens and unauthorized services
    assertThat(
            call(
                    "GET",
                    "/internal/v1/patients/" + patientId + "/consents/check?purpose=ai-processing",
                    patToken,
                    null)
                .statusCode())
        .isEqualTo(403);
    assertThat(
            call(
                    "GET",
                    "/internal/v1/patients/" + patientId + "/consents/check?purpose=ai-processing",
                    serviceToken("svc-scheduling", "internal.clinical"),
                    null)
                .statusCode())
        .isEqualTo(403);

    // Every allow and deny emitted an audit record in outbox
    List<Document> audits =
        mongo.find(
            Query.query(Criteria.where("eventType").is("shp.audit.recorded.v1")),
            Document.class,
            "outbox");
    assertThat(audits.size()).isGreaterThanOrEqualTo(14);
  }

  @Test
  void refusedIfMatch_isAuditedAsError_notSuccess() throws Exception {
    mongo.remove(new Query(), "outbox");
    String path = "/api/v1/clinical/patients/" + patientId + "/consents";
    String token = token(patSub, "patient");
    String body =
        "{\"purpose\":\"ai-processing\",\"status\":\"granted\",\"termsVersion\":\"2026-12-v1\"}";

    assertThat(call("POST", path, token, body).statusCode()).isEqualTo(428);
    assertThat(call("POST", path, token, body, "If-Match", "1").statusCode()).isEqualTo(400);
    assertThat(call("POST", path, token, body, "If-Match", "W/\"99999999999\"").statusCode())
        .isEqualTo(400);

    await()
        .untilAsserted(
            () ->
                assertThat(auditRecords())
                    .hasSize(3)
                    .allSatisfy(a -> assertThat(a.getString("outcome")).isEqualTo("error")));
  }

  private static String serviceToken(String client, String role) {
    try {
      Instant now = Instant.now();
      var claims =
          new JWTClaimsSet.Builder()
              .issuer(ISSUER)
              .subject("svc-" + client)
              .audience(AUDIENCE)
              .claim("azp", client)
              .claim("roles", List.of(role))
              .issueTime(Date.from(now.minusSeconds(60)))
              .notBeforeTime(Date.from(now.minusSeconds(60)))
              .expirationTime(Date.from(now.plus(Duration.ofMinutes(10))))
              .build();
      var jwt = new SignedJWT(new JWSHeader(JWSAlgorithm.HS256), claims);
      jwt.sign(new MACSigner(KEY));
      return jwt.serialize();
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }
}
