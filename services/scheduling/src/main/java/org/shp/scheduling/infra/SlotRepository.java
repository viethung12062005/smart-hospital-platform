package org.shp.scheduling.infra;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.shp.scheduling.domain.SlotRecord;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/** Repository for {@code scheduling.slot} (FHIR Slot) rows and the booking compare-and-set. */
@Repository
public class SlotRepository {

  private static final RowMapper<SlotRecord> SLOT_MAPPER =
      (rs, rowNum) ->
          new SlotRecord(
              rs.getObject("id", UUID.class),
              rs.getInt("version_id"),
              rs.getTimestamp("last_updated").toInstant(),
              rs.getObject("schedule_id", UUID.class),
              rs.getObject("practitioner_id", UUID.class),
              rs.getString("specialty"),
              rs.getString("status"),
              rs.getTimestamp("start_at").toInstant(),
              rs.getTimestamp("end_at").toInstant(),
              rs.getString("content"));

  /** The slot data booking needs, as returned by the claim or by a re-read. */
  public record SlotFacts(
      UUID id, UUID practitionerId, String specialty, String status, Instant start, Instant end) {}

  private final JdbcClient jdbc;

  public SlotRepository(JdbcClient jdbc) {
    this.jdbc = Objects.requireNonNull(jdbc, "jdbc must not be null");
  }

  /**
   * Insert a slot if it does not conflict with an existing slot (including overlapping slots
   * enforced by {@code ex_slot_no_overlap}).
   *
   * @return {@code true} if the slot was inserted, {@code false} if skipped on conflict
   */
  @Transactional
  public boolean insertIfNotOverlapping(SlotRecord slot) {
    Objects.requireNonNull(slot, "slot must not be null");
    int rows =
        jdbc.sql(
                """
                INSERT INTO scheduling.slot (
                    id, version_id, last_updated, schedule_id, practitioner_id,
                    specialty, status, start_at, end_at, content
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb)
                ON CONFLICT DO NOTHING
                """)
            .params(
                slot.id(),
                slot.versionId(),
                Timestamp.from(slot.lastUpdated()),
                slot.scheduleId(),
                slot.practitionerId(),
                slot.specialty(),
                slot.status(),
                Timestamp.from(slot.startAt()),
                Timestamp.from(slot.endAt()),
                slot.content())
            .update();
    return rows == 1;
  }

  /** Return all slots for a schedule, ordered chronologically. */
  @Transactional(readOnly = true)
  public List<SlotRecord> findByScheduleId(UUID scheduleId) {
    Objects.requireNonNull(scheduleId, "scheduleId must not be null");
    return jdbc.sql(
            """
            SELECT id, version_id, last_updated, schedule_id, practitioner_id,
                   specialty, status, start_at, end_at, content
            FROM scheduling.slot
            WHERE schedule_id = ?
            ORDER BY start_at ASC, id ASC
            """)
        .param(scheduleId)
        .query(SLOT_MAPPER)
        .list();
  }

  /** Look up a single slot by primary key. */
  @Transactional(readOnly = true)
  public Optional<SlotRecord> findById(UUID id) {
    Objects.requireNonNull(id, "id must not be null");
    return jdbc.sql(
            """
            SELECT id, version_id, last_updated, schedule_id, practitioner_id,
                   specialty, status, start_at, end_at, content
            FROM scheduling.slot
            WHERE id = ?
            """)
        .param(id)
        .query(SLOT_MAPPER)
        .optional();
  }

  /**
   * Compare-and-set {@code free -> busy} for a slot that starts after {@code now} and before {@code
   * windowEnd} (BR-04). No row lock is held beyond the statement; the caller's transaction keeps
   * the change until commit. Empty means the slot was not claimed (use {@link #find}).
   */
  public Optional<SlotFacts> claimFree(UUID slotId, Instant now, Instant windowEnd) {
    return jdbc.sql(
            """
            UPDATE scheduling.slot
               SET status = 'busy', version_id = version_id + 1, last_updated = ?,
                   content = jsonb_set(content, '{status}', '"busy"')
             WHERE id = ? AND status = 'free' AND start_at > ? AND start_at < ?
            RETURNING id, practitioner_id, specialty, status, start_at, end_at
            """)
        .params(Timestamp.from(now), slotId, Timestamp.from(now), Timestamp.from(windowEnd))
        .query((rs, i) ->
            new SlotFacts(
                rs.getObject("id", UUID.class),
                rs.getObject("practitioner_id", UUID.class),
                rs.getString("specialty"),
                rs.getString("status"),
                rs.getTimestamp("start_at").toInstant(),
                rs.getTimestamp("end_at").toInstant()))
        .optional();
  }

  /**
   * Cancel return path (02-db §3.2): {@code busy -> free}, only while the slot is in the future.
   */
  public boolean releaseIfFuture(UUID slotId, Instant now) {
    return jdbc.sql(
                """
                UPDATE scheduling.slot
                   SET status = 'free', version_id = version_id + 1, last_updated = ?,
                       content = jsonb_set(content, '{status}', '"free"')
                 WHERE id = ? AND status = 'busy' AND start_at > ?
                """)
            .params(Timestamp.from(now), slotId, Timestamp.from(now))
            .update()
        > 0;
  }

  /**
   * Return {@code true} if the slot currently has an active (booked/arrived/fulfilled) appointment.
   */
  @Transactional(readOnly = true)
  public boolean hasActiveAppointment(UUID slotId) {
    Objects.requireNonNull(slotId, "slotId must not be null");
    return Boolean.TRUE.equals(
        jdbc.sql(
                """
                SELECT EXISTS (
                    SELECT 1
                    FROM scheduling.appointment
                    WHERE slot_id = ? AND status IN ('booked', 'arrived', 'fulfilled')
                )
                """)
            .param(slotId)
            .query(Boolean.class)
            .single());
  }

  /**
   * Compare-and-set slot status and JSON content guarded by expected {@code version_id} and {@code
   * status}.
   */
  @Transactional
  public Optional<SlotRecord> updateStatusWithCas(
      UUID id,
      int expectedVersion,
      String expectedStatus,
      String targetStatus,
      Instant lastUpdated,
      String content) {
    Objects.requireNonNull(id, "id must not be null");
    Objects.requireNonNull(expectedStatus, "expectedStatus must not be null");
    Objects.requireNonNull(targetStatus, "targetStatus must not be null");
    Objects.requireNonNull(lastUpdated, "lastUpdated must not be null");
    Objects.requireNonNull(content, "content must not be null");
    return jdbc.sql(
            """
            UPDATE scheduling.slot
               SET status = ?,
                   version_id = version_id + 1,
                   last_updated = ?,
                   content = ?::jsonb
             WHERE id = ? AND version_id = ? AND status = ?
            RETURNING id, version_id, last_updated, schedule_id, practitioner_id,
                      specialty, status, start_at, end_at, content
            """)
        .params(
            targetStatus, Timestamp.from(lastUpdated), content, id, expectedVersion, expectedStatus)
        .query(SLOT_MAPPER)
        .optional();
  }

  /** Read a slot, to tell why a claim failed. */
  public Optional<SlotFacts> find(UUID slotId) {
    return jdbc.sql(
            "SELECT id, practitioner_id, specialty, status, start_at, end_at FROM scheduling.slot WHERE id = ?")
        .param(slotId)
        .query((rs, i) ->
            new SlotFacts(
                rs.getObject("id", UUID.class),
                rs.getObject("practitioner_id", UUID.class),
                rs.getString("specialty"),
                rs.getString("status"),
                rs.getTimestamp("start_at").toInstant(),
                rs.getTimestamp("end_at").toInstant()))
        .optional();
  }

  /** Return all slots for a schedule within {@code [rangeStart, rangeEnd)}, ordered by start. */
  @Transactional(readOnly = true)
  public List<SlotRecord> findByScheduleAndRange(
      UUID scheduleId, Instant rangeStart, Instant rangeEnd) {
    Objects.requireNonNull(scheduleId, "scheduleId must not be null");
    Objects.requireNonNull(rangeStart, "rangeStart must not be null");
    Objects.requireNonNull(rangeEnd, "rangeEnd must not be null");
    return jdbc.sql(
            """
            SELECT id, version_id, last_updated, schedule_id, practitioner_id,
                   specialty, status, start_at, end_at, content
            FROM scheduling.slot
            WHERE schedule_id = ? AND start_at >= ? AND start_at < ?
            ORDER BY start_at ASC, id ASC
            """)
        .params(scheduleId, Timestamp.from(rangeStart), Timestamp.from(rangeEnd))
        .query(SLOT_MAPPER)
        .list();
  }

  /**
   * Count doctor self-blocked quick slots ({@code busy-unavailable} excluding formal approved leave
   * comments starting with {@code approvedLeavePrefix}) within a calendar-day window.
   */
  @Transactional(readOnly = true)
  public int countDoctorQuickBlockedInWindow(
      UUID practitionerId, Instant dayStart, Instant dayEnd, String approvedLeavePrefix) {
    Objects.requireNonNull(practitionerId, "practitionerId must not be null");
    Objects.requireNonNull(dayStart, "dayStart must not be null");
    Objects.requireNonNull(dayEnd, "dayEnd must not be null");
    Integer count =
        jdbc.sql(
                """
                SELECT COUNT(*)
                FROM scheduling.slot
                WHERE practitioner_id = ?
                  AND status = 'busy-unavailable'
                  AND start_at >= ?
                  AND start_at < ?
                  AND COALESCE(content->>'comment', '') NOT LIKE ?
                """)
            .params(
                practitionerId,
                Timestamp.from(dayStart),
                Timestamp.from(dayEnd),
                approvedLeavePrefix + "%")
            .query(Integer.class)
            .single();
    return count != null ? count : 0;
  }
}
