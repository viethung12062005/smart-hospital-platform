package org.shp.clinical.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Date;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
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
import org.shp.clinical.app.TimelineDocuments;
import org.shp.clinical.domain.CareRelationship;
import org.shp.clinical.infra.MongoObservations;
import org.shp.clinical.infra.PatientRepository;
import org.shp.events.CloudEvents;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import tools.jackson.databind.JsonNode;

/**
 * CLN-23 / C19 on real HTTP, real authorization and a real MongoDB: chronological merge, filters,
 * keyset paging, and an audit record for every allow and deny. By default the document service is
 * stubbed as unreachable so existing tests exercise controlled degradation; dedicated tests stub
 * happy-path and slow responses. Fake data only.
 */
@Import(TimelineApiTest.StubDocumentsConfig.class)
class TimelineApiTest extends ClinicalApiTestBase {
  static final Instant BASE = Instant.parse("2026-11-20T02:00:00Z");

  @TestConfiguration
  static class StubDocumentsConfig {
    @Bean
    @Primary
    StubTimelineDocuments stubTimelineDocuments() {
      return new StubTimelineDocuments();
    }
  }

  static final class StubTimelineDocuments implements TimelineDocuments {
    private static final TimelineDocuments UNREACHABLE =
        (patientId, limit) -> {
          throw new RuntimeException("document service unreachable");
        };

    private volatile TimelineDocuments delegate = UNREACHABLE;

    void reset() {
      this.delegate = UNREACHABLE;
    }

    void use(TimelineDocuments delegate) {
      this.delegate = delegate;
    }

    @Override
    public List<Entry> list(String patientId, int limit) {
      return delegate.list(patientId, limit);
    }
  }

  @Autowired PatientRepository patients;
  @Autowired Encounters encounters;
  @Autowired Observations observations;
  @Autowired Conditions conditions;
  @Autowired Allergies allergies;
  @Autowired CareRelationships care;
  @Autowired StubTimelineDocuments documents;

  String patientId;
  String suffix;
  String doctor;
  String doctorPrac;

  @BeforeEach
  void fixtures() {
    documents.reset();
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

  @Test
  void documentsMergeNewestFirstWithoutPartialWhenDocumentServiceSucceeds() throws Exception {
    giveCare(doctorPrac);
    String docNewest = id();
    String docMiddle = id();
    Instant newestAt = BASE.plus(15, ChronoUnit.MINUTES);
    Instant middleAt = BASE.plus(7, ChronoUnit.MINUTES);
    documents.use((pid, limit) -> {
      assertThat(pid).isEqualTo(patientId);
      return List.of(
          new TimelineDocuments.Entry(docMiddle, "ECG report", "diagnostic", middleAt),
          new TimelineDocuments.Entry(docNewest, "Discharge summary", "discharge", newestAt));
    });

    var r = call("GET", path(), token(doctor, "doctor"), null);

    assertThat(r.statusCode()).isEqualTo(200);
    JsonNode body = json(r.body());
    // C19 omits the partial field when the service's list of incomplete sources is empty.
    assertThat(body.has("partial")).isFalse();
    assertThat(types(body))
        .containsExactly(
            "document", "condition", "document", "observation", "encounter", "allergy");
    JsonNode first = body.get("items").get(0);
    assertThat(first.get("id").asString()).isEqualTo(docNewest);
    assertThat(first.get("time").asString()).isEqualTo(newestAt.toString());
    assertThat(first.get("title").asString()).isEqualTo("Discharge summary");
    assertThat(first.get("summary").asString()).isEqualTo("discharge");
    assertThat(first.get("ref").asString()).isEqualTo("DocumentReference/" + docNewest);
    assertThat(body.get("items").get(2).get("id").asString()).isEqualTo(docMiddle);
  }

  @Test
  void slowDocumentServiceDegradesAtDeadlineWithPartialDocument() throws Exception {
    giveCare(doctorPrac);
    String doctorToken = token(doctor, "doctor");
    // Warm the HTTP path and Mongo queries before measuring the document deadline.
    assertThat(call("GET", path(), doctorToken, null).statusCode()).isEqualTo(200);
    CountDownLatch dispatched = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    documents.use((pid, limit) -> {
      dispatched.countDown();
      try {
        release.await(5, TimeUnit.SECONDS);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
      return List.of(
          new TimelineDocuments.Entry(
              id(), "Late lab report", "lab", BASE.plus(20, ChronoUnit.MINUTES)));
    });

    long started = System.nanoTime();
    try {
      var r = call("GET", path(), doctorToken, null);
      long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);

      assertThat(r.statusCode()).isEqualTo(200);
      JsonNode body = json(r.body());
      assertThat(types(body)).containsExactly("condition", "observation", "encounter", "allergy");
      assertThat(body.get("partial").valueStream().map(JsonNode::asString))
          .containsExactly("document");
      assertThat(dispatched.getCount()).isZero();
      assertThat(elapsedMs)
          .as("timeline HTTP response time in milliseconds")
          .isBetween(250L, 1_000L);
    } finally {
      release.countDown();
    }
  }

  @Test
  void multiPageKeysetPaginationWithRangeFilterNeverDropsOlderItems() throws Exception {
    giveCare(doctorPrac);
    Instant from = BASE.minus(2, ChronoUnit.HOURS);
    Instant to = BASE.plus(10, ChronoUnit.MINUTES);

    // More than the former 1,000-row source cap are newer than `to`.
    List<String> excludedIds = new ArrayList<>();
    List<Document> newerObservations = new ArrayList<>();
    for (int i = 0; i < 1_001; i++) {
      String obsId = id();
      excludedIds.add(obsId);
      newerObservations.add(
          new Document("_id", obsId)
              .append("patientId", patientId)
              .append("versionId", 1)
              .append("resource", new Document("resourceType", "Observation").append("id", obsId))
              .append("search", new Document("effective", Date.from(to.plusSeconds(i + 1L)))));
    }
    mongo.insert(newerObservations, MongoObservations.COLLECTION);

    // Older item strictly before `from` must be excluded.
    String beforeFromId = id();
    excludedIds.add(beforeFromId);
    observations.create(
        beforeFromId,
        patientId,
        new Document("resourceType", "Observation")
            .append("id", beforeFromId)
            .append("code", new Document("text", "Pre-range HR")),
        new Document("encounterId", id())
            .append("effective", Date.from(BASE.minus(3, ChronoUnit.HOURS))),
        "seed");

    // Two observations sharing the exact same older timestamp to exercise (time desc, kind asc, id
    // asc).
    Instant tiedAt = BASE.minus(90, ChronoUnit.MINUTES);
    String tieA = id();
    String tieB = id();
    for (String obsId : List.of(tieA, tieB)) {
      observations.create(
          obsId,
          patientId,
          new Document("resourceType", "Observation")
              .append("id", obsId)
              .append("code", new Document("text", "Tied HR")),
          new Document("encounterId", id()).append("effective", Date.from(tiedAt)),
          "seed");
    }
    List<String> tiedSorted = List.of(tieA, tieB).stream().sorted().toList();

    // Oldest in-range item right on the inclusive `from` boundary.
    String oldestEncId = id();
    encounters.create(
        oldestEncId,
        patientId,
        new Document("resourceType", "Encounter")
            .append("id", oldestEncId)
            .append("reasonCode", List.of(new Document("text", "Initial triage"))),
        new Document("status", "finished")
            .append("appointmentId", id())
            .append("practitionerId", doctorPrac)
            .append("periodStart", Date.from(from))
            .append("serviceType", "triage"),
        "seed");

    String inRangeDocId = id();
    String afterToDocId = id();
    excludedIds.add(afterToDocId);
    documents.use((pid, limit) ->
        List.of(
            new TimelineDocuments.Entry(
                inRangeDocId, "Lab panel", "lab", BASE.minus(30, ChronoUnit.MINUTES)),
            new TimelineDocuments.Entry(
                afterToDocId, "Future note", "note", BASE.plus(40, ChronoUnit.MINUTES))));

    String t = token(doctor, "doctor");
    String baseQuery = path() + "?from=" + from + "&to=" + to + "&limit=2";
    List<JsonNode> collected = new ArrayList<>();
    String cursor = null;
    int pages = 0;
    do {
      String url = cursor == null ? baseQuery : baseQuery + "&cursor=" + cursor;
      var r = call("GET", url, t, null);
      assertThat(r.statusCode()).isEqualTo(200);
      JsonNode body = json(r.body());
      assertThat(body.has("partial")).isFalse();
      assertThat(body.get("items").size()).isEqualTo(2);
      body.get("items").valueStream().forEach(collected::add);
      cursor = body.has("nextCursor") ? body.get("nextCursor").asString() : null;
      pages++;
    } while (cursor != null && pages <= 10);

    assertThat(cursor).isNull();
    assertThat(pages).isEqualTo(4);
    assertThat(collected.stream().map(i -> i.get("type").asString()).toList())
        .containsExactly(
            "condition",
            "observation",
            "encounter",
            "document",
            "allergy",
            "observation",
            "observation",
            "encounter");
    List<String> collectedIds = collected.stream().map(i -> i.get("id").asString()).toList();
    assertThat(collectedIds).doesNotHaveDuplicates();
    assertThat(collectedIds).doesNotContainAnyElementsOf(excludedIds);
    assertThat(collectedIds.get(3)).isEqualTo(inRangeDocId);
    assertThat(collectedIds.subList(5, 7)).containsExactlyElementsOf(tiedSorted);
    assertThat(collectedIds.get(7)).isEqualTo(oldestEncId);
  }

  @Test
  void crossCollectionSameTimestampAndIdNeverDropsItem() throws Exception {
    giveCare(doctorPrac);
    documents.use((pid, limit) -> List.of());

    Instant sharedAt = BASE.plus(30, ChronoUnit.MINUTES);
    String sharedId = id();

    encounters.create(
        sharedId,
        patientId,
        new Document("resourceType", "Encounter")
            .append("id", sharedId)
            .append("reasonCode", List.of(new Document("text", "Shared timestamp encounter"))),
        new Document("status", "finished")
            .append("appointmentId", id())
            .append("practitionerId", doctorPrac)
            .append("periodStart", Date.from(sharedAt))
            .append("serviceType", "cardiology"),
        "seed");

    observations.create(
        sharedId,
        patientId,
        new Document("resourceType", "Observation")
            .append("id", sharedId)
            .append("code", new Document("text", "Shared timestamp observation")),
        new Document("encounterId", sharedId).append("effective", Date.from(sharedAt)),
        "seed");

    String t = token(doctor, "doctor");
    String baseQuery = path() + "?from=" + sharedAt + "&to=" + sharedAt + "&limit=1";

    var page1Resp = call("GET", baseQuery, t, null);
    assertThat(page1Resp.statusCode()).isEqualTo(200);
    JsonNode page1 = json(page1Resp.body());
    assertThat(page1.get("items").size()).isEqualTo(1);
    assertThat(page1.has("nextCursor")).isTrue();
    String cursor = page1.get("nextCursor").asString();

    var page2Resp = call("GET", baseQuery + "&cursor=" + cursor, t, null);
    assertThat(page2Resp.statusCode()).isEqualTo(200);
    JsonNode page2 = json(page2Resp.body());
    assertThat(page2.get("items").size()).isEqualTo(1);
    assertThat(page2.has("nextCursor")).isFalse();

    JsonNode item1 = page1.get("items").get(0);
    JsonNode item2 = page2.get("items").get(0);
    assertThat(List.of(item1.get("type").asString(), item2.get("type").asString()))
        .containsExactly("encounter", "observation");
    assertThat(List.of(item1.get("id").asString(), item2.get("id").asString()))
        .containsExactly(sharedId, sharedId);
  }

  @Test
  void legacyTwoPartCursorResumesCleanlyAtEqualTimestamp() throws Exception {
    giveCare(doctorPrac);
    documents.use((pid, limit) -> List.of());

    Instant ts = BASE.plus(45, ChronoUnit.MINUTES);
    List<String> sortedIds = List.of(id(), id()).stream().sorted().toList();
    String idA = sortedIds.get(0);
    String idB = sortedIds.get(1);

    for (String obsId : sortedIds) {
      observations.create(
          obsId,
          patientId,
          new Document("resourceType", "Observation")
              .append("id", obsId)
              .append("code", new Document("text", "Legacy cursor HR")),
          new Document("encounterId", id()).append("effective", Date.from(ts)),
          "seed");
    }

    String legacyCursor =
        Base64.getUrlEncoder()
            .withoutPadding()
            .encodeToString((ts.toEpochMilli() + "|" + idA).getBytes(StandardCharsets.UTF_8));

    var r =
        call(
            "GET",
            path() + "?from=" + ts + "&to=" + ts + "&limit=10&cursor=" + legacyCursor,
            token(doctor, "doctor"),
            null);

    assertThat(r.statusCode()).isEqualTo(200);
    JsonNode body = json(r.body());
    assertThat(body.get("items").valueStream().map(i -> i.get("id").asString()).toList())
        .containsExactly(idB);
    assertThat(body.has("nextCursor")).isFalse();
  }

  @Test
  void bloodPressureComponentObservationFormatsPairedSummary() throws Exception {
    giveCare(doctorPrac);
    documents.use((pid, limit) -> List.of());

    String bpId = id();
    Instant bpAt = BASE.plus(15, ChronoUnit.MINUTES);
    observations.create(
        bpId,
        patientId,
        new Document("resourceType", "Observation")
            .append("id", bpId)
            .append(
                "code",
                new Document("text", "Blood pressure")
                    .append(
                        "coding",
                        List.of(
                            new Document("system", "http://loinc.org").append("code", "85354-9"))))
            .append(
                "component",
                List.of(
                    new Document(
                            "code",
                            new Document(
                                "coding",
                                List.of(
                                    new Document("system", "http://loinc.org")
                                        .append("code", "8480-6"))))
                        .append("valueQuantity", new Document("value", 120).append("unit", "mmHg")),
                    new Document(
                            "code",
                            new Document(
                                "coding",
                                List.of(
                                    new Document("system", "http://loinc.org")
                                        .append("code", "8462-4"))))
                        .append(
                            "valueQuantity", new Document("value", 80).append("unit", "mmHg")))),
        new Document("encounterId", id()).append("effective", Date.from(bpAt)),
        "seed");

    var r = call("GET", path(), token(doctor, "doctor"), null);

    assertThat(r.statusCode()).isEqualTo(200);
    JsonNode body = json(r.body());
    JsonNode bpItem = body.get("items").get(0);
    assertThat(bpItem.get("id").asString()).isEqualTo(bpId);
    assertThat(bpItem.get("type").asString()).isEqualTo("observation");
    assertThat(bpItem.get("title").asString()).isEqualTo("Blood pressure");
    assertThat(bpItem.get("summary").asString()).isEqualTo("120/80 mmHg");
  }
}
