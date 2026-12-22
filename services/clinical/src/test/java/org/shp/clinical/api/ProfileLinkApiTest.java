package org.shp.clinical.api;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.bson.Document;
import org.hl7.fhir.r4.model.ContactPoint.ContactPointSystem;
import org.hl7.fhir.r4.model.DateType;
import org.hl7.fhir.r4.model.Enumerations.AdministrativeGender;
import org.hl7.fhir.r4.model.HumanName.NameUse;
import org.hl7.fhir.r4.model.Patient;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.shp.clinical.ClinicalApiTestBase;
import org.shp.clinical.app.OtpClient;
import org.shp.clinical.app.ProfileLinkNotifier;
import org.shp.clinical.infra.LinkAttempts;
import org.shp.clinical.infra.PatientRepository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * CLN-35 / C24, C25 (US-077; AC-LK.1, AC-LK.4, AC-PX.1) and CLN-38 / C26, C29 (AC-LK.3, AC-RV.1,
 * AC-RV.2) on real HTTP and MongoDB, with fakes in place of notification's OTP API (N8, N9) and
 * profile-link notifications. Fake data only.
 */
@Import(ProfileLinkApiTest.FakeOtpConfig.class)
class ProfileLinkApiTest extends ClinicalApiTestBase {
  static final JsonMapper JSON = JsonMapper.builder().build();
  static final String CODE = "135790";
  static final String PHONE = "+84901000071";
  static final String EMAIL = "van.binh@example.test";
  static final String MANAGER_PHONE = "+84901000072";

  record LinkedNotice(String ownerSubject, String patientId, String scope, String establishedBy) {}

  record RevokedNotice(String recipientSubject, String patientId, String revokedByRole) {}

  static class FakeOtp implements OtpClient {
    final List<String> sentTo = Collections.synchronizedList(new ArrayList<>());
    final Map<String, Integer> wrong = new HashMap<>();

    @Override
    public synchronized String send(String purpose, String destination, String locale) {
      assertThat(purpose).isEqualTo("link-relative");
      sentTo.add(destination);
      return "ch-" + sentTo.size();
    }

    @Override
    public synchronized Result verify(String challengeId, String code) {
      if (wrong.getOrDefault(challengeId, 0) >= 5) {
        return Result.LOCKED;
      }
      if (CODE.equals(code)) {
        return Result.OK;
      }
      wrong.merge(challengeId, 1, Integer::sum);
      return Result.INVALID;
    }

    synchronized void reset() {
      sentTo.clear();
      wrong.clear();
    }
  }

  static class FakeNotifier implements ProfileLinkNotifier {
    final List<LinkedNotice> linked = Collections.synchronizedList(new ArrayList<>());
    final List<RevokedNotice> revoked = Collections.synchronizedList(new ArrayList<>());

    @Override
    public void notifyLinked(
        String ownerSubject, String patientId, String scope, String establishedBy) {
      linked.add(new LinkedNotice(ownerSubject, patientId, scope, establishedBy));
    }

    @Override
    public void notifyRevoked(String recipientSubject, String patientId, String revokedByRole) {
      revoked.add(new RevokedNotice(recipientSubject, patientId, revokedByRole));
    }

    void reset() {
      linked.clear();
      revoked.clear();
    }
  }

  @TestConfiguration
  static class FakeOtpConfig {
    @Bean
    @Primary
    FakeOtp fakeOtp() {
      return new FakeOtp();
    }

    @Bean
    @Primary
    FakeNotifier fakeNotifier() {
      return new FakeNotifier();
    }
  }

  @Autowired PatientRepository patients;
  @Autowired FakeOtp otp;
  @Autowired FakeNotifier notifier;

  String relative;
  String account;

  @BeforeEach
  void fixtures() {
    mongo.remove(new Query(), LinkAttempts.COLLECTION);
    otp.reset();
    notifier.reset();
    relative = newPatient("Lê", "Văn Bình", PHONE, EMAIL, "1975-05-05");
    account = "acc-pl-" + System.nanoTime();
    link(account, "Patient/" + newPatient("Phạm", "Thị Cúc", MANAGER_PHONE, "1990-01-01"));
  }

  String newPatient(String family, String given, String phone, String birthDate) {
    return newPatient(family, given, phone, null, birthDate);
  }

  String newPatient(String family, String given, String phone, String email, String birthDate) {
    Patient p = new Patient();
    p.addName()
        .setUse(NameUse.OFFICIAL)
        .setText(family + " " + given)
        .setFamily(family)
        .addGiven(given);
    if (phone != null) {
      p.addTelecom().setSystem(ContactPointSystem.PHONE).setValue(phone);
    }
    if (email != null) {
      p.addTelecom().setSystem(ContactPointSystem.EMAIL).setValue(email);
    }
    p.setGender(AdministrativeGender.MALE);
    p.setBirthDateElement(new DateType(birthDate));
    return patients.create(p, "User/test", null).id();
  }

  String newNurse() {
    String sub = "nurse-pl-" + System.nanoTime();
    link(sub, "Practitioner/prac-" + sub);
    return sub;
  }

  static String body(String scope, String birthDate, String phone) {
    return """
    { "name": { "family": "Le", "given": ["Van Binh"] }, "birthDate": "%s", "phone": "%s",
      "email": "%s", "scope": "%s" }
    """
        .formatted(birthDate, phone, EMAIL, scope);
  }

  static String counterBody(
      String phone, String email, String scope, Boolean consentDeclaration, String consentRef) {
    ObjectNode node = JSON.createObjectNode();
    if (phone != null) {
      node.put("phone", phone);
    }
    if (email != null) {
      node.put("email", email);
    }
    if (scope != null) {
      node.put("scope", scope);
    }
    if (consentDeclaration != null) {
      node.put("consentDeclaration", consentDeclaration);
    }
    if (consentRef != null) {
      node.put("consentRef", consentRef);
    }
    return JSON.writeValueAsString(node);
  }

  HttpResponse<String> request(String sub, String body) throws Exception {
    return call("POST", "/api/v1/me/profile-links", token(sub, "patient"), body);
  }

  HttpResponse<String> confirm(String sub, String id, String code) throws Exception {
    return call(
        "POST",
        "/api/v1/me/profile-links/" + id + "/confirm",
        token(sub, "patient"),
        "{ \"otp\": \"" + code + "\" }");
  }

  HttpResponse<String> revoke(String token, String id) throws Exception {
    return call("DELETE", "/api/v1/me/profile-links/" + id, token, null);
  }

  HttpResponse<String> counterGrant(String token, String patientId, String body) throws Exception {
    return call("POST", "/api/v1/clinical/patients/" + patientId + "/profile-links", token, body);
  }

  String activateOtpLink(String managerSub, String scope) throws Exception {
    String id = requestId(request(managerSub, body(scope, "1975-05-05", PHONE)));
    var ok = confirm(managerSub, id, CODE);
    assertThat(ok.statusCode()).as(ok.body()).isEqualTo(200);
    return id;
  }

  static String requestId(HttpResponse<String> res) {
    String b = res.body();
    int i = b.indexOf("\"requestId\":\"") + 13;
    return b.substring(i, b.indexOf('"', i));
  }

  Document linkDoc(String id) {
    return mongo.findById(id, Document.class, "profile_links");
  }

  boolean audited(String outcome, String reasonPart) {
    return auditRecords().stream()
        .anyMatch(a ->
            outcome.equals(a.getString("outcome"))
                && a.getString("reason") != null
                && a.getString("reason").contains(reasonPart));
  }

  /** AC-LK.1: scope booking and records, code right → active for 12 months, audited, notified. */
  @Test
  void theRightCodeActivatesTheLinkForTwelveMonthsForEachScope() throws Exception {
    String ownerSub = "acc-owner-" + System.nanoTime();
    link(ownerSub, "Patient/" + relative);
    for (String scope : List.of("booking", "records")) {
      otp.reset();
      notifier.reset();
      mongo.remove(new Query(), LinkAttempts.COLLECTION);
      mongo.remove(new Query(), "profile_links");
      var res = request(account, body(scope, "1975-05-05", "0901 000 071"));
      assertThat(res.statusCode()).as(res.body()).isEqualTo(200);
      assertThat(otp.sentTo).containsExactly(EMAIL); // the email in the record
      String id = requestId(res);
      assertThat(linkDoc(id).getString("status")).isEqualTo("pending");
      assertThat(linkDoc(id).getString("scope")).isEqualTo(scope);

      var ok = confirm(account, id, CODE);
      assertThat(ok.statusCode()).as(ok.body()).isEqualTo(200);
      assertThat(ok.body()).contains("active").contains(relative);
      assertThat(JSON.readTree(ok.body()).get("displayName").asString()).isEqualTo("Lê Văn Bình");
      Document link = linkDoc(id);
      assertThat(link.getString("status")).isEqualTo("active");
      assertThat(link.getString("establishedBy")).isEqualTo("otp");
      assertThat(link.getString("accountSub")).isEqualTo(account);
      assertThat(link.getString("patientId")).isEqualTo(relative);
      Instant exp = link.getDate("expiresAt").toInstant();
      assertThat(Duration.between(Instant.now(), exp).toDays()).isBetween(363L, 366L);
      assertThat(notifier.linked)
          .containsExactly(new LinkedNotice(ownerSub, relative, scope, "otp"));
      assertThat(confirm(account, id, CODE).statusCode()).isEqualTo(422); // a code works once
    }
    assertThat(audited("success", "profile-link: requested")).isTrue();
    assertThat(audited("success", "profile-link: code verified")).isTrue();
    assertThat(auditRecords().toString()).doesNotContain("1975-05-05").doesNotContain("901000071");
  }

  /** AC-PX.1: no match answers like a match and sends nothing; confirm fails the same way. */
  @Test
  void noMatchAnswersTheSameAndNothingIsLinked() throws Exception {
    var match = request(account, body("records", "1975-05-05", PHONE));
    otp.reset();
    var other = request(account, body("records", "1976-05-05", PHONE));
    assertThat(other.statusCode()).isEqualTo(match.statusCode());
    assertThat(other.body()).hasSameSizeAs(match.body());
    assertThat(otp.sentTo).isEmpty();
    var res = confirm(account, requestId(other), CODE);
    assertThat(res.statusCode()).isEqualTo(422);
    assertThat(res.body()).contains("otp-invalid");
    assertThat(linkDoc(requestId(other))).isNull();
  }

  @Test
  void aWrongCodeIsRefusedAndAuditedAndFiveLockTheRequest() throws Exception {
    String id = requestId(request(account, body("booking", "1975-05-05", PHONE)));
    var wrong = confirm(account, id, "000000");
    assertThat(wrong.statusCode()).isEqualTo(422);
    assertThat(wrong.body()).contains("otp-invalid");
    assertThat(linkDoc(id).getString("status")).isEqualTo("pending");
    assertThat(audited("denied", "profile-link: code invalid")).isTrue();
    for (int i = 0; i < 4; i++) {
      confirm(account, id, "000000");
    }
    var locked = confirm(account, id, CODE);
    assertThat(locked.statusCode()).isEqualTo(429);
    assertThat(locked.body()).contains("otp-locked");
    assertThat(linkDoc(id).getString("status")).isEqualTo("pending");
    assertThat(audited("denied", "profile-link: code locked")).isTrue();
  }

  @Test
  void anExpiredCodeIsRefusedAndAudited() throws Exception {
    String id = requestId(request(account, body("booking", "1975-05-05", PHONE)));
    mongo.updateFirst(
        Query.query(Criteria.where("_id").is(id)),
        new Update().set("at", Date.from(Instant.now().minus(Duration.ofMinutes(10)))),
        LinkAttempts.COLLECTION);
    var res = confirm(account, id, CODE);
    assertThat(res.statusCode()).isEqualTo(422);
    assertThat(linkDoc(id).getString("status")).isEqualTo("pending");
    assertThat(audited("denied", "profile-link: no code is waiting")).isTrue();
  }

  /** The request id of another account answers 404, audited, and links nothing. */
  @Test
  void anotherAccountsRequestAnswers404() throws Exception {
    String id = requestId(request(account, body("records", "1975-05-05", PHONE)));
    String other = "acc-pl-other-" + System.nanoTime();
    link(other, "Patient/" + newPatient("Võ", "Thị Dung", "+84901000073", "1988-08-08"));
    var res = confirm(other, id, CODE);
    assertThat(res.statusCode()).isEqualTo(404);
    assertThat(linkDoc(id).getString("status")).isEqualTo("pending");
    assertThat(audited("denied", "profile-link: not the caller's request")).isTrue();
    assertThat(confirm(other, "no-such-request", CODE).statusCode()).isEqualTo(404);
  }

  @Test
  void rejectsBadInput() throws Exception {
    assertThat(request(account, body("full", "1975-05-05", PHONE)).statusCode()).isEqualTo(400);
    assertThat(request(account, body("records", "not-a-date", PHONE)).statusCode()).isEqualTo(400);
    assertThat(request(account, body("records", "1975-05-05", "12")).statusCode()).isEqualTo(400);
    String id = requestId(request(account, body("records", "1975-05-05", PHONE)));
    assertThat(confirm(account, id, "12").statusCode()).isEqualTo(400);
    assertThat(otp.sentTo).hasSize(1);
  }

  @Test
  void aRelativeUnder16OrOneselfOrAlreadyLinkedGetsNoCode() throws Exception {
    String child = newPatient("Le", "Van Binh", PHONE, "2015-05-05"); // under 16
    request(account, body("records", "2015-05-05", PHONE));
    assertThat(otp.sentTo).isEmpty();
    assertThat(child).isNotNull();

    String id = requestId(request(account, body("records", "1975-05-05", PHONE)));
    assertThat(confirm(account, id, CODE).statusCode()).isEqualTo(200);
    otp.reset();
    request(account, body("records", "1975-05-05", PHONE)); // already linked
    assertThat(otp.sentTo).isEmpty();
  }

  @Test
  void atMostFiveRequestsPerAccountPerDay() throws Exception {
    for (int i = 0; i < 5; i++) {
      assertThat(request(account, body("records", "1990-01-0" + (i + 1), PHONE)).statusCode())
          .isEqualTo(200);
    }
    var sixth = request(account, body("records", "1975-05-05", PHONE));
    assertThat(sixth.statusCode()).isEqualTo(429);
    assertThat(sixth.body()).contains("otp-rate-limited");
    assertThat(audited("denied", "profile-link: limit")).isTrue();
  }

  /** Staff roles never link relatives: denied by the matrix and audited. */
  @Test
  void nonPatientRolesAreDeniedAndAudited() throws Exception {
    var staffRoles = List.of("admin", "dpo", "doctor", "nurse");
    for (String role : staffRoles) {
      String sub = role + "-pl-" + System.nanoTime();
      link(sub, "Practitioner/prac-pl-" + role);
      var res =
          call(
              "POST",
              "/api/v1/me/profile-links",
              token(sub, role),
              body("records", "1975-05-05", PHONE));
      assertThat(res.statusCode()).as(role).isEqualTo(403);
      var res2 =
          call(
              "POST",
              "/api/v1/me/profile-links/x/confirm",
              token(sub, role),
              "{ \"otp\": \"" + CODE + "\" }");
      assertThat(res2.statusCode()).as(role).isEqualTo(403);
    }
    assertThat(otp.sentTo).isEmpty();
    assertThat(auditRecords())
        .filteredOn(a -> "denied".equals(a.getString("outcome")))
        .hasSize(2 * staffRoles.size());
    assertThat(call("POST", "/api/v1/me/profile-links", null, "{}").statusCode()).isEqualTo(401);
  }

  // ---------- CLN-38 / C26 revoke (AC-RV.1, AC-RV.2) ----------

  @Test
  void managerRevokesActiveLinkEvictsCacheKeepsPatientAndNotifiesOwner() throws Exception {
    String ownerSub = "acc-owner-rv-" + System.nanoTime();
    link(ownerSub, "Patient/" + relative);
    String linkId = activateOtpLink(account, "records");
    notifier.reset();

    String managerToken = token(account, "patient");
    assertThat(call("GET", "/fhir/Patient/" + relative, managerToken, null).statusCode())
        .isEqualTo(200);

    var res = revoke(managerToken, linkId);
    assertThat(res.statusCode()).as(res.body()).isEqualTo(204);

    Document link = linkDoc(linkId);
    assertThat(link.getString("status")).isEqualTo("revoked");
    assertThat(link.getDate("revokedAt")).isNotNull();
    assertThat(mongo.findById(relative, Document.class, "patients")).isNotNull();
    assertThat(
            call("GET", "/fhir/Patient/" + relative, token(ownerSub, "patient"), null).statusCode())
        .isEqualTo(200);
    // IdentityResolver cache was evicted so linked access is rejected immediately.
    assertThat(call("GET", "/fhir/Patient/" + relative, managerToken, null).statusCode())
        .isEqualTo(404);
    assertThat(audited("success", "profile-link: revoked")).isTrue();
    assertThat(notifier.revoked).containsExactly(new RevokedNotice(ownerSub, relative, "patient"));
  }

  @Test
  void ownerRevokesActiveLinkAndNotifiesManager() throws Exception {
    String ownerSub = "acc-owner-rv2-" + System.nanoTime();
    link(ownerSub, "Patient/" + relative);
    String linkId = activateOtpLink(account, "records");
    notifier.reset();

    String managerToken = token(account, "patient");
    assertThat(call("GET", "/fhir/Patient/" + relative, managerToken, null).statusCode())
        .isEqualTo(200);

    var res = revoke(token(ownerSub, "patient"), linkId);
    assertThat(res.statusCode()).as(res.body()).isEqualTo(204);

    Document link = linkDoc(linkId);
    assertThat(link.getString("status")).isEqualTo("revoked");
    assertThat(link.getDate("revokedAt")).isNotNull();
    assertThat(call("GET", "/fhir/Patient/" + relative, managerToken, null).statusCode())
        .isEqualTo(404);
    assertThat(audited("success", "profile-link: revoked")).isTrue();
    assertThat(notifier.revoked).containsExactly(new RevokedNotice(account, relative, "patient"));
  }

  @Test
  void nurseRevokesActiveLinkAndNotifiesAffectedAccounts() throws Exception {
    String ownerSub = "acc-owner-rv3-" + System.nanoTime();
    link(ownerSub, "Patient/" + relative);
    String linkId = activateOtpLink(account, "booking");
    notifier.reset();

    String managerToken = token(account, "patient");
    assertThat(call("GET", "/fhir/Patient/" + relative, managerToken, null).statusCode())
        .isEqualTo(200);

    String nurse = newNurse();
    var res = revoke(token(nurse, "nurse"), linkId);
    assertThat(res.statusCode()).as(res.body()).isEqualTo(204);
    assertThat(linkDoc(linkId).getString("status")).isEqualTo("revoked");
    assertThat(linkDoc(linkId).getDate("revokedAt")).isNotNull();
    assertThat(call("GET", "/fhir/Patient/" + relative, managerToken, null).statusCode())
        .isEqualTo(404);
    assertThat(audited("success", "profile-link: revoked")).isTrue();
    assertThat(notifier.revoked)
        .containsExactlyInAnyOrder(
            new RevokedNotice(account, relative, "nurse"),
            new RevokedNotice(ownerSub, relative, "nurse"));

    // When the patient record owner has no account, only the manager is notified.
    String noAccountRelative = newPatient("Trần", "Văn An", "+84901000079", "1970-03-03");
    var granted =
        counterGrant(
            token(nurse, "nurse"),
            noAccountRelative,
            counterBody(MANAGER_PHONE, null, "booking", true, null));
    assertThat(granted.statusCode()).as(granted.body()).isEqualTo(201);
    String secondId = JSON.readTree(granted.body()).get("profileId").asString();
    notifier.reset();

    assertThat(revoke(token(nurse, "nurse"), secondId).statusCode()).isEqualTo(204);
    assertThat(notifier.revoked)
        .containsExactly(new RevokedNotice(account, noAccountRelative, "nurse"));
  }

  @Test
  void revokeRejectsUnrelatedPatientUnknownAndAlreadyRevokedLinksWith404() throws Exception {
    String linkId = activateOtpLink(account, "records");
    notifier.reset();

    String other = "acc-other-rv-" + System.nanoTime();
    link(other, "Patient/" + newPatient("Võ", "Thị Em", "+84901000074", "1986-04-04"));
    var unrelated = revoke(token(other, "patient"), linkId);
    assertThat(unrelated.statusCode()).isEqualTo(404);
    assertThat(unrelated.body()).contains("not-found");
    assertThat(linkDoc(linkId).getString("status")).isEqualTo("active");
    assertThat(notifier.revoked).isEmpty();
    assertThat(audited("denied", "profile-link: not authorized")).isTrue();

    var unknown = revoke(token(account, "patient"), "0192f8a4-6c1e-7b2a-9f00-000000000000");
    assertThat(unknown.statusCode()).isEqualTo(404);
    assertThat(unknown.body()).contains("not-found");
    assertThat(audited("denied", "profile-link: not found or not active")).isTrue();

    assertThat(revoke(token(account, "patient"), linkId).statusCode()).isEqualTo(204);
    var alreadyRevoked = revoke(token(account, "patient"), linkId);
    assertThat(alreadyRevoked.statusCode()).isEqualTo(404);
    assertThat(alreadyRevoked.body()).contains("not-found");
    assertThat(audited("denied", "profile-link: not found or not active")).isTrue();
  }

  @Test
  void revokeDeniesNonPatientNonNurseRolesWith403AndAudits() throws Exception {
    String linkId = activateOtpLink(account, "records");
    List<String> subjects = new ArrayList<>();
    for (String role : List.of("doctor", "admin", "dpo")) {
      String sub = role + "-rv-" + System.nanoTime();
      subjects.add(sub);
      link(sub, "Practitioner/prac-rv-" + role);
      var res = revoke(token(sub, role), linkId);
      assertThat(res.statusCode()).as(role).isEqualTo(403);
    }
    assertThat(linkDoc(linkId).getString("status")).isEqualTo("active");
    for (String sub : subjects) {
      assertThat(auditRecords())
          .anyMatch(a ->
              "denied".equals(a.getString("outcome"))
                  && sub.equals(a.get("actor", Document.class).getString("subject")));
    }
    assertThat(revoke(null, linkId).statusCode()).isEqualTo(401);
  }

  @Test
  void syntheticPatientWithTestSuffixMatchesCleanlyAndEvictsCacheOnConfirm() throws Exception {
    Patient synthetic = new Patient();
    synthetic
        .addName()
        .setUse(NameUse.OFFICIAL)
        .setText("Trần Thị Bình (test)")
        .setFamily("Trần")
        .addGiven("Thị")
        .addGiven("Bình");
    synthetic.addTelecom().setSystem(ContactPointSystem.PHONE).setValue("+84901000088");
    synthetic.addTelecom().setSystem(ContactPointSystem.EMAIL).setValue("thi.binh@example.test");
    synthetic.setGender(AdministrativeGender.FEMALE);
    synthetic.setBirthDateElement(new DateType("1982-06-15"));
    String syntheticId = patients.create(synthetic, "User/test", null).id();

    String managerToken = token(account, "patient");
    // Warm IdentityResolver cache before confirming OTP link
    assertThat(
            JSON.readTree(call("GET", "/api/v1/me", managerToken, null).body())
                .get("linkedProfiles")
                .size())
        .isZero();

    String reqBody =
        """
        { "name": { "family": "Tran", "given": ["Thi", "Binh"] }, "birthDate": "1982-06-15",
          "phone": "0901000088", "email": "thi.binh@example.test", "scope": "records" }
        """;
    var reqRes = request(account, reqBody);
    assertThat(reqRes.statusCode()).isEqualTo(200);
    assertThat(otp.sentTo).containsExactly("thi.binh@example.test");

    String reqId = requestId(reqRes);
    var confirmed = confirm(account, reqId, CODE);
    assertThat(confirmed.statusCode()).as(confirmed.body()).isEqualTo(200);
    JsonNode confirmedJson = JSON.readTree(confirmed.body());
    assertThat(confirmedJson.get("patientId").asString()).isEqualTo(syntheticId);
    assertThat(confirmedJson.get("displayName").asString()).isEqualTo("Trần Thị Bình (test)");

    // IdentityResolver cache was evicted immediately on confirm()
    JsonNode me = JSON.readTree(call("GET", "/api/v1/me", managerToken, null).body());
    assertThat(me.get("linkedProfiles")).hasSize(1);
    assertThat(me.get("linkedProfiles").get(0).get("patientId").asString()).isEqualTo(syntheticId);
    assertThat(call("GET", "/fhir/Patient/" + syntheticId, managerToken, null).statusCode())
        .isEqualTo(200);
  }

  @Test
  void managerCanRevokePendingOtpLinkAndRequestAgain() throws Exception {
    var reqRes = request(account, body("records", "1975-05-05", PHONE));
    assertThat(reqRes.statusCode()).isEqualTo(200);
    String pendingId = requestId(reqRes);
    assertThat(linkDoc(pendingId).getString("status")).isEqualTo("pending");

    String managerToken = token(account, "patient");
    JsonNode beforeList =
        JSON.readTree(call("GET", "/api/v1/me/profiles", managerToken, null).body());
    assertThat(beforeList).hasSize(2);
    assertThat(beforeList.get(1).get("status").asString()).isEqualTo("pending");

    var revRes = revoke(managerToken, pendingId);
    assertThat(revRes.statusCode()).as(revRes.body()).isEqualTo(204);
    assertThat(linkDoc(pendingId).getString("status")).isEqualTo("revoked");
    assertThat(notifier.revoked).isEmpty();

    JsonNode afterList =
        JSON.readTree(call("GET", "/api/v1/me/profiles", managerToken, null).body());
    assertThat(afterList).hasSize(1);

    // Re-requesting an OTP link for the same relative succeeds without a DuplicateKeyException
    otp.reset();
    var secondReq = request(account, body("booking", "1975-05-05", PHONE));
    assertThat(secondReq.statusCode()).as(secondReq.body()).isEqualTo(200);
    assertThat(otp.sentTo).containsExactly(EMAIL);
    String secondId = requestId(secondReq);
    assertThat(confirm(account, secondId, CODE).statusCode()).isEqualTo(200);
  }

  @Test
  void phoneOnlyRelativeLinkRequestIsRefusedWithValidationFailed() throws Exception {
    String phoneOnly =
        """
        { "name": { "family": "Le", "given": ["Van Binh"] }, "birthDate": "1975-05-05",
          "phone": "%s", "scope": "booking" }
        """
            .formatted(PHONE);
    var res = request(account, phoneOnly);
    assertThat(res.statusCode()).as(res.body()).isEqualTo(400);
    assertThat(res.body())
        .contains("validation-failed")
        .containsIgnoringCase("email")
        .doesNotContain("requestId");
    assertThat(otp.sentTo).isEmpty();
  }

  // ---------- CLN-38 / C29 front-desk counter grant (AC-LK.3, AC-RV.2) ----------

  @Test
  void nurseGrantsLinkAtCounterByPhoneWithImmediateAccessAuditAndNotification() throws Exception {
    String ownerSub = "acc-owner-cg-" + System.nanoTime();
    link(ownerSub, "Patient/" + relative);
    String managerToken = token(account, "patient");
    // Warm IdentityResolver cache before the grant so eviction is verified.
    assertThat(call("GET", "/fhir/Patient/" + relative, managerToken, null).statusCode())
        .isEqualTo(404);

    String nurse = newNurse();
    var res =
        counterGrant(
            token(nurse, "nurse"),
            relative,
            counterBody("0901 000 072", null, "records", true, "CONSENT-2026-01"));
    assertThat(res.statusCode()).as(res.body()).isEqualTo(201);

    JsonNode json = JSON.readTree(res.body());
    String profileId = json.get("profileId").asString();
    assertThat(profileId).isNotBlank();
    assertThat(json.get("patientId").asString()).isEqualTo(relative);
    assertThat(json.get("scope").asString()).isEqualTo("records");
    assertThat(json.get("status").asString()).isEqualTo("active");
    Instant expiresAt = Instant.parse(json.get("expiresAt").asString());
    assertThat(Duration.between(Instant.now(), expiresAt).toDays()).isBetween(363L, 366L);

    Document link = linkDoc(profileId);
    assertThat(link.getString("status")).isEqualTo("active");
    assertThat(link.getString("establishedBy")).isEqualTo("counter");
    assertThat(link.getString("accountSub")).isEqualTo(account);
    assertThat(link.getString("patientId")).isEqualTo(relative);
    assertThat(link.getString("consentRef")).isEqualTo("CONSENT-2026-01");
    assertThat(link.getDate("revokedAt")).isNull();

    // Immediate access for the manager after cache eviction.
    assertThat(call("GET", "/fhir/Patient/" + relative, managerToken, null).statusCode())
        .isEqualTo(200);
    assertThat(audited("success", "profile-link: granted at counter")).isTrue();
    assertThat(notifier.linked)
        .containsExactly(new LinkedNotice(ownerSub, relative, "records", "counter"));
  }

  @Test
  void nurseGrantsLinkAtCounterByEmail() throws Exception {
    String email = "cuc.counter@example.test";
    String managerPat = newPatient("Đặng", "Thị Giang", "+84901000075", email, "1989-02-02");
    String emailManager = "acc-email-cg-" + System.nanoTime();
    link(emailManager, "Patient/" + managerPat);
    String managerToken = token(emailManager, "patient");
    assertThat(call("GET", "/fhir/Patient/" + relative, managerToken, null).statusCode())
        .isEqualTo(404);

    String nurse = newNurse();
    var res =
        counterGrant(
            token(nurse, "nurse"),
            relative,
            counterBody(null, "CUC.COUNTER@example.test", "booking", true, null));
    assertThat(res.statusCode()).as(res.body()).isEqualTo(201);

    JsonNode json = JSON.readTree(res.body());
    String profileId = json.get("profileId").asString();
    assertThat(json.get("patientId").asString()).isEqualTo(relative);
    assertThat(json.get("scope").asString()).isEqualTo("booking");
    assertThat(json.get("status").asString()).isEqualTo("active");
    assertThat(linkDoc(profileId).getString("establishedBy")).isEqualTo("counter");
    assertThat(call("GET", "/fhir/Patient/" + relative, managerToken, null).statusCode())
        .isEqualTo(200);
  }

  @Test
  void nurseRegrantsLinkAtCounterAfterRevokeWithoutUniqueIndexConflict() throws Exception {
    String nurseToken = token(newNurse(), "nurse");
    String managerToken = token(account, "patient");

    var first =
        counterGrant(
            nurseToken, relative, counterBody(MANAGER_PHONE, null, "records", true, "FORM-1"));
    assertThat(first.statusCode()).as(first.body()).isEqualTo(201);
    String firstId = JSON.readTree(first.body()).get("profileId").asString();
    assertThat(call("GET", "/fhir/Patient/" + relative, managerToken, null).statusCode())
        .isEqualTo(200);

    assertThat(revoke(nurseToken, firstId).statusCode()).isEqualTo(204);
    assertThat(call("GET", "/fhir/Patient/" + relative, managerToken, null).statusCode())
        .isEqualTo(404);

    var second =
        counterGrant(
            nurseToken, relative, counterBody(MANAGER_PHONE, null, "booking", true, "FORM-2"));
    assertThat(second.statusCode()).as(second.body()).isEqualTo(201);
    String secondId = JSON.readTree(second.body()).get("profileId").asString();
    assertThat(secondId).isEqualTo(firstId);

    Document link = linkDoc(secondId);
    assertThat(link.getString("status")).isEqualTo("active");
    assertThat(link.getString("scope")).isEqualTo("booking");
    assertThat(link.getString("establishedBy")).isEqualTo("counter");
    assertThat(link.getString("consentRef")).isEqualTo("FORM-2");
    assertThat(link.getDate("revokedAt")).isNull();
    assertThat(call("GET", "/fhir/Patient/" + relative, managerToken, null).statusCode())
        .isEqualTo(200);
  }

  @Test
  void counterGrantRejectsDuplicateActiveLinkWith409() throws Exception {
    String nurseToken = token(newNurse(), "nurse");
    assertThat(
            counterGrant(
                    nurseToken, relative, counterBody(MANAGER_PHONE, null, "records", true, null))
                .statusCode())
        .isEqualTo(201);

    var dup =
        counterGrant(nurseToken, relative, counterBody(MANAGER_PHONE, null, "booking", true, null));
    assertThat(dup.statusCode()).isEqualTo(409);
    assertThat(dup.body()).contains("invalid-state-transition");
  }

  @Test
  void counterGrantValidatesConsentDeclarationScopeAndContact() throws Exception {
    String nurseToken = token(newNurse(), "nurse");
    var falseConsent =
        counterGrant(
            nurseToken, relative, counterBody(MANAGER_PHONE, null, "records", false, null));
    assertThat(falseConsent.statusCode()).isEqualTo(400);
    assertThat(falseConsent.body()).contains("validation-failed");

    var missingConsent =
        counterGrant(nurseToken, relative, counterBody(MANAGER_PHONE, null, "records", null, null));
    assertThat(missingConsent.statusCode()).isEqualTo(400);
    assertThat(missingConsent.body()).contains("validation-failed");

    var badScope =
        counterGrant(nurseToken, relative, counterBody(MANAGER_PHONE, null, "full", true, null));
    assertThat(badScope.statusCode()).isEqualTo(400);
    assertThat(badScope.body()).contains("validation-failed");

    var missingContact =
        counterGrant(nurseToken, relative, counterBody(null, null, "records", true, null));
    assertThat(missingContact.statusCode()).isEqualTo(400);
    assertThat(missingContact.body()).contains("validation-failed");

    var badPhone =
        counterGrant(nurseToken, relative, counterBody("12", null, "records", true, null));
    assertThat(badPhone.statusCode()).isEqualTo(400);
    assertThat(badPhone.body()).contains("validation-failed");
  }

  @Test
  void counterGrantReturns404ForUnknownPatientMinorOrUnknownUnlinkedAccount() throws Exception {
    String nurseToken = token(newNurse(), "nurse");

    var unknownPatient =
        counterGrant(
            nurseToken,
            "0192f8a4-6c1e-7b2a-9f00-000000000000",
            counterBody(MANAGER_PHONE, null, "records", true, null));
    assertThat(unknownPatient.statusCode()).isEqualTo(404);
    assertThat(unknownPatient.body()).contains("not-found");

    String minor = newPatient("Lê", "Văn Con", "+84901000076", "2015-05-05");
    var minorRes =
        counterGrant(nurseToken, minor, counterBody(MANAGER_PHONE, null, "records", true, null));
    assertThat(minorRes.statusCode()).isEqualTo(404);
    assertThat(minorRes.body()).contains("not-found");

    var unknownAccount =
        counterGrant(
            nurseToken, relative, counterBody("+84909999999", null, "records", true, null));
    assertThat(unknownAccount.statusCode()).isEqualTo(404);
    assertThat(unknownAccount.body()).contains("not-found");

    newPatient("Hoàng", "Thị Hà", "+84901000077", "1991-06-06"); // no identity_links entry
    var unlinkedAccount =
        counterGrant(
            nurseToken, relative, counterBody("+84901000077", null, "records", true, null));
    assertThat(unlinkedAccount.statusCode()).isEqualTo(404);
    assertThat(unlinkedAccount.body()).contains("not-found");
  }

  @Test
  void counterGrantEnforcesTenProfileLimitWith422() throws Exception {
    Date future = Date.from(Instant.now().plus(Duration.ofDays(30)));
    for (int i = 0; i < 10; i++) {
      mongo.insert(
          new Document("_id", "limit-link-" + i + "-" + System.nanoTime())
              .append("accountSub", account)
              .append("patientId", "pat-limit-" + i)
              .append("relationship", "proxy")
              .append("scope", "records")
              .append("status", "active")
              .append("expiresAt", future),
          "profile_links");
    }

    var res =
        counterGrant(
            token(newNurse(), "nurse"),
            relative,
            counterBody(MANAGER_PHONE, null, "records", true, null));
    assertThat(res.statusCode()).as(res.body()).isEqualTo(422);
    assertThat(res.body()).contains("profile-limit");
  }

  @Test
  void counterGrantDeniesNonNurseRolesWith403AndAudits() throws Exception {
    String reqBody = counterBody(MANAGER_PHONE, null, "records", true, null);
    List<String> subjects = new ArrayList<>();
    for (String role : List.of("patient", "doctor", "admin")) {
      String sub;
      if ("patient".equals(role)) {
        sub = account;
      } else {
        sub = role + "-cg-" + System.nanoTime();
        link(sub, "Practitioner/prac-cg-" + role);
      }
      subjects.add(sub);
      var res = counterGrant(token(sub, role), relative, reqBody);
      assertThat(res.statusCode()).as(role).isEqualTo(403);
    }
    for (String sub : subjects) {
      assertThat(auditRecords())
          .anyMatch(a ->
              "create".equals(a.getString("action"))
                  && "denied".equals(a.getString("outcome"))
                  && sub.equals(a.get("actor", Document.class).getString("subject")));
    }
    assertThat(counterGrant(null, relative, reqBody).statusCode()).isEqualTo(401);
  }
}
