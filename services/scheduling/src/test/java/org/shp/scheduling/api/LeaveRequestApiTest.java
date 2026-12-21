package org.shp.scheduling.api;

import static org.assertj.core.api.Assertions.assertThat;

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
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import javax.crypto.spec.SecretKeySpec;
import org.hl7.fhir.r4.model.Reference;
import org.hl7.fhir.r4.model.Slot;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.shp.fhir.FhirJson;
import org.shp.scheduling.domain.SlotRecord;
import org.shp.scheduling.infra.FakePractitionerRoleClient;
import org.shp.scheduling.infra.SlotRepository;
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
import org.springframework.core.env.Environment;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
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
 * Integration tests for S19–S22 doctor leave requests, coordinator/admin approval, automatic batch
 * slot blocking, and S9/S10 doctor quick-slot timebound &amp; daily cap rules.
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {
      "shp.auth.authority=" + LeaveRequestApiTest.TestSecurityConfig.ISSUER,
      "shp.auth.audience=" + LeaveRequestApiTest.TestSecurityConfig.AUDIENCE
    })
@Testcontainers
@Import(LeaveRequestApiTest.TestSecurityConfig.class)
class LeaveRequestApiTest {

  private static final ZoneId VN_ZONE = ZoneId.of("Asia/Ho_Chi_Minh");
  private static final JsonMapper JSON = JsonMapper.builder().build();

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

  @Autowired Environment env;
  @Autowired Clock clock;
  @Autowired JdbcClient jdbc;
  @Autowired SlotRepository slotRepository;
  @Autowired TestSecurityConfig.FakeIdentityLinkClient identityLinks;
  @Autowired FakePractitionerRoleClient practitionerRoles;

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
    FakeIdentityLinkClient fakeIdentityLinkClient() {
      return new FakeIdentityLinkClient();
    }

    @Bean
    @Primary
    FakePractitionerRoleClient fakePractitionerRoleClient() {
      return new FakePractitionerRoleClient();
    }

    static class FakeIdentityLinkClient implements IdentityLinkClient {
      final Map<String, IdentityLink> links = new ConcurrentHashMap<>();

      @Override
      public Optional<IdentityLink> find(String subject) {
        return Optional.ofNullable(links.get(subject));
      }
    }
  }

  @BeforeEach
  void resetDb() {
    jdbc.sql(
            "TRUNCATE scheduling.leave_request, scheduling.appointment, scheduling.slot, scheduling.schedule_template, scheduling.schedule, scheduling.resource_history, scheduling.outbox, scheduling.idempotency_key CASCADE")
        .update();
    identityLinks.links.clear();
    practitionerRoles.clear();
  }

  @Test
  void doctorSingleSlotQuickBlockEnforcesFourHourLeadTimeAndTwoPerDayCap() throws Exception {
    UUID doctorId = UUID.randomUUID();
    UUID scheduleId = createSchedule(doctorId, "Dr. Le Minh Quan");
    String docToken = tokenFor("doctor", doctorId);
    String nurseToken = tokenFor("nurse", UUID.randomUUID());

    // 1) Slot starting in 2 hours (< 4h): doctor is rejected with 422 cancellation-too-late,
    //    whereas nurse can block directly.
    Instant nearStart = clock.instant().plus(2, ChronoUnit.HOURS).truncatedTo(ChronoUnit.MINUTES);
    UUID nearSlot = insertSlot(scheduleId, doctorId, "free", nearStart);
    var tooLate = postSlotBlock(nearSlot, docToken, 1, "Urgent meeting");
    assertThat(tooLate.statusCode()).isEqualTo(422);
    assertThat(tooLate.body()).contains("cancellation-too-late");

    var nurseNear = postSlotBlock(nearSlot, nurseToken, 1, "Coordinator urgent block");
    assertThat(nurseNear.statusCode()).isEqualTo(200);

    // 2) Three slots 2 days ahead on the same Vietnam calendar day (>= 4h):
    //    doctor can quick-block 2 slots, and the 3rd fails with 422 outside-booking-window.
    LocalDate targetDay = LocalDate.now(clock.withZone(VN_ZONE)).plusDays(2);
    UUID s1 =
        insertSlot(
            scheduleId,
            doctorId,
            "free",
            ZonedDateTime.of(targetDay, LocalTime.of(8, 0), VN_ZONE).toInstant());
    UUID s2 =
        insertSlot(
            scheduleId,
            doctorId,
            "free",
            ZonedDateTime.of(targetDay, LocalTime.of(8, 15), VN_ZONE).toInstant());
    UUID s3 =
        insertSlot(
            scheduleId,
            doctorId,
            "free",
            ZonedDateTime.of(targetDay, LocalTime.of(8, 30), VN_ZONE).toInstant());

    assertThat(postSlotBlock(s1, docToken, 1, "Quick personal errand 1").statusCode())
        .isEqualTo(200);
    assertThat(postSlotBlock(s2, docToken, 1, "Quick personal errand 2").statusCode())
        .isEqualTo(200);

    var thirdCap = postSlotBlock(s3, docToken, 1, "Third quick slot");
    assertThat(thirdCap.statusCode()).isEqualTo(422);
    assertThat(thirdCap.body()).contains("outside-booking-window");

    // Unblocking s2 (>= 4h ahead) frees 1 quick-slot quota again.
    assertThat(postSlotUnblock(s2, docToken, 2).statusCode()).isEqualTo(200);
    assertThat(postSlotBlock(s3, docToken, 1, "Replacement quick slot").statusCode())
        .isEqualTo(200);
  }

  @Test
  void leaveRequestWorkflowEnforcesTomorrowNoticeRequiresStaffApprovalAndBlocksMatchingFreeSlots()
      throws Exception {
    UUID doctorId = UUID.randomUUID();
    UUID scheduleId = createSchedule(doctorId, "BS. Le Minh Quan");
    String docToken = tokenFor("doctor", doctorId);
    String nurseToken = tokenFor("nurse", UUID.randomUUID());
    String adminToken = tokenFor("admin", UUID.randomUUID());

    LocalDate todayVn = LocalDate.now(clock.withZone(VN_ZONE));
    LocalDate leaveDay = todayVn.plusDays(3);

    // Seed 2 morning free slots, 1 morning busy (booked) slot, and 1 afternoon free slot.
    UUID morningFree1 =
        insertSlot(
            scheduleId,
            doctorId,
            "free",
            ZonedDateTime.of(leaveDay, LocalTime.of(8, 0), VN_ZONE).toInstant());
    UUID morningFree2 =
        insertSlot(
            scheduleId,
            doctorId,
            "free",
            ZonedDateTime.of(leaveDay, LocalTime.of(9, 0), VN_ZONE).toInstant());
    UUID morningBusy =
        insertSlot(
            scheduleId,
            doctorId,
            "busy",
            ZonedDateTime.of(leaveDay, LocalTime.of(10, 0), VN_ZONE).toInstant());
    UUID afternoonFree =
        insertSlot(
            scheduleId,
            doctorId,
            "free",
            ZonedDateTime.of(leaveDay, LocalTime.of(14, 0), VN_ZONE).toInstant());

    // 1) Same-day leave request (< tomorrow) is rejected with 422 outside-booking-window.
    var sameDay =
        postJson(
            "/api/v1/scheduling/schedules/" + scheduleId + "/leave-requests",
            docToken,
            """
            {"fromDate":"%s","toDate":"%s","shift":"morning","reason":"Same day leave"}
            """
                .formatted(todayVn, todayVn));
    assertThat(sameDay.statusCode()).isEqualTo(422);
    assertThat(sameDay.body()).contains("outside-booking-window");

    // 2) Valid morning leave request for leaveDay (>= tomorrow) creates pending row with impact.
    var created =
        postJson(
            "/api/v1/scheduling/schedules/" + scheduleId + "/leave-requests",
            docToken,
            """
            {"fromDate":"%s","toDate":"%s","shift":"morning","reason":"National Cardiology Conference"}
            """
                .formatted(leaveDay, leaveDay));
    assertThat(created.statusCode()).isEqualTo(201);
    JsonNode createdJson = JSON.readTree(created.body());
    String leaveId = createdJson.path("id").asString();
    assertThat(createdJson.path("status").asString()).isEqualTo("pending");
    assertThat(createdJson.path("practitionerDisplay").asString()).isEqualTo("BS. Le Minh Quan");
    assertThat(createdJson.path("freeSlotsCount").asInt()).isEqualTo(2);
    assertThat(createdJson.path("bookedConflictCount").asInt()).isEqualTo(1);

    // Slots are still free while pending!
    assertThat(slotRepository.findById(morningFree1).orElseThrow().status()).isEqualTo("free");

    // Duplicate overlapping pending request on same morning/all shift -> 409.
    var duplicate =
        postJson(
            "/api/v1/scheduling/schedules/" + scheduleId + "/leave-requests",
            docToken,
            """
            {"fromDate":"%s","toDate":"%s","shift":"all","reason":"Duplicate"}
            """
                .formatted(leaveDay, leaveDay));
    assertThat(duplicate.statusCode()).isEqualTo(409);

    // 3) Doctor CANNOT self-approve their own leave request (403 forbidden).
    var selfApprove =
        postJson(
            "/api/v1/scheduling/leave-requests/" + leaveId + "/review",
            docToken,
            "{\"decision\":\"approved\",\"note\":\"Self\"}");
    assertThat(selfApprove.statusCode()).isEqualTo(403);

    // 4) Admin approves the morning leave request -> morningFree1 & morningFree2 become
    //    busy-unavailable, morningBusy remains busy, afternoonFree remains free!
    var approved =
        postJson(
            "/api/v1/scheduling/leave-requests/" + leaveId + "/review",
            adminToken,
            "{\"decision\":\"approved\",\"note\":\"Approved by Department Head\"}");
    assertThat(approved.statusCode()).isEqualTo(200);
    JsonNode approvedJson = JSON.readTree(approved.body());
    assertThat(approvedJson.path("status").asString()).isEqualTo("approved");
    assertThat(approvedJson.path("reviewedByRole").asString()).isEqualTo("admin");
    assertThat(approvedJson.path("blockedSlotsCount").asInt()).isEqualTo(2);

    assertThat(slotRepository.findById(morningFree1).orElseThrow().status())
        .isEqualTo("busy-unavailable");
    assertThat(slotRepository.findById(morningFree2).orElseThrow().status())
        .isEqualTo("busy-unavailable");
    assertThat(slotRepository.findById(morningBusy).orElseThrow().status()).isEqualTo("busy");
    assertThat(slotRepository.findById(afternoonFree).orElseThrow().status()).isEqualTo("free");

    // Doctor cannot self-unblock a formally approved leave slot (409), whereas nurse can.
    assertThat(postSlotUnblock(morningFree1, docToken, 2).statusCode()).isEqualTo(409);
    assertThat(postSlotUnblock(morningFree1, nurseToken, 2).statusCode()).isEqualTo(200);

    // 5) Afternoon leave request: rejection requires a note, and doctor can cancel pending request.
    var afternoonReq =
        postJson(
            "/api/v1/scheduling/schedules/" + scheduleId + "/leave-requests",
            docToken,
            """
            {"fromDate":"%s","toDate":"%s","shift":"afternoon","reason":"Afternoon seminar"}
            """
                .formatted(leaveDay, leaveDay));
    assertThat(afternoonReq.statusCode()).isEqualTo(201);
    String afternoonId = JSON.readTree(afternoonReq.body()).path("id").asString();

    var rejectWithoutNote =
        postJson(
            "/api/v1/scheduling/leave-requests/" + afternoonId + "/review",
            nurseToken,
            "{\"decision\":\"rejected\",\"note\":\"   \"}");
    assertThat(rejectWithoutNote.statusCode()).isEqualTo(400);

    var rejectWithNote =
        postJson(
            "/api/v1/scheduling/leave-requests/" + afternoonId + "/review",
            nurseToken,
            "{\"decision\":\"rejected\",\"note\":\"On-call coverage needed for afternoon clinic\"}");
    assertThat(rejectWithNote.statusCode()).isEqualTo(200);
    assertThat(JSON.readTree(rejectWithNote.body()).path("status").asString())
        .isEqualTo("rejected");
    assertThat(slotRepository.findById(afternoonFree).orElseThrow().status()).isEqualTo("free");

    // 6) Cancel flow on a fresh pending request
    LocalDate nextLeaveDay = todayVn.plusDays(5);
    var toCancel =
        postJson(
            "/api/v1/scheduling/schedules/" + scheduleId + "/leave-requests",
            docToken,
            """
            {"fromDate":"%s","toDate":"%s","shift":"all","reason":"Personal leave"}
            """
                .formatted(nextLeaveDay, nextLeaveDay));
    assertThat(toCancel.statusCode()).isEqualTo(201);
    String cancelId = JSON.readTree(toCancel.body()).path("id").asString();

    var cancelled =
        postJson("/api/v1/scheduling/leave-requests/" + cancelId + "/cancel", docToken, null);
    assertThat(cancelled.statusCode()).isEqualTo(200);
    assertThat(JSON.readTree(cancelled.body()).path("status").asString()).isEqualTo("cancelled");

    // 7) Evening shift (>= 17:00 VN) blocks evening free slots while leaving afternoon free slots
    LocalDate eveningDay = todayVn.plusDays(6);
    UUID afternoonFreeDay6 =
        insertSlot(
            scheduleId,
            doctorId,
            "free",
            ZonedDateTime.of(eveningDay, LocalTime.of(15, 0), VN_ZONE).toInstant());
    UUID eveningFreeDay6 =
        insertSlot(
            scheduleId,
            doctorId,
            "free",
            ZonedDateTime.of(eveningDay, LocalTime.of(18, 0), VN_ZONE).toInstant());

    var eveningReq =
        postJson(
            "/api/v1/scheduling/schedules/" + scheduleId + "/leave-requests",
            docToken,
            """
            {"fromDate":"%s","toDate":"%s","shift":"evening","reason":"Evening lecture"}
            """
                .formatted(eveningDay, eveningDay));
    assertThat(eveningReq.statusCode()).isEqualTo(201);
    String eveningId = JSON.readTree(eveningReq.body()).path("id").asString();

    var eveningApproved =
        postJson(
            "/api/v1/scheduling/leave-requests/" + eveningId + "/review",
            nurseToken,
            "{\"decision\":\"approved\",\"note\":\"Evening covered\"}");
    assertThat(eveningApproved.statusCode()).isEqualTo(200);
    assertThat(JSON.readTree(eveningApproved.body()).path("blockedSlotsCount").asInt())
        .isEqualTo(1);
    assertThat(slotRepository.findById(eveningFreeDay6).orElseThrow().status())
        .isEqualTo("busy-unavailable");
    assertThat(slotRepository.findById(afternoonFreeDay6).orElseThrow().status()).isEqualTo("free");
  }

  private UUID createSchedule(UUID doctorId, String display) throws Exception {
    practitionerRoles.register(doctorId, "cardiology");
    String nurseToken = tokenFor("nurse", UUID.randomUUID());
    String scheduleBody =
        """
        {
          "resourceType": "Schedule",
          "active": true,
          "actor": [{ "reference": "Practitioner/%s", "display": "%s" }],
          "specialty": [{ "coding": [{ "code": "cardiology" }] }]
        }
        """
            .formatted(doctorId, display);
    var res =
        send(
            HttpRequest.newBuilder(url("/fhir/Schedule"))
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + nurseToken)
                .header(HttpHeaders.CONTENT_TYPE, FhirJson.MEDIA_TYPE)
                .POST(HttpRequest.BodyPublishers.ofString(scheduleBody))
                .build());
    assertThat(res.statusCode()).isEqualTo(201);
    return UUID.fromString(
        JSON.readTree(res.body()).path("id").asString().replace("Schedule/", ""));
  }

  private UUID insertSlot(UUID scheduleId, UUID doctorId, String status, Instant start) {
    UUID slotId = UUID.randomUUID();
    Instant end = start.plus(15, ChronoUnit.MINUTES);
    Slot fhir = new Slot();
    fhir.setId("Slot/" + slotId);
    fhir.getMeta().setVersionId("1").setLastUpdated(Date.from(clock.instant()));
    fhir.setSchedule(new Reference("Schedule/" + scheduleId));
    fhir.setStatus("busy".equals(status) ? Slot.SlotStatus.BUSY : Slot.SlotStatus.FREE);
    fhir.setStart(Date.from(start));
    fhir.setEnd(Date.from(end));
    slotRepository.insertIfNotOverlapping(
        new SlotRecord(
            slotId,
            1,
            clock.instant(),
            scheduleId,
            doctorId,
            "cardiology",
            status,
            start,
            end,
            FhirJson.serialize(fhir)));
    return slotId;
  }

  private HttpResponse<String> postSlotBlock(UUID slotId, String token, int version, String reason)
      throws Exception {
    return send(
        HttpRequest.newBuilder(url("/fhir/Slot/" + slotId + "/$block"))
            .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
            .header(HttpHeaders.IF_MATCH, "W/\"" + version + "\"")
            .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
            .POST(HttpRequest.BodyPublishers.ofString("{\"reason\":\"" + reason + "\"}"))
            .build());
  }

  private HttpResponse<String> postSlotUnblock(UUID slotId, String token, int version)
      throws Exception {
    return send(
        HttpRequest.newBuilder(url("/fhir/Slot/" + slotId + "/$unblock"))
            .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
            .header(HttpHeaders.IF_MATCH, "W/\"" + version + "\"")
            .POST(HttpRequest.BodyPublishers.noBody())
            .build());
  }

  private HttpResponse<String> postJson(String path, String token, String body) throws Exception {
    var b = HttpRequest.newBuilder(url(path)).header(HttpHeaders.AUTHORIZATION, "Bearer " + token);
    if (body == null) {
      b.POST(HttpRequest.BodyPublishers.noBody());
    } else {
      b.header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
          .POST(HttpRequest.BodyPublishers.ofString(body));
    }
    return send(b.build());
  }

  private String tokenFor(String role, UUID fhirUserId) {
    String sub = "leave-test-" + role + "-" + UUID.randomUUID();
    String type = "patient".equals(role) ? "Patient" : "Practitioner";
    identityLinks.links.put(sub, new IdentityLink(type, fhirUserId.toString(), false));
    try {
      Instant now = Instant.now();
      var claims =
          new JWTClaimsSet.Builder()
              .issuer(TestSecurityConfig.ISSUER)
              .subject(sub)
              .audience(TestSecurityConfig.AUDIENCE)
              .claim("roles", List.of(role))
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

  private HttpResponse<String> send(HttpRequest req) throws Exception {
    try (var client = HttpClient.newHttpClient()) {
      return client.send(req, HttpResponse.BodyHandlers.ofString());
    }
  }
}
