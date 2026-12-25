package org.shp.scheduling.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import io.micrometer.core.instrument.MeterRegistry;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import javax.crypto.spec.SecretKeySpec;
import javax.sql.DataSource;
import org.hl7.fhir.r4.model.Appointment;
import org.hl7.fhir.r4.model.Reference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.shp.fhir.FhirJson;
import org.shp.scheduling.config.OverloadConfig;
import org.shp.scheduling.config.OverloadResponder;
import org.shp.security.ShpAuthProperties;
import org.shp.security.ShpJwt;
import org.shp.web.auth.IdentityLink;
import org.shp.web.auth.IdentityLinkClient;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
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

/**
 * SCH-32 (US-068 / NFR-S2): full-stack overload tests on real Tomcat, real {@code
 * AuthzInterceptor}, real {@code PostgresOutboxAuditSink}, real {@code InternalAppointmentFilter},
 * and a genuinely exhausted single-connection Hikari pool.
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {
      "shp.auth.authority=" + OverloadEndToEndTest.TestSecurityConfig.ISSUER,
      "shp.auth.audience=" + OverloadEndToEndTest.TestSecurityConfig.AUDIENCE,
      "spring.datasource.hikari.maximum-pool-size=1",
      "spring.datasource.hikari.connection-timeout=800",
      "shp.slot-cache.enabled=false"
    })
@Testcontainers
@Import(OverloadEndToEndTest.TestSecurityConfig.class)
class OverloadEndToEndTest {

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

  private static final UUID PATIENT_ID = UUID.fromString("0192f8a4-4000-7000-8000-000000000199");
  private static final UUID DOCTOR_ID = UUID.fromString("0192f8a4-4000-7000-8000-000000000299");
  private static final Instant START_AT = Instant.parse("2026-12-01T08:00:00Z");
  private static final Instant END_AT = Instant.parse("2026-12-01T08:15:00Z");

  @Autowired Environment env;
  @Autowired DataSource dataSource;
  @Autowired JdbcClient jdbc;
  @Autowired MeterRegistry meters;

  private UUID appointmentId;

  @TestConfiguration
  static class TestSecurityConfig {
    static final String ISSUER = "https://idp.test/realms/shp";
    static final String AUDIENCE = "shp-api";
    static final byte[] KEY =
        "test-only-overload-e2e-key-32-bytes!!".getBytes(StandardCharsets.UTF_8);

    @Bean
    @Primary
    JwtDecoder testJwtDecoder(ShpAuthProperties props, Clock clock) {
      var decoder =
          NimbusJwtDecoder.withSecretKey(new SecretKeySpec(KEY, "HmacSHA256"))
              .macAlgorithm(MacAlgorithm.HS256)
              .build();
      decoder.setJwtValidator(ShpJwt.validator(props, clock));
      return decoder;
    }

    @Bean
    @Primary
    IdentityLinkClient fakeIdentityLinkClient() {
      Map<String, IdentityLink> links = new ConcurrentHashMap<>();
      links.put("pat-overload-1", new IdentityLink("Patient", PATIENT_ID.toString(), false));
      return subject -> Optional.ofNullable(links.get(subject));
    }
  }

  @BeforeEach
  void seed() {
    jdbc.sql(
            """
            TRUNCATE scheduling.appointment, scheduling.slot, scheduling.schedule_template,
                     scheduling.schedule, scheduling.resource_history, scheduling.outbox CASCADE
            """)
        .update();

    UUID scheduleId = UUID.randomUUID();
    UUID slotId = UUID.randomUUID();
    appointmentId = UUID.randomUUID();

    jdbc.sql(
            """
            INSERT INTO scheduling.schedule (
                id, version_id, last_updated, active, practitioner_id, specialty,
                horizon_start, horizon_end, content
            ) VALUES (?, 1, now(), true, ?, 'cardiology', ?, ?, '{}'::jsonb)
            """)
        .params(
            scheduleId,
            DOCTOR_ID,
            java.sql.Date.valueOf(LocalDate.of(2026, 12, 1)),
            java.sql.Date.valueOf(LocalDate.of(2026, 12, 31)))
        .update();

    jdbc.sql(
            """
            INSERT INTO scheduling.slot (
                id, version_id, last_updated, schedule_id, practitioner_id, specialty,
                status, start_at, end_at, content
            ) VALUES (?, 1, now(), ?, ?, 'cardiology', 'busy', ?, ?, '{}'::jsonb)
            """)
        .params(slotId, scheduleId, DOCTOR_ID, Timestamp.from(START_AT), Timestamp.from(END_AT))
        .update();

    Appointment appt = new Appointment();
    appt.setId(appointmentId.toString());
    appt.getMeta().setVersionId("1").setLastUpdated(Date.from(START_AT));
    appt.setStatus(Appointment.AppointmentStatus.BOOKED);
    appt.setStart(Date.from(START_AT));
    appt.setEnd(Date.from(END_AT));
    appt.addParticipant()
        .setActor(new Reference("Patient/" + PATIENT_ID))
        .setStatus(Appointment.ParticipationStatus.ACCEPTED);

    jdbc.sql(
            """
            INSERT INTO scheduling.appointment (
                id, version_id, last_updated, status, slot_id, patient_id, practitioner_id,
                specialty, start_at, end_at, channel, booked_by, content
            ) VALUES (?, 1, now(), 'booked', ?, ?, ?, 'cardiology', ?, ?, 'web', 'pat-overload-1', ?::jsonb)
            """)
        .params(
            appointmentId,
            slotId,
            PATIENT_ID,
            DOCTOR_ID,
            Timestamp.from(START_AT),
            Timestamp.from(END_AT),
            FhirJson.serialize(appt))
        .update();
  }

  @Test
  @DisplayName(
      "TC-NFR-S2: 503 is flushed with Content-Length before AuthzInterceptor.afterCompletion waits;"
          + " failed audit write under continued exhaustion is counted and logged")
  void refusedRequestFlushes503BeforeAuditWaitAndCountsFailedAuditWrite() throws Exception {
    String patientToken = token("pat-overload-1", "shp-web", List.of("patient"));
    // Warm up identity cache and PostgresOutboxAuditSink before exhausting the pool.
    assertThat(get("/fhir/Slot?specialty=cardiology", patientToken).statusCode()).isEqualTo(200);
    // Wait for the warmup request's afterCompletion audit row to land before clearing outbox.
    await()
        .atMost(Duration.ofSeconds(5))
        .until(() ->
            jdbc.sql(
                        "SELECT count(*) FROM scheduling.outbox WHERE event_type = 'shp.audit.recorded.v1'")
                    .query(Integer.class)
                    .single()
                >= 1);
    jdbc.sql("DELETE FROM scheduling.outbox").update();

    Logger auditLogger = (Logger) LoggerFactory.getLogger(OverloadConfig.class);
    ListAppender<ILoggingEvent> auditAppender = new ListAppender<>();
    auditAppender.start();
    auditLogger.addAppender(auditAppender);
    try {
      double beforeRefused = refused("db_unavailable");
      double beforeAuditFailures = auditFailures();

      try (Connection held = dataSource.getConnection()) {
        assertThat(held.isValid(1)).isTrue();

        HttpResponse<String> res = get("/fhir/Slot?specialty=cardiology", patientToken);
        long clientReturnedAt = System.nanoTime();
        double auditFailuresAtClientReturn = auditFailures();

        assertThat(res.statusCode()).isEqualTo(503);
        assertThat(res.headers().firstValue("Retry-After")).contains("5");
        assertThat(res.headers().firstValue("Content-Length"))
            .contains(Integer.toString(res.body().getBytes(StandardCharsets.UTF_8).length));
        assertThat(res.headers().firstValue(HttpHeaders.CONTENT_TYPE).orElse(""))
            .startsWith("application/fhir+json");
        assertThat(res.body())
            .contains("OperationOutcome", "dependency-unavailable")
            .doesNotContain("Hikari", "jdbc:", "postgresql");
        assertThat(refused("db_unavailable")).isEqualTo(beforeRefused + 1);

        // The client received the complete 503 BEFORE afterCompletion's second connection wait
        // finished: the audit failure has not happened yet when the client returns.
        assertThat(auditFailuresAtClientReturn).isEqualTo(beforeAuditFailures);

        // Keep the pool exhausted so afterCompletion's audit write fails visibly.
        await()
            .atMost(Duration.ofSeconds(5))
            .untilAsserted(() -> assertThat(auditFailures()).isEqualTo(beforeAuditFailures + 1));
        long auditFailedAt = System.nanoTime();
        assertThat(Duration.ofNanos(auditFailedAt - clientReturnedAt))
            .isGreaterThan(Duration.ofMillis(200));
      }

      // Because the pool stayed exhausted throughout afterCompletion, the error audit row could
      // not be written to PostgreSQL; the failure is visible via metric and ERROR log.
      int auditRows =
          jdbc.sql(
                  "SELECT count(*) FROM scheduling.outbox WHERE event_type = 'shp.audit.recorded.v1'")
              .query(Integer.class)
              .single();
      assertThat(auditRows).isZero();
      assertThat(auditAppender.list)
          .anySatisfy(e -> {
            assertThat(e.getLevel()).isEqualTo(Level.ERROR);
            assertThat(e.getFormattedMessage())
                .contains("Audit write failed", "resource=Slot?specialty", "outcome=error");
          });
    } finally {
      auditLogger.detachAppender(auditAppender);
    }
  }

  @Test
  @DisplayName(
      "TC-NFR-S2: pre-MVC InternalAppointmentFilter returns 503 with Retry-After, counter, and"
          + " rate-limited log under pool exhaustion, then recovers")
  void internalAppointmentFilterRefusesWith503UnderPoolExhaustion() throws Exception {
    String serviceToken = token("svc-clinical-sa", "svc-clinical", List.of("internal.scheduling"));
    String userToken = token("pat-overload-1", "shp-web", List.of("patient"));

    Logger warnLogger = (Logger) LoggerFactory.getLogger(OverloadResponder.class);
    ListAppender<ILoggingEvent> warnAppender = new ListAppender<>();
    warnAppender.start();
    warnLogger.addAppender(warnAppender);
    try {
      double beforeRefused = refused("db_unavailable");

      try (Connection held = dataSource.getConnection()) {
        assertThat(held.isValid(1)).isTrue();

        // Authorized service caller hits findById in InternalAppointmentFilter.
        HttpResponse<String> authorizedRes =
            get("/internal/v1/appointments/" + appointmentId, serviceToken);
        assertThat(authorizedRes.statusCode()).isEqualTo(503);
        assertThat(authorizedRes.headers().firstValue("Retry-After")).contains("5");
        assertThat(authorizedRes.headers().firstValue("Content-Length"))
            .contains(
                Integer.toString(authorizedRes.body().getBytes(StandardCharsets.UTF_8).length));
        assertThat(authorizedRes.headers().firstValue(HttpHeaders.CONTENT_TYPE).orElse(""))
            .startsWith("application/problem+json");
        assertThat(authorizedRes.body())
            .contains("dependency-unavailable")
            .doesNotContain("Hikari", "jdbc:", "postgresql");

        // Unauthorized caller hits findPatientId in InternalAppointmentFilter; must refuse with
        // 503 (never 500 or 200).
        HttpResponse<String> unauthorizedRes =
            get("/internal/v1/appointments/" + appointmentId, userToken);
        assertThat(unauthorizedRes.statusCode()).isEqualTo(503);
        assertThat(unauthorizedRes.headers().firstValue("Retry-After")).contains("5");
        assertThat(unauthorizedRes.body()).contains("dependency-unavailable");

        assertThat(refused("db_unavailable")).isEqualTo(beforeRefused + 2);
      }

      // Rate-limited WARN: two refusals within 10 s emit at most one WARN log (zero if another
      // test already emitted within the same 10 s window).
      long warnCount = warnAppender.list.stream().filter(e -> e.getLevel() == Level.WARN).count();
      assertThat(warnCount).isLessThanOrEqualTo(1);

      // Once the connection returns to the pool, authorized gets 200 and unauthorized gets 403.
      HttpResponse<String> recoveredAuthorized =
          get("/internal/v1/appointments/" + appointmentId, serviceToken);
      assertThat(recoveredAuthorized.statusCode()).isEqualTo(200);
      assertThat(recoveredAuthorized.body()).contains(appointmentId.toString());

      HttpResponse<String> recoveredUnauthorized =
          get("/internal/v1/appointments/" + appointmentId, userToken);
      assertThat(recoveredUnauthorized.statusCode()).isEqualTo(403);
      assertThat(recoveredUnauthorized.body()).contains("forbidden");
    } finally {
      warnLogger.detachAppender(warnAppender);
    }
  }

  private double refused(String reason) {
    return meters.get("shp_requests_refused_total").tag("reason", reason).counter().count();
  }

  private double auditFailures() {
    var counter = meters.find("shp_audit_write_failures_total").counter();
    return counter == null ? 0.0 : counter.count();
  }

  private HttpResponse<String> get(String path, String bearer) throws Exception {
    URI uri = URI.create("http://localhost:" + env.getProperty("local.server.port") + path);
    var req =
        HttpRequest.newBuilder(uri)
            .GET()
            .header(HttpHeaders.AUTHORIZATION, "Bearer " + bearer)
            .header("Accept-Language", "en")
            .build();
    try (var client = HttpClient.newHttpClient()) {
      return client.send(req, HttpResponse.BodyHandlers.ofString());
    }
  }

  private static String token(String subject, String azp, List<String> roles) {
    try {
      Instant now = Instant.now();
      var claims =
          new JWTClaimsSet.Builder()
              .issuer(TestSecurityConfig.ISSUER)
              .subject(subject)
              .audience(TestSecurityConfig.AUDIENCE)
              .claim("roles", roles)
              .claim("azp", azp)
              .issueTime(Date.from(now.minusSeconds(60)))
              .notBeforeTime(Date.from(now.minusSeconds(60)))
              .expirationTime(Date.from(now.plusSeconds(600)))
              .build();
      var jwt = new SignedJWT(new JWSHeader(JWSAlgorithm.HS256), claims);
      jwt.sign(new MACSigner(TestSecurityConfig.KEY));
      return jwt.serialize();
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }
}
