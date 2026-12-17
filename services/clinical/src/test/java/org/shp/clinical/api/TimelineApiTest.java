package org.shp.clinical.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Date;
import java.util.List;
import java.util.UUID;
import org.bson.Document;
import org.hl7.fhir.r4.model.ContactPoint;
import org.hl7.fhir.r4.model.Enumerations.AdministrativeGender;
import org.hl7.fhir.r4.model.HumanName.NameUse;
import org.hl7.fhir.r4.model.Patient;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.shp.clinical.ClinicalApiTestBase;
import org.shp.clinical.app.Allergies;
import org.shp.clinical.app.BreakGlassService;
import org.shp.clinical.app.CareRelationships;
import org.shp.clinical.app.Conditions;
import org.shp.clinical.app.Encounters;
import org.shp.clinical.app.Observations;
import org.shp.clinical.domain.CareRelationship;
import org.shp.clinical.infra.PatientRepository;
import org.shp.events.CloudEvents;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.JsonNode;

/**
 * CLN-23 / C19 on real HTTP, real authorization and a real MongoDB: chronological merge, filters,
 * keyset paging, and an audit record for every allow and deny. The document service is not
 * reachable here, so every answer also exercises the controlled degradation. Fake data only.
 */
class TimelineApiTest extends ClinicalApiTestBase {
  static final Instant BASE = Instant.parse("2026-11-20T02:00:00Z");

  @Autowired PatientRepository patients;
  @Autowired Encounters encounters;
  @Autowired Observations observations;
  @Autowired Conditions conditions;
  @Autowired Allergies allergies;
  @Autowired CareRelationships care;

  String patientId;
  String suffix;
  String doctor;
  String doctorPrac;

  @BeforeEach
  void fixtures() {
    Patient p = new Patient();
    p.addName()
        .setUse(NameUse.OFFICIAL)
        .setText("Nguyen Van An")
        .setFamily("Nguyen")
        .addGiven("Van An");
    p.addTelecom().setSystem(ContactPoint.ContactPointSystem.PHONE).setValue("+84901000002");
    p.setGender(AdministrativeGender.MALE);
    p.setBirthDateElement(new org.hl7.fhir.r4.model.DateType("1985-03-14"));
    patientId = patients.create(p, "seed", null).id();
    suffix = patientId;
    // the identity resolver caches subject -> link for 60 s, so every test uses fresh subjects
    doctor = "tl-doc-" + suffix;
    doctorPrac = "prac-tl-" + suffix;
    link(doctor, "Practitioner/" + doctorPrac);
    seed();
  }

  /** 02:00 encounter, 02:05 observation, 02:10 condition, 01:00 allergy (all UTC, fake data). */
  void seed() {
    String enc = id();
    Document er =
        new Document("resourceType", "Encounter")
            .append("id", enc)
            .append("reasonCode", List.of(new Document("text", "Chest pain on exertion")));
    encounters.create(
        enc,
        patientId,
        er,
        new Document("status", "finished")
            .append("appointmentId", id())
            .append("practitionerId", doctorPrac)
            .append("periodStart", Date.from(BASE))
            .append("serviceType", "cardiology"),
        "seed");

    String obs = id();
    observations.create(
        obs,
        patientId,
        new Document("resourceType", "Observation")
            .append("id", obs)
            .append("code", new Document("text", "Heart rate"))
            .append("valueQuantity", new Document("value", 72).append("unit", "/min")),
        new Document("encounterId", enc)
            .append("effective", Date.from(BASE.plus(5, ChronoUnit.MINUTES))),
        "seed");

    String con = id();
    conditions.create(
        con,
        patientId,
        new Document("resourceType", "Condition")
            .append("id", con)
            .append("code", new Document("text", "Angina pectoris")),
        new Document("encounterId", enc)
            .append("clinicalStatus", "active")
            .append("recordedDate", Date.from(BASE.plus(10, ChronoUnit.MINUTES))),
        "seed");

    String alg = id();
    allergies.create(
        alg,
        patientId,
        new Document("resourceType", "AllergyIntolerance")
            .append("id", alg)
            .append("code", new Document("text", "Penicillin")),
        new Document("clinicalStatus", "active")
            .append("criticality", "high")
            .append("recordedDate", Date.from(BASE.minus(1, ChronoUnit.HOURS))),
        "seed");
  }

  static String id() {
    return UUID.randomUUID().toString();
  }

  String path() {
    return "/api/v1/clinical/patients/" + patientId + "/timeline";
  }

  void giveCare(String practitionerId) {
    care.save(
        CareRelationship.empty(practitionerId, patientId)
            .with(
                new CareRelationship.Source(
                    CareRelationship.ENCOUNTER,
                    id(),
                    "arrived",
                    Instant.now().minus(1, ChronoUnit.DAYS),
                    1)));
  }

  void breakGlass(String practitionerId) {
    Instant expires = Instant.now().plus(30, ChronoUnit.MINUTES).truncatedTo(ChronoUnit.MILLIS);
    mongo.save(
        new Document("_id", practitionerId + "|" + patientId)
            .append("practitionerId", practitionerId)
            .append("patientId", patientId)
            .append("reason", "Emergency access for a fake test patient, no relationship yet")
            .append("startedAt", Date.from(expires.minus(Duration.ofMinutes(60))))
            .append("expiresAt", Date.from(expires)),
        BreakGlassService.COLLECTION);
  }

  JsonNode json(String body) {
    return CloudEvents.JSON.readTree(body);
  }

  List<String> types(JsonNode body) {
    return body.get("items").valueStream().map(i -> i.get("type").asString()).toList();
  }

  List<Document> records(String outcome) {
    return auditRecords().stream()
        .filter(a -> "read".equals(a.getString("action")))
        .filter(a -> outcome.equals(a.getString("outcome")))
        .filter(a -> String.valueOf(a.get("resource")).contains("Timeline"))
        .toList();
  }

  void awaitRecords(String outcome, int n) {
    await()
        .atMost(Duration.ofSeconds(10))
        .untilAsserted(() -> assertThat(records(outcome)).hasSize(n));
  }

  @Test
  void aDoctorWithCareReadsTheTimelineNewestFirstAndItIsAudited() throws Exception {
    giveCare(doctorPrac);

    var r = call("GET", path(), token(doctor, "doctor"), null);

    assertThat(r.statusCode()).isEqualTo(200);
    JsonNode body = json(r.body());
    assertThat(types(body)).containsExactly("condition", "observation", "encounter", "allergy");
    assertThat(body.get("items").get(0).get("title").asString()).isEqualTo("Angina pectoris");
    assertThat(body.get("items").get(0).get("ref").asString()).startsWith("Condition/");
    assertThat(body.get("items").get(1).get("summary").asString()).isEqualTo("72 /min");
    JsonNode visit = body.get("items").get(2);
    assertThat(visit.get("time").asString()).isEqualTo(BASE.toString());
    assertThat(visit.get("summary").asString()).isEqualTo("Chest pain on exertion");
    assertThat(visit.get("practitioner").get("id").asString()).isEqualTo(doctorPrac);
    assertThat(body.has("nextCursor")).isFalse();
    // the document service is unreachable in this test: the rest is still returned
    assertThat(body.get("partial").valueStream().map(JsonNode::asString))
        .containsExactly("document");
    awaitRecords("success", 1);
    assertThat(records("success").get(0).getString("purposeOfUse")).isEqualTo("TREAT");
  }

  @Test
  void typesFromAndToFilterTheTimeline() throws Exception {
    giveCare(doctorPrac);
    String t = token(doctor, "doctor");

    var onlyObs = call("GET", path() + "?types=observation,allergy", t, null);
    assertThat(types(json(onlyObs.body()))).containsExactly("observation", "allergy");

    String from = "from=" + BASE;
    String to = "to=" + BASE.plus(5, ChronoUnit.MINUTES);
    var range = call("GET", path() + "?" + from + "&" + to, t, null);
    assertThat(types(json(range.body()))).containsExactly("observation", "encounter");
  }

  @Test
  void keysetPagingWalksEveryItemOnceInOrder() throws Exception {
    giveCare(doctorPrac);
    String t = token(doctor, "doctor");

    JsonNode first = json(call("GET", path() + "?limit=3", t, null).body());
    assertThat(types(first)).containsExactly("condition", "observation", "encounter");
    String cursor = first.get("nextCursor").asString();

    var second = call("GET", path() + "?limit=3&cursor=" + cursor, t, null);
    assertThat(second.statusCode()).isEqualTo(200);
    JsonNode rest = json(second.body());
    assertThat(types(rest)).containsExactly("allergy");
    assertThat(rest.has("nextCursor")).isFalse();
  }

  @Test
  void aDoctorWithAnActiveBreakGlassReadsAndItIsAuditedAsEtreat() throws Exception {
    breakGlass(doctorPrac);

    var r = call("GET", path(), token(doctor, "doctor"), null);

    assertThat(r.statusCode()).isEqualTo(200);
    assertThat(types(json(r.body()))).hasSize(4);
    awaitRecords("success", 1);
    assertThat(records("success").get(0).getString("purposeOfUse")).isEqualTo("ETREAT");
  }

  @Test
  void aNurseReadsWithoutACareRelationshipAndItIsAudited() throws Exception {
    String nurse = "tl-nur-" + suffix;
    link(nurse, "Practitioner/prac-nur-" + suffix);

    var r = call("GET", path(), token(nurse, "nurse"), null);

    assertThat(r.statusCode()).isEqualTo(200);
    assertThat(types(json(r.body()))).hasSize(4);
    awaitRecords("success", 1);
    assertThat(records("success").get(0).getString("purposeOfUse")).isEqualTo("TREAT");
  }

  @Test
  void aDoctorWithoutCareOrBreakGlassIsDeniedAndAudited() throws Exception {
    var r = call("GET", path(), token(doctor, "doctor"), null);

    assertThat(r.statusCode()).isEqualTo(403);
    assertThat(r.body()).doesNotContain("Angina", "Penicillin");
    awaitRecords("denied", 1);
  }

  @Test
  void patientAdminDpoAndReceptionistAreDenied() throws Exception {
    String[] roles = {"patient", "admin", "dpo", "receptionist"};
    for (String role : roles) {
      String sub = "tl-" + role + "-" + suffix;
      link(sub, "patient".equals(role) ? "Patient/" + patientId : "Practitioner/prac-" + sub);
      var r = call("GET", path(), token(sub, role), null);
      assertThat(r.statusCode()).as(role).isEqualTo(403);
      assertThat(r.body()).as(role).doesNotContain("Angina", "Penicillin");
    }
    // An unrecognized receptionist role is rejected by the identity layer before authorization.
    awaitRecords("denied", 3);
    assertThat(records("denied"))
        .extracting(a -> a.get("actor", Document.class).getString("role"))
        .containsExactlyInAnyOrder("patient", "admin", "dpo");
  }

  @Test
  void invalidParametersAre400AndAnUnknownPatientIs404() throws Exception {
    giveCare(doctorPrac);
    String t = token(doctor, "doctor");
    for (String bad :
        new String[] {
          "?types=bogus",
          "?limit=0",
          "?limit=51",
          "?limit=x",
          "?from=yesterday",
          "?cursor=!!",
          "?from=2026-12-01T00:00:00Z&to=2026-11-01T00:00:00Z"
        }) {
      assertThat(call("GET", path() + bad, t, null).statusCode()).as(bad).isEqualTo(400);
    }
    String nurse = "tl-nur404-" + suffix;
    link(nurse, "Practitioner/prac-nur404-" + suffix);
    var r =
        call(
            "GET",
            "/api/v1/clinical/patients/0192f8a4-6c1e-7b2a-9f00-1a2b3c4d5eff/timeline",
            token(nurse, "nurse"),
            null);
    assertThat(r.statusCode()).isEqualTo(404);
  }
}
