package org.shp.scheduling.infra;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.shp.scheduling.domain.AppointmentSearchCriteria;
import org.shp.scheduling.domain.SlotSearchCriteria;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.SimpleDriverDataSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * SCH-31 (US-014, NFR-P1): verifies on PostgreSQL 16 that all four hot queries documented in {@code
 * 02-db-scheduling.md} §4 (including the {@code SlotSearchRepository} practitioner and schedule
 * variants tuned in {@code V003__slot_search_indexes.sql}) use their intended indexes without
 * falling back to sequential scans.
 */
@Testcontainers
class SchedulingHotQueriesExplainTest {

  @Container
  static final PostgreSQLContainer DB =
      new PostgreSQLContainer(
          DockerImageName.parse(
                  System.getenv().getOrDefault("SHP_TEST_POSTGRES_IMAGE", "postgres:16-alpine"))
              .asCompatibleSubstituteFor("postgres"));

  private static final Instant START = Instant.parse("2026-12-01T01:00:00Z");

  private static JdbcClient jdbc;
  private static UUID targetScheduleId;
  private static UUID targetPractitionerId;
  private static UUID targetPatientId;

  @BeforeAll
  static void setupAndSeed() {
    var ds =
        new SimpleDriverDataSource(
            new org.postgresql.Driver(), DB.getJdbcUrl(), DB.getUsername(), DB.getPassword());
    Flyway.configure()
        .dataSource(ds)
        .locations("classpath:db/migration", "classpath:db/shp-messaging/postgres")
        .load()
        .migrate();
    jdbc = JdbcClient.create(ds);

    // 24 schedules: 12 specialties x 2 practitioners each
    jdbc.sql(
            """
            INSERT INTO scheduling.schedule
                (id, version_id, last_updated, active, practitioner_id, specialty, horizon_start, horizon_end, content)
            SELECT gen_random_uuid(),
                   1,
                   now(),
                   true,
                   gen_random_uuid(),
                   (ARRAY[
                     'cardiology','dermatology','pediatrics','general-medicine',
                     'neurology','oncology','orthopedics','ent',
                     'ophthalmology','obstetrics','psychiatry','urology'
                   ])[1 + ((g - 1) % 12)],
                   date '2026-12-01',
                   date '2027-11-30',
                   '{"resourceType":"Schedule"}'::jsonb
              FROM generate_series(1, 24) AS g
            """)
        .update();

    // 24,000 slots: 1,000 consecutive 15-minute slots per schedule (~28% free, ~62% busy, ~10%
    // busy-unavailable)
    jdbc.sql(
            """
            INSERT INTO scheduling.slot
                (id, version_id, last_updated, schedule_id, practitioner_id, specialty, status, start_at, end_at, content)
            SELECT gen_random_uuid(),
                   1,
                   now(),
                   s.id,
                   s.practitioner_id,
                   s.specialty,
                   CASE
                     WHEN g % 10 = 0 THEN 'busy-unavailable'
                     WHEN g % 7 < 2 THEN 'free'
                     ELSE 'busy'
                   END,
                   ?::timestamptz + (g * interval '15 minutes'),
                   ?::timestamptz + ((g + 1) * interval '15 minutes'),
                   '{"resourceType":"Slot"}'::jsonb
              FROM scheduling.schedule s
             CROSS JOIN generate_series(0, 999) AS g
            """)
        .params(Timestamp.from(START), Timestamp.from(START))
        .update();

    // 6,000 appointments distributed across 200 synthetic patients on distinct slots
    jdbc.sql(
            """
            WITH patients AS (
                SELECT row_number() OVER () - 1 AS p_idx, gen_random_uuid() AS patient_id
                  FROM generate_series(1, 200)
            ),
            numbered_slots AS (
                SELECT row_number() OVER (ORDER BY start_at, id) - 1 AS s_idx,
                       id AS slot_id,
                       practitioner_id,
                       specialty,
                       start_at,
                       end_at
                  FROM scheduling.slot
                 WHERE status = 'busy'
                 LIMIT 6000
            )
            INSERT INTO scheduling.appointment
                (id, version_id, last_updated, status, slot_id, patient_id, practitioner_id, specialty, start_at, end_at, channel, booked_by, content)
            SELECT gen_random_uuid(),
                   1,
                   now(),
                   CASE WHEN ns.s_idx % 25 = 0 THEN 'booked' ELSE 'fulfilled' END,
                   ns.slot_id,
                   p.patient_id,
                   ns.practitioner_id,
                   ns.specialty,
                   ns.start_at,
                   ns.end_at,
                   'web',
                   'synthetic-seed',
                   '{"resourceType":"Appointment"}'::jsonb
              FROM numbered_slots ns
              JOIN patients p ON p.p_idx = (ns.s_idx % 200)
            """)
        .update();

    jdbc.sql("ANALYZE scheduling.schedule").update();
    jdbc.sql("ANALYZE scheduling.slot").update();
    jdbc.sql("ANALYZE scheduling.appointment").update();

    targetScheduleId =
        jdbc.sql("SELECT id FROM scheduling.schedule WHERE specialty = 'cardiology' LIMIT 1")
            .query(UUID.class)
            .single();
    targetPractitionerId =
        jdbc.sql("SELECT practitioner_id FROM scheduling.schedule WHERE id = ?")
            .param(targetScheduleId)
            .query(UUID.class)
            .single();
    targetPatientId =
        jdbc.sql("SELECT patient_id FROM scheduling.appointment LIMIT 1")
            .query(UUID.class)
            .single();
  }

  private static String explain(String sql, Object... params) {
    List<String> lines =
        jdbc.sql("EXPLAIN (ANALYZE, BUFFERS) " + sql)
            .params(params)
            .query((rs, rowNum) -> rs.getString(1))
            .list();
    return String.join("\n", lines);
  }

  @Test
  @DisplayName("V003 creates ix_slot_by_schedule_start and ix_slot_free_by_practitioner")
  void migrationV003CreatesExpectedIndexes() {
    List<String> indexes =
        jdbc.sql(
                """
                SELECT indexname
                  FROM pg_indexes
                 WHERE schemaname = 'scheduling'
                   AND tablename = 'slot'
                """)
            .query(String.class)
            .list();

    assertThat(indexes)
        .contains(
            "ix_slot_free_by_specialty",
            "ix_slot_by_practitioner",
            "ix_slot_by_schedule_start",
            "ix_slot_free_by_practitioner",
            "ex_slot_no_overlap");
  }

  @Test
  @DisplayName("all four hot queries and slot search variants use indexes with no sequential scans")
  void allFourHotQueriesAndSlotVariantsUseIndexes() {
    Timestamp from = Timestamp.from(START);
    Timestamp oneDay = Timestamp.from(START.plusSeconds(24L * 3600));

    SlotSearchRepository slots = new SlotSearchRepository(jdbc);
    Instant end = START.plusSeconds(7L * 24 * 3600);
    String q1a =
        slots.explain(
            new SlotSearchCriteria(
                Set.of("free"), "cardiology", null, null, START, end, null, null, 20));
    assertThat(q1a).contains("ix_slot_free_by_specialty").doesNotContain("Seq Scan");

    String q1b =
        slots.explain(
            new SlotSearchCriteria(
                Set.of("free"),
                "cardiology",
                targetPractitionerId,
                null,
                START,
                end,
                null,
                null,
                20));
    assertThat(q1b).contains("Index").doesNotContain("Seq Scan");

    String q1c =
        slots.explain(
            new SlotSearchCriteria(
                Set.of("free"), null, targetPractitionerId, null, START, end, null, null, 20));
    assertThat(q1c).contains("ix_slot_free_by_practitioner").doesNotContain("Seq Scan");

    String q1d =
        slots.explain(
            new SlotSearchCriteria(
                Set.of("free"),
                "cardiology",
                null,
                null,
                START,
                end,
                START.plusSeconds(1800),
                new UUID(0, 0),
                20));
    assertThat(q1d).contains("ix_slot_free_by_specialty").doesNotContain("Seq Scan");

    // Q2: appointments of a patient ordered newest first (AppointmentSearchRepository)
    AppointmentSearchRepository appointments = new AppointmentSearchRepository(jdbc);
    String q2 =
        appointments.explain(
            new AppointmentSearchCriteria(
                targetPatientId, null, Set.of(), null, null, null, true, null, null, 20));
    assertThat(q2).contains("ix_appointment_patient_start").doesNotContain("Seq Scan");

    // Q3: appointments of a doctor on a day (AppointmentSearchRepository)
    String q3 =
        appointments.explain(
            new AppointmentSearchCriteria(
                null,
                targetPractitionerId,
                Set.of(),
                null,
                START,
                START.plusSeconds(24L * 3600),
                false,
                null,
                null,
                20));
    assertThat(q3).contains("ix_appointment_practitioner_start").doesNotContain("Seq Scan");

    // Q4a: slots of a schedule by tstzrange overlap (02-db-scheduling.md §4)
    String q4a =
        explain(
            """
            SELECT id, start_at
              FROM scheduling.slot
             WHERE schedule_id = ?
               AND tstzrange(start_at, end_at) && tstzrange(?, ?)
             ORDER BY start_at ASC, id ASC
            """,
            targetScheduleId,
            from,
            oneDay);
    assertThat(q4a).contains("ex_slot_no_overlap").doesNotContain("Seq Scan");

    // Q4b: slots of a schedule by start_at range (SlotSearchRepository, tuned in V003)
    String q4b =
        slots.explain(
            new SlotSearchCriteria(
                Set.of("free", "busy", "busy-unavailable"),
                null,
                null,
                targetScheduleId,
                START,
                end,
                null,
                null,
                20));
    assertThat(q4b).contains("ix_slot_by_schedule_start").doesNotContain("Seq Scan");
  }
}
