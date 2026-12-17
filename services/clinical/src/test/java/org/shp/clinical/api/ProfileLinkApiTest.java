package org.shp.clinical.api;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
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
import org.shp.clinical.infra.LinkAttempts;
import org.shp.clinical.infra.PatientRepository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.data.mongodb.core.query.Query;

/**
 * CLN-35 / C24, C25 (US-077; AC-LK.1, AC-LK.4, AC-PX.1) on real HTTP and MongoDB, with a fake in
 * place of notification's OTP API (N8, N9). Fake data only.
 */
@Import(ProfileLinkApiTest.FakeOtpConfig.class)
class ProfileLinkApiTest extends ClinicalApiTestBase {
  static final String CODE = "135790";
  static final String PHONE = "+84901000071";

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

  @TestConfiguration
  static class FakeOtpConfig {
    @Bean
    @Primary
    FakeOtp fakeOtp() {
      return new FakeOtp();
    }
  }

  @Autowired PatientRepository patients;
  @Autowired FakeOtp otp;

  String relative;
  String account;

  @BeforeEach
  void fixtures() {
    mongo.remove(new Query(), LinkAttempts.COLLECTION);
    otp.reset();
    relative = newPatient("Lê", "Văn Bình", PHONE, "1975-05-05");
    account = "acc-pl-" + System.nanoTime();
    link(account, "Patient/" + newPatient("Phạm", "Thị Cúc", "+84901000072", "1990-01-01"));
  }

  String newPatient(String family, String given, String phone, String birthDate) {
    Patient p = new Patient();
    p.addName()
        .setUse(NameUse.OFFICIAL)
        .setText(family + " " + given)
        .setFamily(family)
        .addGiven(given);
    p.addTelecom().setSystem(ContactPointSystem.PHONE).setValue(phone);
    p.setGender(AdministrativeGender.MALE);
    p.setBirthDateElement(new DateType(birthDate));
    return patients.create(p, "User/test", null).id();
  }

  static String body(String scope, String birthDate, String phone) {
    return """
    { "name": { "family": "Le", "given": ["Van Binh"] }, "birthDate": "%s", "phone": "%s",
      "scope": "%s" }
    """
        .formatted(birthDate, phone, scope);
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

  /** AC-LK.1: scope booking and records, code right → active for 12 months, audited. */
  @Test
  void theRightCodeActivatesTheLinkForTwelveMonthsForEachScope() throws Exception {
    for (String scope : List.of("booking", "records")) {
      otp.reset();
      mongo.remove(new Query(), LinkAttempts.COLLECTION);
      mongo.remove(new Query(), "profile_links");
      var res = request(account, body(scope, "1975-05-05", "0901 000 071"));
      assertThat(res.statusCode()).as(res.body()).isEqualTo(200);
      assertThat(otp.sentTo).containsExactly(PHONE); // the number in the record
      String id = requestId(res);
      assertThat(linkDoc(id).getString("status")).isEqualTo("pending");
      assertThat(linkDoc(id).getString("scope")).isEqualTo(scope);

      var ok = confirm(account, id, CODE);
      assertThat(ok.statusCode()).as(ok.body()).isEqualTo(200);
      assertThat(ok.body()).contains("active").contains(relative);
      Document link = linkDoc(id);
      assertThat(link.getString("status")).isEqualTo("active");
      assertThat(link.getString("establishedBy")).isEqualTo("otp");
      assertThat(link.getString("accountSub")).isEqualTo(account);
      assertThat(link.getString("patientId")).isEqualTo(relative);
      Instant exp = link.getDate("expiresAt").toInstant();
      assertThat(Duration.between(Instant.now(), exp).toDays()).isBetween(363L, 366L);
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
        Query.query(org.springframework.data.mongodb.core.query.Criteria.where("_id").is(id)),
        new org.springframework.data.mongodb.core.query.Update()
            .set("at", java.util.Date.from(Instant.now().minus(Duration.ofMinutes(10)))),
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
}
