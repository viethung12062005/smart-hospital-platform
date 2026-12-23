package org.shp.clinical.api;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Date;
import java.util.UUID;
import org.bson.Document;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.shp.clinical.ClinicalApiTestBase;
import org.shp.clinical.app.EncounterClosing;
import org.shp.clinical.app.Encounters;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.json.JsonMapper;

/** AC-04.1 over real HTTP: vital-sign range, diagnosis required to finish, one E6 event. */
class EncounterFlowApiTest extends ClinicalApiTestBase {
  private static final JsonMapper JSON = JsonMapper.builder().build();
  @Autowired Encounters encounters;

  @Test
  @DisplayName("TC-AC-04.1: SpO2 105 and finishing without a diagnosis are 422; with I48 it is 200")
  void vitalRangeAndDiagnosisAreEnforcedThenTheVisitFinishes() throws Exception {
    String encounter = UUID.randomUUID().toString();
    String patient = UUID.randomUUID().toString();
    String doctor = UUID.randomUUID().toString();
    String subject = "doctor-" + encounter;
    link(subject, "Practitioner/" + doctor);
    mongo.save(
        new Document("_id", doctor + "|" + patient)
            .append("validUntil", Date.from(Instant.now().plus(30, ChronoUnit.DAYS))),
        "care_relationships");
    Document resource =
        Document.parse(
            """
            {"resourceType":"Encounter","id":"%s","status":"in-progress",
             "class":{"system":"http://terminology.hl7.org/CodeSystem/v3-ActCode","code":"AMB"},
             "subject":{"reference":"Patient/%s"}}
            """
                .formatted(encounter, patient));
    encounters.create(
        encounter,
        patient,
        resource,
        new Document("status", "in-progress")
            .append("practitionerId", doctor)
            .append("appointmentId", UUID.randomUUID().toString()),
        "test");

    String spo2 =
        """
        {"resourceType":"Observation","status":"final",
         "category":[{"coding":[{"system":"http://terminology.hl7.org/CodeSystem/observation-category","code":"vital-signs"}]}],
         "code":{"coding":[{"system":"http://loinc.org","code":"59408-5"}]},
         "subject":{"reference":"Patient/%s"},"encounter":{"reference":"Encounter/%s"},
         "effectiveDateTime":"%s",
         "valueQuantity":{"value":105,"unit":"%%","system":"http://unitsofmeasure.org","code":"%%"}}
        """
            .formatted(
                patient, encounter, Instant.now().minusSeconds(60).truncatedTo(ChronoUnit.SECONDS));
    var outOfRange = call("POST", "/fhir/Observation", token(subject, "doctor"), spo2);
    assertThat(outOfRange.statusCode()).as(outOfRange.body()).isEqualTo(422);
    assertThat(errorCode(outOfRange.body())).isEqualTo("value-out-of-range");

    String finish = "/fhir/Encounter/" + encounter + "/$finish";
    var undiagnosed = call("POST", finish, token(subject, "doctor"), null);
    assertThat(undiagnosed.statusCode()).as(undiagnosed.body()).isEqualTo(422);
    assertThat(errorCode(undiagnosed.body())).isEqualTo("diagnosis-required");
    assertThat(finishedEvents(encounter)).isZero();

    String diagnosis =
        """
        {"resourceType":"Condition",
         "clinicalStatus":{"coding":[{"system":"http://terminology.hl7.org/CodeSystem/condition-clinical","code":"active"}]},
         "verificationStatus":{"coding":[{"system":"http://terminology.hl7.org/CodeSystem/condition-ver-status","code":"confirmed"}]},
         "category":[{"coding":[{"system":"http://terminology.hl7.org/CodeSystem/condition-category","code":"encounter-diagnosis"}]}],
         "code":{"coding":[{"system":"http://hl7.org/fhir/sid/icd-10","code":"I48"}]},
         "subject":{"reference":"Patient/%s"},"encounter":{"reference":"Encounter/%s"}}
        """
            .formatted(patient, encounter);
    var added = call("POST", "/fhir/Condition", token(subject, "doctor"), diagnosis);
    assertThat(added.statusCode()).as(added.body()).isEqualTo(201);

    var finished = call("POST", finish, token(subject, "doctor"), null);
    assertThat(finished.statusCode()).as(finished.body()).isEqualTo(200);
    assertThat(JSON.readTree(finished.body()).get("status").asString()).isEqualTo("finished");
    assertThat(finishedEvents(encounter)).isEqualTo(1);
  }

  private static String errorCode(String body) {
    return JSON.readTree(body)
        .path("issue")
        .path(0)
        .path("details")
        .path("coding")
        .path(0)
        .path("code")
        .asString();
  }

  private long finishedEvents(String encounter) {
    return mongo.findAll(Document.class, "outbox").stream()
        .map(Document::toJson)
        .filter(e -> e.contains(EncounterClosing.FINISHED_TYPE) && e.contains(encounter))
        .count();
  }
}
