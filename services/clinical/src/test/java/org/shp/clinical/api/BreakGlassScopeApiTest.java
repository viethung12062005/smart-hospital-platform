package org.shp.clinical.api;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.bson.Document;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.shp.clinical.ClinicalApiTestBase;
import org.shp.clinical.app.BreakGlassService;
import org.shp.clinical.app.Encounters;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.json.JsonMapper;

/** TC-AC-10.1 / TC-AC-BG.1: an emergency session reads only, and stops after 60 minutes. */
class BreakGlassScopeApiTest extends ClinicalApiTestBase {
  private static final JsonMapper JSON = JsonMapper.builder().build();
  @Autowired Encounters encounters;

  String patient;
  String encounter;
  String finished;
  String owner;
  String emergency;
  String emergencyId;

  @BeforeEach
  void fixtures() {
    patient = UUID.randomUUID().toString();
    encounter = UUID.randomUUID().toString();
    finished = UUID.randomUUID().toString();
    String ownerId = UUID.randomUUID().toString();
    emergencyId = UUID.randomUUID().toString();
    owner = "bgs-owner-" + patient;
    emergency = "bgs-emergency-" + patient;
    link(owner, "Practitioner/" + ownerId);
    link(emergency, "Practitioner/" + emergencyId);
    mongo.insert(
        new Document("_id", patient)
            .append("patientId", patient)
            .append("versionId", 1)
            .append("resource", new Document("resourceType", "Patient").append("id", patient))
            .append("search", new Document("active", true)),
        "patients");
    mongo.save(
        new Document("_id", ownerId + "|" + patient)
            .append("validUntil", Date.from(Instant.now().plus(30, ChronoUnit.DAYS))),
        "care_relationships");
    seed(encounter, "in-progress", ownerId);
    seed(finished, "finished", ownerId);
  }

  private void seed(String id, String status, String practitioner) {
    Document resource =
        Document.parse(
            """
            {"resourceType":"Encounter","id":"%s","status":"%s",
             "class":{"system":"http://terminology.hl7.org/CodeSystem/v3-ActCode","code":"AMB"},
             "subject":{"reference":"Patient/%s"}}
            """
                .formatted(id, status, patient));
    encounters.create(
        id,
        patient,
        resource,
        new Document("status", status)
            .append("practitionerId", practitioner)
            .append("appointmentId", UUID.randomUUID().toString()),
        "test");
  }

  private void session(Instant expiresAt) {
    mongo.save(
        new Document("_id", emergencyId + "|" + patient)
            .append("practitionerId", emergencyId)
            .append("patientId", patient)
            .append("reason", "Patient unconscious, emergency access for a test")
            .append("startedAt", Date.from(expiresAt.minus(Duration.ofMinutes(60))))
            .append("expiresAt", Date.from(expiresAt)),
        BreakGlassService.COLLECTION);
  }

  private String observation() {
    return """
    {"resourceType":"Observation","status":"final",
     "category":[{"coding":[{"system":"http://terminology.hl7.org/CodeSystem/observation-category","code":"vital-signs"}]}],
     "code":{"coding":[{"system":"http://loinc.org","code":"59408-5"}]},
     "subject":{"reference":"Patient/%s"},"encounter":{"reference":"Encounter/%s"},
     "effectiveDateTime":"%s",
     "valueQuantity":{"value":97,"unit":"%%","system":"http://unitsofmeasure.org","code":"%%"}}
    """
        .formatted(
            patient, encounter, Instant.now().minusSeconds(60).truncatedTo(ChronoUnit.SECONDS));
  }

  private String condition() {
    return """
    {"resourceType":"Condition",
     "clinicalStatus":{"coding":[{"system":"http://terminology.hl7.org/CodeSystem/condition-clinical","code":"active"}]},
     "verificationStatus":{"coding":[{"system":"http://terminology.hl7.org/CodeSystem/condition-ver-status","code":"confirmed"}]},
     "category":[{"coding":[{"system":"http://terminology.hl7.org/CodeSystem/condition-category","code":"encounter-diagnosis"}]}],
     "code":{"coding":[{"system":"http://hl7.org/fhir/sid/icd-10","code":"I48"}]},
     "subject":{"reference":"Patient/%s"},"encounter":{"reference":"Encounter/%s"}}
    """
        .formatted(patient, encounter);
  }

  private String allergy() {
    return """
    {"resourceType":"AllergyIntolerance",
     "clinicalStatus":{"coding":[{"system":"http://terminology.hl7.org/CodeSystem/allergyintolerance-clinical","code":"active"}]},
     "code":{"text":"Penicillin (test)"},"patient":{"reference":"Patient/%s"},"criticality":"high"}
    """
        .formatted(patient);
  }

  private String createdId(String path, String body) throws Exception {
    var r = call("POST", path, token(owner, "doctor"), body);
    assertThat(r.statusCode()).as(path + " " + r.body()).isEqualTo(201);
    return JSON.readTree(r.body()).get("id").asString();
  }

  @Test
  @DisplayName("TC-AC-10.1: during an emergency session every clinical write is 403")
  void anActiveSessionAllowsReadsButNoWrite() throws Exception {
    String conditionId = createdId("/fhir/Condition", condition());
    String allergyId = createdId("/fhir/AllergyIntolerance", allergy());
    session(Instant.now().plus(Duration.ofMinutes(60)));
    String bearer = token(emergency, "doctor");

    // The session is live: the same caller can read.
    var read = call("GET", "/fhir/Condition?patient=" + patient, bearer, null);
    assertThat(read.statusCode()).as(read.body()).isEqualTo(200);
    var readPatient = call("GET", "/fhir/Patient/" + patient, bearer, null);
    assertThat(readPatient.statusCode()).as(readPatient.body()).isEqualTo(200);

    Map<String, HttpResponse<String>> writes = new LinkedHashMap<>();
    writes.put("observation", call("POST", "/fhir/Observation", bearer, observation()));
    writes.put("condition", call("POST", "/fhir/Condition", bearer, condition()));
    writes.put(
        "condition update",
        call("PUT", "/fhir/Condition/" + conditionId, bearer, condition(), "If-Match", "W/\"1\""));
    writes.put("allergy", call("POST", "/fhir/AllergyIntolerance", bearer, allergy()));
    writes.put(
        "allergy update",
        call(
            "PUT",
            "/fhir/AllergyIntolerance/" + allergyId,
            bearer,
            allergy(),
            "If-Match",
            "W/\"1\""));
    writes.put("start", call("POST", "/fhir/Encounter/" + encounter + "/$start", bearer, null));
    writes.put("finish", call("POST", "/fhir/Encounter/" + encounter + "/$finish", bearer, null));
    writes.put(
        "encounter update",
        call(
            "PUT",
            "/fhir/Encounter/" + encounter,
            bearer,
            encounters.find(encounter).orElseThrow().resource().toJson(),
            "If-Match",
            "W/\"1\""));
    writes.put(
        "addendum",
        call(
            "POST",
            "/fhir/Encounter/" + finished + "/$addendum",
            bearer,
            "{\"text\":\"Test addendum\"}",
            "If-Match",
            "W/\"1\""));

    writes.forEach(
        (name, r) -> assertThat(r.statusCode()).as(name + " " + r.body()).isEqualTo(403));
    assertThat(encounters.find(encounter).orElseThrow().version()).isEqualTo(1);
    assertThat(encounters.find(finished).orElseThrow().version()).isEqualTo(1);
  }

  @Test
  @DisplayName("TC-AC-BG.1: after 60 minutes the reads are 403 again")
  void anExpiredSessionNoLongerReads() throws Exception {
    String bearer = token(emergency, "doctor");
    var started =
        call(
            "POST",
            "/api/v1/clinical/break-glass",
            bearer,
            JSON.writeValueAsString(
                Map.of(
                    "patientId",
                    patient,
                    "reason",
                    "Patient unconscious, emergency access for a test")));
    assertThat(started.statusCode()).as(started.body()).isEqualTo(201);
    Document stored =
        mongo.findById(emergencyId + "|" + patient, Document.class, BreakGlassService.COLLECTION);
    assertThat(
            Duration.between(
                stored.getDate("startedAt").toInstant(), stored.getDate("expiresAt").toInstant()))
        .isEqualTo(Duration.ofMinutes(60));

    ttlMonitor(false);
    try {
      // Now started 61 minutes ago. The margin also absorbs small steps of the host clock.
      session(Instant.now().minus(Duration.ofMinutes(1)));

      List<String> reads = new ArrayList<>();
      reads.add("/fhir/Patient/" + patient);
      reads.add("/fhir/Condition?patient=" + patient);
      reads.add("/fhir/Observation?patient=" + patient);
      reads.add("/fhir/Encounter?patient=" + patient);
      reads.add("/fhir/AllergyIntolerance?patient=" + patient);
      reads.add("/api/v1/clinical/patients/" + patient + "/timeline");
      for (String path : reads) {
        var r = call("GET", path, bearer, null);
        assertThat(r.statusCode()).as(path + " " + r.body()).isEqualTo(403);
      }
      // Still stored, so the refusals came from the expiry check.
      assertThat(
              mongo.findById(
                  emergencyId + "|" + patient, Document.class, BreakGlassService.COLLECTION))
          .isNotNull();
    } finally {
      ttlMonitor(true);
    }
  }

  /** The TTL index removes an expired session within a minute, which would hide a missing check. */
  private void ttlMonitor(boolean enabled) {
    mongo
        .getMongoDatabaseFactory()
        .getMongoDatabase("admin")
        .runCommand(new Document("setParameter", 1).append("ttlMonitorEnabled", enabled));
  }
}
