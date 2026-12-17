package org.shp.clinical.api;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Date;
import java.util.List;
import java.util.UUID;
import org.bson.Document;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.shp.clinical.ClinicalApiTestBase;
import org.shp.web.auth.IdentityResolver;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;

/**
 * US-076, US-077 (CLN-33; 15 §3, §6, matrix ENC/OBS/COND/ALG-READ-LINKED): a link of scope {@code
 * records} or {@code full} reads the linked profile's visit results; every other link, and every
 * write, is denied. Real HTTP, real interceptors, real MongoDB. Fake data only.
 */
@Import(LinkedRecordsAccessApiTest.TestClock.class)
class LinkedRecordsAccessApiTest extends ClinicalApiTestBase {
  private static final List<String> TYPES =
      List.of("Encounter", "Observation", "Condition", "AllergyIntolerance");

  /** A clock the test advances to cross the 60-second identity cache window. */
  static final class MovableClock extends Clock {
    private volatile Duration offset = Duration.ZERO;

    void advance(Duration d) {
      offset = offset.plus(d);
    }

    void reset() {
      offset = Duration.ZERO;
    }

    @Override
    public ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
      return this;
    }

    @Override
    public Instant instant() {
      return Instant.now().plus(offset);
    }
  }

  @TestConfiguration
  static class TestClock {
    @Bean
    MovableClock movableClock() {
      return new MovableClock();
    }
  }

  @Autowired private MovableClock clock;

  private String self;
  private String child;
  private String sub;

  private String childFinished;
  private String childOpen;

  /** Ids by resource type, of the child's finished visit, the child's open visit and the caller. */
  private Ids finished;

  private Ids open;
  private Ids own;

  private record Ids(String encounter, String observation, String condition, String allergy) {
    String of(String type) {
      return switch (type) {
        case "Encounter" -> encounter;
        case "Observation" -> observation;
        case "Condition" -> condition;
        default -> allergy;
      };
    }
  }

  @BeforeEach
  void records() {
    clock.reset();
    self = id();
    child = id();
    sub = "linked-" + id();
    link(sub, "Patient/" + self);
    childFinished = id();
    childOpen = id();
    finished = seed(child, childFinished, "finished");
    open = seed(child, childOpen, "in-progress");
    own = seed(self, id(), "finished");
  }

  private static String id() {
    return UUID.randomUUID().toString();
  }

  private Ids seed(String patientId, String encounterId, String status) {
    var ids = new Ids(encounterId, id(), id(), id());
    insert("encounters", "Encounter", ids.encounter(), patientId, visit(status, encounterId));
    for (String type : List.of("Observation", "Condition")) {
      insert(
          type.equals("Observation") ? "observations" : "conditions",
          type,
          ids.of(type),
          patientId,
          new Document("encounterId", encounterId));
    }
    insert("allergy_intolerances", "AllergyIntolerance", ids.allergy(), patientId, new Document());
    return ids;
  }

  /** The appointment id is unique per Encounter (index). */
  private static Document visit(String status, String appointmentId) {
    return new Document("status", status).append("appointmentId", appointmentId);
  }

  private void insert(
      String collection, String type, String id, String patientId, Document search) {
    var resource = new Document("resourceType", type).append("id", id);
    if (type.equals("Encounter")) {
      resource.append("status", search.getString("status"));
    }
    mongo.insert(
        new Document("_id", id)
            .append("patientId", patientId)
            .append("versionId", 1)
            .append("resource", resource)
            .append("search", search),
        collection);
  }

  private void profileLink(String relationship, String scope, String status, Instant expiresAt) {
    mongo.insert(
        new Document("accountSub", sub)
            .append("patientId", child)
            .append("relationship", relationship)
            .append("scope", scope)
            .append("status", status)
            .append("establishedBy", "otp")
            .append("expiresAt", expiresAt == null ? null : Date.from(expiresAt))
            .append("createdAt", new Date()),
        "profile_links");
  }

  private HttpResponse<String> get(String path) throws Exception {
    return call("GET", path, token(sub, "patient"), null);
  }

  private HttpResponse<String> search(String type, String patientId) throws Exception {
    return get("/fhir/" + type + "?patient=" + patientId);
  }

  private void assertReadsTheChildsResults() throws Exception {
    for (String type : List.of("Encounter", "Observation", "Condition")) {
      assertThat(get("/fhir/" + type + "/" + finished.of(type)).statusCode())
          .as(type)
          .isEqualTo(200);
      assertThat(get("/fhir/" + type + "/" + open.of(type)).statusCode())
          .as("unfinished " + type)
          .isEqualTo(404);
    }
    for (String type : TYPES) {
      var res = search(type, child);
      assertThat(res.statusCode()).as(type).isEqualTo(200);
      assertThat(res.body()).as(type).contains(finished.of(type)).doesNotContain(own.of(type));
      if (!type.equals("AllergyIntolerance")) { // ALG-READ-LINKED has no encounter condition
        assertThat(res.body()).as("unfinished " + type).doesNotContain(open.of(type));
      }
      // without the parameter the search stays on the caller's own record
      assertThat(get("/fhir/" + type).body())
          .as(type)
          .contains(own.of(type))
          .doesNotContain(finished.of(type));
    }
  }

  /** The reads answer 404 and a search naming the child is forced back to the caller's record. */
  private void assertCannotReadTheChild() throws Exception {
    for (String type : List.of("Encounter", "Observation", "Condition")) {
      assertThat(get("/fhir/" + type + "/" + finished.of(type)).statusCode())
          .as(type)
          .isEqualTo(404);
    }
    for (String type : TYPES) {
      var res = search(type, child);
      assertThat(res.statusCode()).as(type).isEqualTo(200);
      assertThat(res.body())
          .as(type)
          .contains(own.of(type))
          .doesNotContain(finished.of(type))
          .doesNotContain(open.of(type));
    }
  }

  @Test
  void aGuardianReadsTheChildsVisitResultsAndTheAuditNamesTheChild() throws Exception {
    profileLink("guardian", "full", "active", null);

    assertReadsTheChildsResults();

    assertThat(auditRecords())
        .filteredOn(a -> ("Patient/" + child).equals(a.getString("onBehalfOf")))
        .isNotEmpty()
        .allSatisfy(a -> assertThat(a.getString("relationship")).isEqualTo("guardian"));
  }

  @Test
  void aProxyWithRecordsScopeReadsTheResults() throws Exception {
    profileLink("proxy", "records", "active", Instant.now().plus(1, ChronoUnit.DAYS));
    assertReadsTheChildsResults();
  }

  @Test
  void aBookingScopeLinkReadsNoResults() throws Exception {
    profileLink("proxy", "booking", "active", null);
    assertCannotReadTheChild();
    assertThat(auditRecords())
        .filteredOn(a -> ("Patient/" + child).equals(a.getString("onBehalfOf")))
        .hasSize(3) // the three reads by id
        .allSatisfy(a -> assertThat(a.getString("outcome")).isEqualTo("denied"));
  }

  @Test
  void anExpiredLinkReadsNoResults() throws Exception {
    profileLink("guardian", "full", "active", Instant.now().minus(1, ChronoUnit.MINUTES));
    assertCannotReadTheChild();
  }

  @Test
  void aRevokedLinkReadsNoResults() throws Exception {
    profileLink("guardian", "full", "revoked", null);
    assertCannotReadTheChild();
  }

  @Test
  void aPendingLinkReadsNoResults() throws Exception {
    profileLink("proxy", "records", "pending", null);
    assertCannotReadTheChild();
  }

  @Test
  void anAccountWithoutALinkReadsNoResults() throws Exception {
    assertCannotReadTheChild();
  }

  /**
   * AC-LK.4: access ends within 60 seconds of a revoke. {@link IdentityResolver} caches the
   * identity and its linked profiles for {@link IdentityResolver#LINK_TTL} (60 s), so once the
   * clock reaches the 60-second deadline the revoked link is re-read and denied.
   */
  @Test
  void aRevokedLinkIsDeniedAfterAnAllowedReadWithinSixtySeconds() throws Exception {
    profileLink("guardian", "full", "active", null);
    for (String type : List.of("Encounter", "Observation", "Condition")) {
      assertThat(get("/fhir/" + type + "/" + finished.of(type)).statusCode()).isEqualTo(200);
    }

    mongo.updateFirst(
        new org.springframework.data.mongodb.core.query.Query(
            org.springframework.data.mongodb.core.query.Criteria.where("accountSub").is(sub)),
        new org.springframework.data.mongodb.core.query.Update().set("status", "revoked"),
        "profile_links");

    clock.advance(IdentityResolver.LINK_TTL);
    assertThat(IdentityResolver.LINK_TTL).isLessThanOrEqualTo(Duration.ofSeconds(60));

    for (String type : List.of("Encounter", "Observation", "Condition")) {
      assertThat(get("/fhir/" + type + "/" + finished.of(type)).statusCode())
          .as("after revoke " + type)
          .isEqualTo(404);
    }
  }

  /**
   * 100 probes: a resource of an existing patient the caller is not linked to, and an id that does
   * not exist, answer with the same status and the same error body (ids and times masked), so a
   * caller cannot tell whether a record exists.
   */
  @Test
  void aHundredProbesCannotTellAnUnlinkedRecordFromAMissingOne() throws Exception {
    java.util.Set<String> answers = new java.util.HashSet<>();
    List<String> readTypes = List.of("Encounter", "Observation", "Condition");
    for (int i = 0; i < 100; i++) {
      String type = readTypes.get(i % readTypes.size());
      String target = (i % 2 == 0) ? finished.of(type) : id();
      var res = get("/fhir/" + type + "/" + target);
      answers.add(type + "|" + res.statusCode() + "|" + mask(res.body(), target));
    }
    // one distinct answer per resource type only: existing and missing ids never differ
    assertThat(answers).hasSize(readTypes.size());
    assertThat(answers).allSatisfy(a -> assertThat(a).contains("|404|"));
  }

  private static String mask(String body, String target) {
    return body == null
        ? ""
        : body.replace(target, "<id>")
            .replaceAll("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}", "<uuid>")
            .replaceAll("\\d{4}-\\d{2}-\\d{2}T[0-9:.]+Z?", "<time>");
  }

  @Test
  void aFullLinkGrantsNoWrite() throws Exception {
    profileLink("guardian", "full", "active", null);
    var res =
        call(
            "PUT",
            "/fhir/Condition/" + finished.condition(),
            token(sub, "patient"),
            "{\"resourceType\":\"Condition\"}",
            "If-Match",
            "W/\"1\"");
    assertThat(res.statusCode()).isEqualTo(403);
  }
}
