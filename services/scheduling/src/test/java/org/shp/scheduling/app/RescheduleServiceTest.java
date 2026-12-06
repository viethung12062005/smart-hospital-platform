package org.shp.scheduling.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.shp.scheduling.domain.BookingCommand;
import org.shp.scheduling.domain.RescheduleCommand;
import org.shp.scheduling.domain.SlotUnavailableException;
import org.shp.web.errors.ShpException;
import org.shp.web.idempotency.IdempotencyKeys;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.rabbitmq.RabbitMQContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * SCH-19 (US-017, US-019): {@link RescheduleService} transactionality, midway rollback, and
 * concurrent slot races on real PostgreSQL 16.
 */
@SpringBootTest(
    properties = {
      "shp.auth.authority=https://idp.test/realms/shp",
      "shp.auth.audience=shp-api",
      "shp.events.validate-schema=true"
    })
@Testcontainers
class RescheduleServiceTest {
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

  @Autowired BookingService bookingService;
  @Autowired RescheduleService rescheduleService;
  @Autowired JdbcClient jdbc;

  private BookingTestSupport data;
  private UUID doctor;
  private UUID schedule;
  private int counter;

  @BeforeEach
  void seed() {
    data = new BookingTestSupport(jdbc);
    data.clean();
    doctor = UUID.randomUUID();
    schedule = data.schedule(doctor, "cardiology");
    counter = 0;
  }

  private Instant in(long days) {
    return Instant.now()
        .plus(days, ChronoUnit.DAYS)
        .truncatedTo(ChronoUnit.SECONDS)
        .plusSeconds(900L * ++counter);
  }

  private UUID slot(String status, Instant start) {
    return data.slot(schedule, doctor, "cardiology", status, start);
  }

  private UUID book(UUID patient, UUID slotId, String key) {
    byte[] hash =
        IdempotencyKeys.hashBody(
            ("{\"slot\":\"" + slotId + "\"}").getBytes(StandardCharsets.UTF_8));
    return bookingService
        .book(new BookingCommand("sub-" + patient, key, hash, slotId, patient, "web", null))
        .appointment()
        .id();
  }

  private static RescheduleCommand cmd(
      UUID patient, UUID oldId, UUID newSlotId, String key, boolean staff) {
    byte[] hash =
        IdempotencyKeys.hashBody(
            ("{\"slot\":\"" + newSlotId + "\"}").getBytes(StandardCharsets.UTF_8));
    return new RescheduleCommand("sub-" + patient, key, hash, oldId, 1L, newSlotId, null, staff);
  }

  @Test
  void preservesPractitionerDisplayForSamePractitioner() {
    UUID patient = UUID.randomUUID();
    UUID oldAppt = book(patient, slot("free", in(2)), "key-display-book");
    jdbc.sql(
            "UPDATE scheduling.appointment SET content = jsonb_set(content, '{participant,1,actor,display}', to_jsonb('Dr Example'::text)) WHERE id = ?")
        .param(oldAppt)
        .update();
    var result =
        rescheduleService.reschedule(
            cmd(patient, oldAppt, slot("free", in(4)), "key-display-reschedule", false));
    assertThat(result.appointment().content()).contains("Dr Example");
  }

  @Test
  void doesNotCopyDisplayToDifferentPractitioner() {
    UUID patient = UUID.randomUUID();
    UUID oldAppt = book(patient, slot("free", in(2)), "key-other-book");
    jdbc.sql(
            "UPDATE scheduling.appointment SET content = jsonb_set(content, '{participant,1,actor,display}', to_jsonb('Dr Example'::text)) WHERE id = ?")
        .param(oldAppt)
        .update();
    UUID other = UUID.randomUUID();
    UUID otherSchedule = data.schedule(other, "cardiology");
    UUID newSlot = data.slot(otherSchedule, other, "cardiology", "free", in(4));
    var result =
        rescheduleService.reschedule(cmd(patient, oldAppt, newSlot, "key-other-reschedule", false));
    assertThat(result.appointment().content()).doesNotContain("Dr Example");
  }

  @Test
  @DisplayName("Midway failure at outbox insert rolls back everything and keeps old appointment")
  void midwayFailureRollsBackEverything() {
    UUID patient = UUID.randomUUID();
    UUID oldSlot = slot("free", in(2));
    UUID newSlot = slot("free", in(4));
    UUID oldAppt = book(patient, oldSlot, "key-seed-rollback");

    jdbc.sql(
            """
            CREATE OR REPLACE FUNCTION scheduling.fail_reschedule_outbox() RETURNS trigger AS $$
            BEGIN
              IF NEW.event_type = 'shp.scheduling.appointment-rescheduled.v1' THEN
                RAISE EXCEPTION 'simulated midway outbox failure';
              END IF;
              RETURN NEW;
            END;
            $$ LANGUAGE plpgsql;
            CREATE TRIGGER trg_fail_reschedule_outbox
              BEFORE INSERT ON scheduling.outbox
              FOR EACH ROW EXECUTE FUNCTION scheduling.fail_reschedule_outbox();
            """)
        .update();
    try {
      assertThatThrownBy(() ->
              rescheduleService.reschedule(
                  cmd(patient, oldAppt, newSlot, "key-midway-fail", false)))
          .isInstanceOf(RuntimeException.class);
    } finally {
      jdbc.sql("DROP TRIGGER IF EXISTS trg_fail_reschedule_outbox ON scheduling.outbox").update();
      jdbc.sql("DROP FUNCTION IF EXISTS scheduling.fail_reschedule_outbox()").update();
    }

    // Old appointment and slot are intact; new slot stays free; no new
    // appointment/history/outbox/key.
    assertThat(
            jdbc.sql("SELECT status FROM scheduling.appointment WHERE id = ?")
                .param(oldAppt)
                .query(String.class)
                .single())
        .isEqualTo("booked");
    assertThat(
            jdbc.sql("SELECT version_id FROM scheduling.appointment WHERE id = ?")
                .param(oldAppt)
                .query(Integer.class)
                .single())
        .isEqualTo(1);
    assertThat(
            jdbc.sql("SELECT status FROM scheduling.slot WHERE id = ?")
                .param(oldSlot)
                .query(String.class)
                .single())
        .isEqualTo("busy");
    assertThat(
            jdbc.sql("SELECT status FROM scheduling.slot WHERE id = ?")
                .param(newSlot)
                .query(String.class)
                .single())
        .isEqualTo("free");
    assertThat(
            jdbc.sql("SELECT count(*) FROM scheduling.appointment").query(Integer.class).single())
        .isEqualTo(1);
    assertThat(
            jdbc.sql("SELECT count(*) FROM scheduling.resource_history WHERE version_id = 2")
                .query(Integer.class)
                .single())
        .isZero();
    assertThat(
            jdbc.sql(
                    "SELECT count(*) FROM scheduling.outbox WHERE event_type = 'shp.scheduling.appointment-rescheduled.v1'")
                .query(Integer.class)
                .single())
        .isZero();
    assertThat(
            jdbc.sql(
                    "SELECT count(*) FROM scheduling.idempotency_key WHERE operation LIKE 'Appointment/$reschedule/%'")
                .query(Integer.class)
                .single())
        .isZero();
  }

  @Test
  @DisplayName(
      "Two concurrent reschedules onto the same slot: one wins, loser keeps old appointment")
  void concurrentRescheduleOntoSameSlot() throws Exception {
    UUID patient1 = UUID.randomUUID();
    UUID patient2 = UUID.randomUUID();
    UUID oldSlot1 = slot("free", in(2));
    UUID oldSlot2 = slot("free", in(3));
    UUID targetSlot = slot("free", in(5));
    UUID appt1 = book(patient1, oldSlot1, "key-race-seed-1");
    UUID appt2 = book(patient2, oldSlot2, "key-race-seed-2");

    CountDownLatch ready = new CountDownLatch(2);
    CountDownLatch start = new CountDownLatch(1);
    try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
      List<Callable<String>> tasks =
          List.of(
              () -> {
                ready.countDown();
                start.await();
                try {
                  rescheduleService.reschedule(
                      cmd(patient1, appt1, targetSlot, "key-race-resched-1", false));
                  return "ok-1";
                } catch (SlotUnavailableException e) {
                  return "conflict-1";
                }
              },
              () -> {
                ready.countDown();
                start.await();
                try {
                  rescheduleService.reschedule(
                      cmd(patient2, appt2, targetSlot, "key-race-resched-2", false));
                  return "ok-2";
                } catch (SlotUnavailableException e) {
                  return "conflict-2";
                }
              });
      List<Future<String>> futures = new ArrayList<>();
      for (Callable<String> t : tasks) {
        futures.add(pool.submit(t));
      }
      ready.await();
      start.countDown();

      List<String> outcomes = new ArrayList<>();
      for (Future<String> f : futures) {
        outcomes.add(f.get());
      }
      assertThat(outcomes.stream().filter(s -> s.startsWith("ok-")).count()).isEqualTo(1);
      assertThat(outcomes.stream().filter(s -> s.startsWith("conflict-")).count()).isEqualTo(1);
      // Loser's old appointment remains booked, winner's is cancelled; total appointments = 3.
      assertThat(
              jdbc.sql("SELECT count(*) FROM scheduling.appointment WHERE status = 'booked'")
                  .query(Integer.class)
                  .single())
          .isEqualTo(2);
      assertThat(
              jdbc.sql("SELECT count(*) FROM scheduling.appointment WHERE status = 'cancelled'")
                  .query(Integer.class)
                  .single())
          .isEqualTo(1);
      assertThat(
              jdbc.sql("SELECT count(*) FROM scheduling.slot WHERE status = 'free'")
                  .query(Integer.class)
                  .single())
          .isEqualTo(1);
    }
  }

  @Test
  @DisplayName(
      "Rescheduling a past-start appointment when 3 other future appointments exist is 422")
  void pastAppointmentRescheduleStillEnforcesBr03() {
    UUID patient = UUID.randomUUID();
    for (int i = 0; i < 3; i++) {
      book(patient, slot("free", in(2 + i)), "key-br03-seed-" + i);
    }
    UUID pastSlot = data.slot(schedule, doctor, "cardiology", "busy", in(-1));
    UUID pastAppt = UUID.randomUUID();
    jdbc.sql(
            """
            INSERT INTO scheduling.appointment (
              id, last_updated, status, slot_id, patient_id, practitioner_id, specialty,
              start_at, end_at, channel, booked_by, content
            ) VALUES (?, now(), 'booked', ?, ?, ?, 'cardiology', ?, ?, 'web', 'seed', '{}'::jsonb)
            """)
        .params(
            pastAppt,
            pastSlot,
            patient,
            doctor,
            java.sql.Timestamp.from(Instant.now().minus(1, ChronoUnit.DAYS)),
            java.sql.Timestamp.from(Instant.now().minus(1, ChronoUnit.DAYS).plusSeconds(900)))
        .update();
    UUID newSlot = slot("free", in(6));

    assertThatThrownBy(() ->
            rescheduleService.reschedule(cmd(patient, pastAppt, newSlot, "key-br03-past", true)))
        .isInstanceOf(ShpException.class)
        .extracting(e -> ((ShpException) e).info().code())
        .isEqualTo("max-future-appointments");
    assertThat(
            jdbc.sql("SELECT status FROM scheduling.slot WHERE id = ?")
                .param(newSlot)
                .query(String.class)
                .single())
        .isEqualTo("free");
  }
}
