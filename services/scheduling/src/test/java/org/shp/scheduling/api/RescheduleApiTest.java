package org.shp.scheduling.api;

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
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.shp.authz.LinkedProfile;
import org.shp.scheduling.app.BookingTestSupport;
import org.shp.scheduling.domain.AppointmentFhir;
import org.shp.scheduling.domain.SlotAvailabilityChangedEvent;
import org.shp.scheduling.infra.FakePatientClient;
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
import org.springframework.context.event.EventListener;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpHeaders;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.rabbitmq.RabbitMQContainer;
import org.testcontainers.utility.DockerImageName;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * SCH-19 (US-017, US-019): S15 {@code POST /fhir/Appointment/{id}/$reschedule} end to end on real
 * PostgreSQL 16 and the real authorization, identity and idempotency filters. Synthetic ids and
 * subjects only.
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {
      "shp.auth.authority=" + RescheduleApiTest.TestSecurityConfig.ISSUER,
      "shp.auth.audience=" + RescheduleApiTest.TestSecurityConfig.AUDIENCE,
      "shp.events.validate-schema=true"
    })
@Testcontainers
@Import(RescheduleApiTest.TestSecurityConfig.class)
class RescheduleApiTest {
  @Container @ServiceConnection
  static final PostgreSQLContainer DB =
      new PostgreSQLContainer(
          DockerImageName.parse(
                  System.getenv().getOrDefault("SHP_TEST_POSTGRES_IMAGE", "postgres:16-alpine"))
              .asCompatibleSubstituteFor("postgres"));

  @Container @ServiceConnection
  static final RabbitMQContainer BUS =
      new RabbitMQContainer(
          DockerImageName.parse(
                  System.getenv().getOrDefault("SHP_TEST_RABBITMQ_IMAGE", "rabbitmq:4-management"))
              .asCompatibleSubstituteFor("rabbitmq"));

  private static final JsonMapper JSON = JsonMapper.builder().build();

  @Autowired Environment env;
  @Autowired TestSecurityConfig.FakeIdentityLinkClient identityLinks;
  @Autowired JdbcClient jdbc;
  @Autowired FakePatientClient patients;
  @Autowired Clock clock;
  @Autowired TestSecurityConfig.SlotEvents slotEvents;

  @TestConfiguration
  static class TestSecurityConfig {
    static final String ISSUER = "https://idp.test/realms/shp";
    static final String AUDIENCE = "shp-api";
    static final byte[] KEY =
        "test-only-signing-key-32-bytes-minimum!!".getBytes(StandardCharsets.UTF_8);

    @Bean
    @Primary
    JwtDecoder testJwtDecoder(ShpAuthProperties props, Clock clock) {
      var d =
          NimbusJwtDecoder.withSecretKey(new SecretKeySpec(KEY, "HmacSHA256"))
              .macAlgorithm(MacAlgorithm.HS256)
              .build();
      d.setJwtValidator(ShpJwt.validator(props, clock));
      return d;
    }

    @Bean
    @Primary
    FakePatientClient fakePatientClient() {
      return new FakePatientClient();
    }

    @Bean
    @Primary
    FakeIdentityLinkClient fakeIdentityLinkClient() {
      return new FakeIdentityLinkClient();
    }

    @Bean
    SlotEvents slotEvents() {
      return new SlotEvents();
    }

    static class SlotEvents {
      final List<SlotAvailabilityChangedEvent> received =
          new java.util.concurrent.CopyOnWriteArrayList<>();

      @EventListener
      void on(SlotAvailabilityChangedEvent event) {
        received.add(event);
      }
    }

    static class FakeIdentityLinkClient implements IdentityLinkClient {
      final Map<String, IdentityLink> links = new ConcurrentHashMap<>();

      @Override
      public Optional<IdentityLink> find(String subject) {
        return Optional.ofNullable(links.get(subject));
      }
    }
  }

  private BookingTestSupport data;
  private UUID doctor;
  private UUID schedule;
  private int counter;

  private static final UUID PATIENT_A = UUID.fromString("0192f8a4-0000-7000-8000-00000000000a");
  private static final UUID PATIENT_B = UUID.fromString("0192f8a4-0000-7000-8000-00000000000b");
  private static final UUID CHILD = UUID.fromString("0192f8a4-0000-7000-8000-00000000000c");
  private static final UUID EXPIRED_CHILD = UUID.fromString("0192f8a4-0000-7000-8000-00000000000d");
  private String patientAToken;
  private String nurseToken;

  @BeforeEach
  void seed() {
    data = new BookingTestSupport(jdbc);
    data.clean();
    identityLinks.links.clear();
    patients.clear();
    slotEvents.received.clear();
    doctor = UUID.randomUUID();
    schedule = data.schedule(doctor, "cardiology");
    counter = 0;
    identityLinks.links.put("patient-a", new IdentityLink("Patient", PATIENT_A.toString(), false));
    identityLinks.links.put("patient-b", new IdentityLink("Patient", PATIENT_B.toString(), false));
    identityLinks.links.put(
        "guardian-1",
        new IdentityLink(
            "Patient",
            PATIENT_A.toString(),
            false,
            List.of(
                new LinkedProfile(CHILD.toString(), "guardian", "booking", null),
                new LinkedProfile(
                    EXPIRED_CHILD.toString(),
                    "proxy",
                    "booking",
                    clock.instant().minusSeconds(3600)))));
    identityLinks.links.put(
        "nurse-1", new IdentityLink("Practitioner", UUID.randomUUID().toString(), false));
    identityLinks.links.put("doctor-1", new IdentityLink("Practitioner", doctor.toString(), false));
    identityLinks.links.put(
        "admin-1", new IdentityLink("Practitioner", UUID.randomUUID().toString(), false));
    patientAToken = token("patient-a", List.of("patient"));
    nurseToken = token("nurse-1", List.of("nurse"));
  }

  private static String token(String subject, List<String> roles) {
    try {
      Instant now = Instant.now();
      var claims =
          new JWTClaimsSet.Builder()
              .issuer(TestSecurityConfig.ISSUER)
              .subject(subject)
              .audience(TestSecurityConfig.AUDIENCE)
              .claim("roles", roles)
              .claim("amr", List.of("pwd", "mfa"))
              .issueTime(Date.from(now.minusSeconds(60)))
              .notBeforeTime(Date.from(now.minusSeconds(60)))
              .expirationTime(Date.from(now.plusSeconds(600)));
      var jwt = new SignedJWT(new JWSHeader(JWSAlgorithm.HS256), claims.build());
      jwt.sign(new MACSigner(TestSecurityConfig.KEY));
      return jwt.serialize();
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }

  private URI url(String path) {
    return URI.create("http://localhost:" + env.getProperty("local.server.port") + path);
  }

  private Instant start(long days) {
    return Instant.now()
        .plus(days, ChronoUnit.DAYS)
        .truncatedTo(ChronoUnit.SECONDS)
        .plusSeconds(900L * ++counter);
  }

  private UUID freeSlot(long days) {
    return data.slot(schedule, doctor, "cardiology", "free", start(days));
  }

  private static String bookParams(UUID slot, UUID patient) {
    var sb = new StringBuilder("{\"resourceType\":\"Parameters\",\"parameter\":[");
    sb.append("{\"name\":\"slot\",\"valueReference\":{\"reference\":\"Slot/%s\"}}".formatted(slot));
    if (patient != null) {
      sb.append(
          ",{\"name\":\"patient\",\"valueReference\":{\"reference\":\"Patient/%s\"}}"
              .formatted(patient));
    }
    return sb.append("]}").toString();
  }

  private static String plainBody(UUID slot, String comment) {
    if (comment == null) {
      return "{\"slot\":{\"reference\":\"Slot/%s\"}}".formatted(slot);
    }
    return "{\"slot\":{\"reference\":\"Slot/%s\"},\"comment\":\"%s\"}".formatted(slot, comment);
  }

  private static String fhirBody(UUID slot, String comment) {
    var sb = new StringBuilder("{\"resourceType\":\"Parameters\",\"parameter\":[");
    sb.append("{\"name\":\"slot\",\"valueReference\":{\"reference\":\"Slot/%s\"}}".formatted(slot));
    if (comment != null) {
      sb.append(",{\"name\":\"comment\",\"valueString\":\"%s\"}".formatted(comment));
    }
    return sb.append("]}").toString();
  }

  private HttpResponse<String> book(String bearer, String key, String body) throws Exception {
    var b =
        HttpRequest.newBuilder(url("/fhir/Appointment/$book"))
            .header(HttpHeaders.CONTENT_TYPE, "application/fhir+json")
            .POST(HttpRequest.BodyPublishers.ofString(body));
    if (bearer != null) {
      b.header(HttpHeaders.AUTHORIZATION, "Bearer " + bearer);
    }
    if (key != null) {
      b.header("Idempotency-Key", key);
    }
    try (var client = HttpClient.newHttpClient()) {
      return client.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }
  }

  private HttpResponse<String> reschedule(
      String bearer, String key, UUID id, String ifMatch, String contentType, String body)
      throws Exception {
    var b =
        HttpRequest.newBuilder(url("/fhir/Appointment/" + id + "/$reschedule"))
            .header(HttpHeaders.CONTENT_TYPE, contentType)
            .POST(HttpRequest.BodyPublishers.ofString(body));
    if (bearer != null) {
      b.header(HttpHeaders.AUTHORIZATION, "Bearer " + bearer);
    }
    if (key != null) {
      b.header("Idempotency-Key", key);
    }
    if (ifMatch != null) {
      b.header(HttpHeaders.IF_MATCH, ifMatch);
    }
    try (var client = HttpClient.newHttpClient()) {
      return client.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }
  }

  private UUID bookedIn(long minutes) throws Exception {
    return bookedIn(patientAToken, null, minutes);
  }

  private UUID bookedIn(String bearer, UUID patient, long minutes) throws Exception {
    Instant at = Instant.now().plus(minutes, ChronoUnit.MINUTES).truncatedTo(ChronoUnit.SECONDS);
    UUID slot = data.slot(schedule, doctor, "cardiology", "free", at.plusSeconds(900L * ++counter));
    var res = book(bearer, "key-seed-%04d".formatted(counter), bookParams(slot, patient));
    assertThat(res.statusCode()).isEqualTo(201);
    return UUID.fromString(JSON.readTree(res.body()).path("id").asString());
  }

  private int count(String sql) {
    return jdbc.sql(sql).query(Integer.class).single();
  }

  private String slotStatus(UUID slotId) {
    return jdbc.sql("SELECT status FROM scheduling.slot WHERE id = ?")
        .param(slotId)
        .query(String.class)
        .single();
  }

  private UUID slotOfAppointment(UUID appointmentId) {
    return jdbc.sql("SELECT slot_id FROM scheduling.appointment WHERE id = ?")
        .param(appointmentId)
        .query(UUID.class)
        .single();
  }

  private static String errorCode(HttpResponse<String> res) {
    return JSON.readTree(res.body())
        .path("issue")
        .path(0)
        .path("details")
        .path("coding")
        .path(0)
        .path("code")
        .asString();
  }

  @Test
  @DisplayName(
      "201: patient reschedules with plain JSON; old cancelled, new booked, single E3 event, cache invalidated")
  void patientReschedulesWithPlainJson() throws Exception {
    UUID oldId = bookedIn(3 * 24 * 60L);
    UUID oldSlot = slotOfAppointment(oldId);
    UUID otherDoctor = UUID.randomUUID();
    UUID otherSchedule = data.schedule(otherDoctor, "dermatology");
    UUID newSlot = data.slot(otherSchedule, otherDoctor, "dermatology", "free", start(5));
    slotEvents.received.clear();

    var res =
        reschedule(
            patientAToken,
            "key-resched-001",
            oldId,
            "W/\"1\"",
            "application/json",
            plainBody(newSlot, "Prefer morning"));

    assertThat(res.statusCode()).isEqualTo(201);
    assertThat(res.headers().firstValue(HttpHeaders.ETAG)).contains("W/\"1\"");
    JsonNode created = JSON.readTree(res.body());
    UUID newId = UUID.fromString(created.path("id").asString());
    assertThat(newId).isNotEqualTo(oldId);
    assertThat(res.headers().firstValue(HttpHeaders.LOCATION).orElse(""))
        .isEqualTo("/fhir/Appointment/" + newId + "/_history/1");
    assertThat(created.path("status").asString()).isEqualTo("booked");
    assertThat(created.path("comment").asString()).isEqualTo("Prefer morning");
    assertThat(created.path("slot").path(0).path("reference").asString())
        .isEqualTo("Slot/" + newSlot);
    assertThat(created.path("extension").valueStream().map(e -> e.path("url").asString()).toList())
        .contains(AppointmentFhir.BOOKING_CHANNEL_URL, AppointmentFhir.RESCHEDULED_FROM_URL);
    String rescheduledFromRef =
        created
            .path("extension")
            .valueStream()
            .filter(e -> AppointmentFhir.RESCHEDULED_FROM_URL.equals(e.path("url").asString()))
            .findFirst()
            .orElseThrow()
            .path("valueReference")
            .path("reference")
            .asString();
    assertThat(rescheduledFromRef).isEqualTo("Appointment/" + oldId);

    // Old appointment is cancelled with cancelReason=rescheduled and v2 history; old slot is free.
    assertThat(
            jdbc.sql("SELECT status FROM scheduling.appointment WHERE id = ?")
                .param(oldId)
                .query(String.class)
                .single())
        .isEqualTo("cancelled");
    assertThat(
            jdbc.sql("SELECT cancel_reason FROM scheduling.appointment WHERE id = ?")
                .param(oldId)
                .query(String.class)
                .single())
        .isEqualTo("rescheduled");
    assertThat(
            jdbc.sql("SELECT rescheduled_from FROM scheduling.appointment WHERE id = ?")
                .param(newId)
                .query(UUID.class)
                .single())
        .isEqualTo(oldId);
    assertThat(slotStatus(oldSlot)).isEqualTo("free");
    assertThat(slotStatus(newSlot)).isEqualTo("busy");
    assertThat(
            count(
                "SELECT count(*) FROM scheduling.resource_history WHERE id = '%s' AND version_id = 2"
                    .formatted(oldId)))
        .isEqualTo(1);
    assertThat(
            count(
                "SELECT count(*) FROM scheduling.resource_history WHERE id = '%s' AND version_id = 1"
                    .formatted(newId)))
        .isEqualTo(1);

    // Exactly one appointment-rescheduled.v1 event; no separate booked/cancelled events from
    // reschedule.
    assertThat(
            count(
                "SELECT count(*) FROM outbox WHERE event_type = 'shp.scheduling.appointment-cancelled.v1'"))
        .isZero();
    assertThat(
            count(
                "SELECT count(*) FROM outbox WHERE event_type = 'shp.scheduling.appointment-booked.v1'"))
        .isEqualTo(1); // only the initial seed booking
    List<String> e3 =
        jdbc.sql(
                "SELECT payload::text FROM outbox WHERE event_type = 'shp.scheduling.appointment-rescheduled.v1'")
            .query(String.class)
            .list();
    assertThat(e3).hasSize(1);
    JsonNode e3Data = JSON.readTree(e3.getFirst()).path("data");
    assertThat(e3Data.path("oldAppointmentId").asString()).isEqualTo(oldId.toString());
    assertThat(e3Data.path("newAppointmentId").asString()).isEqualTo(newId.toString());
    assertThat(e3Data.path("version").asInt()).isEqualTo(1);
    assertThat(e3Data.path("patientId").asString()).isEqualTo(PATIENT_A.toString());
    assertThat(e3Data.path("practitionerId").asString()).isEqualTo(otherDoctor.toString());
    assertThat(e3Data.path("specialty").asString()).isEqualTo("dermatology");
    assertThat(e3Data.has("comment")).isFalse();

    // Both old (released) and new (claimed) slots invalidate caches.
    assertThat(slotEvents.received).hasSize(2);
    assertThat(slotEvents.received)
        .extracting(SlotAvailabilityChangedEvent::practitionerId)
        .containsExactlyInAnyOrder(doctor, otherDoctor);
  }

  @Test
  @DisplayName("201: FHIR Parameters body is accepted as well as plain JSON")
  void patientReschedulesWithFhirParameters() throws Exception {
    UUID oldId = bookedIn(3 * 24 * 60L);
    UUID newSlot = freeSlot(6);

    var res =
        reschedule(
            patientAToken,
            "key-resched-002",
            oldId,
            "W/\"1\"",
            "application/fhir+json",
            fhirBody(newSlot, "Follow-up"));

    assertThat(res.statusCode()).isEqualTo(201);
    JsonNode created = JSON.readTree(res.body());
    assertThat(created.path("comment").asString()).isEqualTo("Follow-up");
    assertThat(created.path("slot").path(0).path("reference").asString())
        .isEqualTo("Slot/" + newSlot);
  }

  @Test
  @DisplayName("TC-AC-RS.1: taken/blocked/same new slot returns 409 with suggestions and keeps old")
  void unavailableNewSlotKeepsOldAppointment() throws Exception {
    UUID oldId = bookedIn(3 * 24 * 60L);
    UUID oldSlot = slotOfAppointment(oldId);

    UUID taken = freeSlot(4);
    assertThat(book(nurseToken, "key-seed-taken", bookParams(taken, PATIENT_B)).statusCode())
        .isEqualTo(201);
    UUID alt1 = freeSlot(4);
    UUID alt2 = freeSlot(5);
    UUID alt3 = freeSlot(6);

    var conflict =
        reschedule(
            patientAToken,
            "key-resched-003",
            oldId,
            "W/\"1\"",
            "application/json",
            plainBody(taken, null));

    assertThat(conflict.statusCode()).isEqualTo(409);
    assertThat(errorCode(conflict)).isEqualTo("slot-unavailable");
    JsonNode outcome = JSON.readTree(conflict.body());
    List<String> suggestedIds =
        outcome
            .path("extension")
            .path(0)
            .path("extension")
            .valueStream()
            .map(s ->
                s.path("extension").path(0).path("valueReference").path("reference").asString())
            .toList();
    assertThat(suggestedIds).containsExactly("Slot/" + alt1, "Slot/" + alt2, "Slot/" + alt3);

    // Rescheduling onto the same (currently busy) slot also returns 409 without changing anything.
    var sameSlot =
        reschedule(
            patientAToken,
            "key-resched-004",
            oldId,
            "W/\"1\"",
            "application/json",
            plainBody(oldSlot, null));
    assertThat(sameSlot.statusCode()).isEqualTo(409);
    assertThat(errorCode(sameSlot)).isEqualTo("slot-unavailable");

    assertThat(
            jdbc.sql("SELECT status FROM scheduling.appointment WHERE id = ?")
                .param(oldId)
                .query(String.class)
                .single())
        .isEqualTo("booked");
    assertThat(slotStatus(oldSlot)).isEqualTo("busy");
    assertThat(count("SELECT count(*) FROM scheduling.appointment")).isEqualTo(2); // old + taken
    assertThat(
            count(
                "SELECT count(*) FROM outbox WHERE event_type = 'shp.scheduling.appointment-rescheduled.v1'"))
        .isZero();
  }

  @Test
  @DisplayName("TC-AC-RS.2: patient with 3 future appointments can reschedule one of them (BR-03)")
  void threeFutureAppointmentsCanReschedule() throws Exception {
    UUID first = bookedIn(2 * 24 * 60L);
    bookedIn(3 * 24 * 60L);
    bookedIn(4 * 24 * 60L);
    UUID newSlot = freeSlot(6);

    var res =
        reschedule(
            patientAToken,
            "key-resched-005",
            first,
            "W/\"1\"",
            "application/json",
            plainBody(newSlot, null));

    assertThat(res.statusCode()).isEqualTo(201);
    assertThat(
            count(
                "SELECT count(*) FROM scheduling.appointment WHERE patient_id = '%s' AND status = 'booked'"
                    .formatted(PATIENT_A)))
        .isEqualTo(3);
  }

  @Test
  @DisplayName("BR-02 & US-019: patient < 2h gets 422 cancellation-too-late; nurse < 2h succeeds")
  void lateRescheduleWindow() throws Exception {
    UUID id = bookedIn(90);
    UUID newSlot = freeSlot(4);

    var late =
        reschedule(
            patientAToken,
            "key-resched-006",
            id,
            "W/\"1\"",
            "application/json",
            plainBody(newSlot, null));
    assertThat(late.statusCode()).isEqualTo(422);
    assertThat(errorCode(late)).isEqualTo("cancellation-too-late");
    assertThat(slotStatus(newSlot)).isEqualTo("free");
    assertThat(
            jdbc.sql("SELECT status FROM scheduling.appointment WHERE id = ?")
                .param(id)
                .query(String.class)
                .single())
        .isEqualTo("booked");

    var nurseRes =
        reschedule(
            nurseToken,
            "key-resched-007",
            id,
            "W/\"1\"",
            "application/json",
            plainBody(newSlot, null));
    assertThat(nurseRes.statusCode()).isEqualTo(201);
    assertThat(
            JSON.readTree(nurseRes.body()).path("extension").path(0).path("valueCode").asString())
        .isEqualTo("staff");
  }

  @Test
  @DisplayName("US-019 & AC-03.6: guardian reschedules linked child; expired/unlinked is 403")
  void guardianAndNurseDelegation() throws Exception {
    UUID childAppt = bookedIn(nurseToken, CHILD, 3 * 24 * 60L);
    UUID expiredChildAppt = bookedIn(nurseToken, EXPIRED_CHILD, 3 * 24 * 60L);
    String guardian = token("guardian-1", List.of("patient"));

    UUID target = freeSlot(5);
    var ok =
        reschedule(
            guardian,
            "key-resched-008",
            childAppt,
            "W/\"1\"",
            "application/json",
            plainBody(target, null));
    assertThat(ok.statusCode()).isEqualTo(201);
    // The authorization interceptor records the audit in afterCompletion.
    await()
        .atMost(Duration.ofSeconds(10))
        .untilAsserted(() -> {
          var audits =
              jdbc.sql(
                      """
                      SELECT payload::text FROM outbox
                       WHERE event_type = 'shp.audit.recorded.v1'
                         AND payload->'data'->'actor'->>'subject' = 'guardian-1'
                         AND payload->'data'->>'outcome' = 'success'
                      """)
                  .query(String.class)
                  .list();
          assertThat(audits).hasSize(1);
          JsonNode auditData = JSON.readTree(audits.getFirst()).path("data");
          assertThat(auditData.path("action").asString()).isEqualTo("reschedule");
          assertThat(auditData.path("onBehalfOf").asString()).isEqualTo("Patient/" + CHILD);
          assertThat(auditData.path("relationship").asString()).isEqualTo("guardian");
        });

    UUID unused = freeSlot(6);
    assertThat(
            reschedule(
                    guardian,
                    "key-resched-009",
                    expiredChildAppt,
                    "W/\"1\"",
                    "application/json",
                    plainBody(unused, null))
                .statusCode())
        .isEqualTo(403);
    assertThat(slotStatus(unused)).isEqualTo("free");
  }

  @Test
  @DisplayName("AC-LK.2: a booking-scope proxy books, views, reschedules and cancels; all audited")
  void aBookingScopeProxyManagesTheRelativesAppointments() throws Exception {
    identityLinks.links.put(
        "proxy-1",
        new IdentityLink(
            "Patient",
            PATIENT_A.toString(),
            false,
            List.of(
                new LinkedProfile(
                    PATIENT_B.toString(),
                    "proxy",
                    "booking",
                    clock.instant().plus(30, ChronoUnit.DAYS)))));
    String proxy = token("proxy-1", List.of("patient"));

    UUID booked = bookedIn(proxy, PATIENT_B, 3 * 24 * 60L);
    var viewed = send(proxy, "GET", "/fhir/Appointment/" + booked, null, null, null);
    assertThat(viewed.statusCode()).isEqualTo(200);
    assertThat(viewed.body()).contains("Patient/" + PATIENT_B);

    var moved =
        reschedule(
            proxy,
            "key-proxy-move",
            booked,
            "W/\"1\"",
            "application/json",
            plainBody(freeSlot(5), null));
    assertThat(moved.statusCode()).isEqualTo(201);
    String newId = JSON.readTree(moved.body()).path("id").asString();

    var cancelled =
        send(
            proxy,
            "POST",
            "/fhir/Appointment/" + newId + "/$cancel",
            "key-proxy-cancel",
            "W/\"1\"",
            "{\"resourceType\":\"Parameters\",\"parameter\":[{\"name\":\"reason\",\"valueCode\":\"patient-request\"}]}");
    assertThat(cancelled.statusCode()).as(cancelled.body()).isEqualTo(200);

    // every step names the acting account and the record it acted on
    await()
        .atMost(Duration.ofSeconds(10))
        .untilAsserted(() -> {
          List<JsonNode> audits = auditsOf("proxy-1");
          assertThat(audits)
              .extracting(a -> a.path("action").asString())
              .containsExactlyInAnyOrder(
                  "create", "read", "reschedule", "update"); // $cancel = update
          assertThat(audits)
              .allSatisfy(a -> {
                assertThat(a.path("outcome").asString()).isEqualTo("success");
                assertThat(a.path("onBehalfOf").asString()).isEqualTo("Patient/" + PATIENT_B);
                assertThat(a.path("relationship").asString()).isEqualTo("proxy");
              });
        });
  }

  @Test
  @DisplayName("AC-LK.2: an expired link or no link reads no appointment and changes none")
  void withoutAnActiveLinkTheRelativesAppointmentIsHidden() throws Exception {
    UUID expired = bookedIn(nurseToken, EXPIRED_CHILD, 3 * 24 * 60L);
    UUID unlinked = bookedIn(nurseToken, PATIENT_B, 3 * 24 * 60L);
    String guardian = token("guardian-1", List.of("patient"));
    String cancelBody =
        "{\"resourceType\":\"Parameters\",\"parameter\":[{\"name\":\"reason\",\"valueCode\":\"patient-request\"}]}";

    for (UUID id : List.of(expired, unlinked)) {
      assertThat(send(guardian, "GET", "/fhir/Appointment/" + id, null, null, null).statusCode())
          .isEqualTo(404);
      assertThat(
              send(
                      guardian,
                      "POST",
                      "/fhir/Appointment/" + id + "/$cancel",
                      "key-deny-" + id,
                      "W/\"1\"",
                      cancelBody)
                  .statusCode())
          .isEqualTo(403);
      assertThat(slotStatus(slotOfAppointment(id))).isEqualTo("busy");
    }
    await()
        .atMost(Duration.ofSeconds(10))
        .untilAsserted(() ->
            assertThat(auditsOf("guardian-1"))
                .hasSize(4)
                .allSatisfy(a -> assertThat(a.path("outcome").asString()).isEqualTo("denied")));
  }

  private List<JsonNode> auditsOf(String subject) {
    return jdbc
        .sql(
            """
            SELECT payload::text FROM outbox
             WHERE event_type = 'shp.audit.recorded.v1'
               AND payload->'data'->'actor'->>'subject' = ?
            """)
        .param(subject)
        .query(String.class)
        .list()
        .stream()
        .map(a -> JSON.readTree(a).path("data"))
        .toList();
  }

  private HttpResponse<String> send(
      String bearer, String method, String path, String key, String ifMatch, String body)
      throws Exception {
    var b =
        HttpRequest.newBuilder(url(path))
            .header(HttpHeaders.AUTHORIZATION, "Bearer " + bearer)
            .method(
                method,
                body == null
                    ? HttpRequest.BodyPublishers.noBody()
                    : HttpRequest.BodyPublishers.ofString(body));
    if (body != null) {
      b.header(HttpHeaders.CONTENT_TYPE, "application/fhir+json");
    }
    if (key != null) {
      b.header("Idempotency-Key", key);
    }
    if (ifMatch != null) {
      b.header(HttpHeaders.IF_MATCH, ifMatch);
    }
    try (var client = HttpClient.newHttpClient()) {
      return client.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }
  }

  @Test
  @DisplayName("BR-04: new slot > 30 days ahead returns 422 outside-booking-window and keeps old")
  void newSlotBeyondBookingWindowIsRejected() throws Exception {
    UUID oldId = bookedIn(3 * 24 * 60L);
    UUID tooFar = freeSlot(31);

    var res =
        reschedule(
            patientAToken,
            "key-resched-010",
            oldId,
            "W/\"1\"",
            "application/json",
            plainBody(tooFar, null));

    assertThat(res.statusCode()).isEqualTo(422);
    assertThat(errorCode(res)).isEqualTo("outside-booking-window");
    assertThat(slotStatus(tooFar)).isEqualTo("free");
    assertThat(
            jdbc.sql("SELECT status FROM scheduling.appointment WHERE id = ?")
                .param(oldId)
                .query(String.class)
                .single())
        .isEqualTo("booked");
  }

  @Test
  @DisplayName("409 invalid-state-transition when old appointment is not booked")
  void nonBookedAppointmentCannotBeRescheduled() throws Exception {
    UUID arrived = bookedIn(3 * 24 * 60L);
    jdbc.sql("UPDATE scheduling.appointment SET status = 'arrived' WHERE id = ?")
        .param(arrived)
        .update();
    UUID newSlot = freeSlot(5);

    var res =
        reschedule(
            nurseToken,
            "key-resched-011",
            arrived,
            "W/\"1\"",
            "application/json",
            plainBody(newSlot, null));

    assertThat(res.statusCode()).isEqualTo(409);
    assertThat(errorCode(res)).isEqualTo("invalid-state-transition");
    assertThat(slotStatus(newSlot)).isEqualTo("free");
  }

  @Test
  @DisplayName("Idempotency replay returns 200 with original v1 appointment; different body is 422")
  void idempotencyReplayAndReuse() throws Exception {
    UUID oldId = bookedIn(3 * 24 * 60L);
    UUID newSlot = freeSlot(5);
    String body = plainBody(newSlot, null);

    var first =
        reschedule(patientAToken, "key-resched-012", oldId, "W/\"1\"", "application/json", body);
    assertThat(first.statusCode()).isEqualTo(201);
    UUID newId = UUID.fromString(JSON.readTree(first.body()).path("id").asString());

    // Mutate the new appointment; replay must still return the original v1 appointment.
    jdbc.sql(
            """
            UPDATE scheduling.appointment SET version_id = 2, status = 'arrived',
              content = jsonb_set(jsonb_set(content, '{meta,versionId}', '"2"'), '{status}', '"arrived"')
            WHERE id = ?
            """)
        .param(newId)
        .update();

    var replay =
        reschedule(patientAToken, "key-resched-012", oldId, "W/\"1\"", "application/json", body);
    assertThat(replay.statusCode()).isEqualTo(200);
    assertThat(replay.body()).isEqualTo(first.body());
    assertThat(replay.headers().firstValue(HttpHeaders.ETAG)).contains("W/\"1\"");

    var reused =
        reschedule(
            patientAToken,
            "key-resched-012",
            oldId,
            "W/\"1\"",
            "application/json",
            plainBody(freeSlot(6), null));
    assertThat(reused.statusCode()).isEqualTo(422);
    assertThat(errorCode(reused)).isEqualTo("idempotency-key-reused");
    assertThat(
            count(
                "SELECT count(*) FROM outbox WHERE event_type = 'shp.scheduling.appointment-rescheduled.v1'"))
        .isEqualTo(1);
  }

  @Test
  @DisplayName("400, 403, 404, 412, 428 error checks leave old appointment and new slot untouched")
  void errorsAndPreconditions() throws Exception {
    UUID oldId = bookedIn(3 * 24 * 60L);
    UUID newSlot = freeSlot(5);
    String valid = plainBody(newSlot, null);

    // Missing preconditions -> 428
    assertThat(
            reschedule(patientAToken, "key-resched-013", oldId, null, "application/json", valid)
                .statusCode())
        .isEqualTo(428);
    assertThat(
            reschedule(patientAToken, null, oldId, "W/\"1\"", "application/json", valid)
                .statusCode())
        .isEqualTo(428);

    // Wrong If-Match -> 412
    var stale =
        reschedule(patientAToken, "key-resched-014", oldId, "W/\"9\"", "application/json", valid);
    assertThat(stale.statusCode()).isEqualTo(412);
    assertThat(errorCode(stale)).isEqualTo("version-conflict");

    // Unknown old appointment / unknown new slot -> 404
    assertThat(
            reschedule(
                    patientAToken,
                    "key-resched-015",
                    UUID.randomUUID(),
                    "W/\"1\"",
                    "application/json",
                    valid)
                .statusCode())
        .isEqualTo(404);
    assertThat(
            reschedule(
                    patientAToken,
                    "key-resched-016",
                    oldId,
                    "W/\"1\"",
                    "application/json",
                    plainBody(UUID.randomUUID(), null))
                .statusCode())
        .isEqualTo(404);

    // Another patient, doctor, admin -> 403
    assertThat(
            reschedule(
                    token("patient-b", List.of("patient")),
                    "key-resched-017",
                    oldId,
                    "W/\"1\"",
                    "application/json",
                    valid)
                .statusCode())
        .isEqualTo(403);
    assertThat(
            reschedule(
                    token("doctor-1", List.of("doctor")),
                    "key-resched-018",
                    oldId,
                    "W/\"1\"",
                    "application/json",
                    valid)
                .statusCode())
        .isEqualTo(403);
    assertThat(
            reschedule(
                    token("admin-1", List.of("admin")),
                    "key-resched-019",
                    oldId,
                    "W/\"1\"",
                    "application/json",
                    valid)
                .statusCode())
        .isEqualTo(403);
    assertThat(
            jdbc.sql(
                    """
                    SELECT payload->'data'->>'action' FROM outbox
                     WHERE event_type = 'shp.audit.recorded.v1'
                       AND payload->'data'->>'outcome' = 'denied'
                    """)
                .query(String.class)
                .list())
        .hasSize(3)
        .containsOnly("reschedule");

    // Invalid bodies -> 400 validation-failed
    List<String> badBodies =
        List.of(
            "not json",
            "{}",
            "{\"slot\":{\"reference\":\"Patient/" + UUID.randomUUID() + "\"}}",
            "{\"slot\":{\"reference\":\"Slot/not-a-uuid\"}}",
            "{\"slot\":{\"reference\":\"Slot/" + newSlot + "\"},\"extra\":1}",
            plainBody(newSlot, "x".repeat(501)),
            "{\"resourceType\":\"Patient\"}",
            "{\"resourceType\":\"Parameters\",\"parameter\":[]}");
    int i = 0;
    for (String bad : badBodies) {
      var r =
          reschedule(
              patientAToken,
              "key-bad-resched-%02d".formatted(i++),
              oldId,
              "W/\"1\"",
              "application/json",
              bad);
      assertThat(r.statusCode()).as(bad).isEqualTo(400);
      assertThat(errorCode(r)).isEqualTo("validation-failed");
    }

    assertThat(slotStatus(newSlot)).isEqualTo("free");
    assertThat(
            jdbc.sql("SELECT status FROM scheduling.appointment WHERE id = ?")
                .param(oldId)
                .query(String.class)
                .single())
        .isEqualTo("booked");
  }
}
