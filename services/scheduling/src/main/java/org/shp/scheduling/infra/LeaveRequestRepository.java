package org.shp.scheduling.infra;

import java.sql.Date;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.shp.scheduling.domain.LeaveRequestRecord;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/** Repository for {@code scheduling.leave_request} rows (S19–S22). */
@Repository
public class LeaveRequestRepository {

  private static final RowMapper<LeaveRequestRecord> MAPPER =
      (rs, rowNum) -> {
        Timestamp reviewedTs = rs.getTimestamp("reviewed_at");
        return new LeaveRequestRecord(
            rs.getObject("id", UUID.class),
            rs.getInt("version_id"),
            rs.getObject("schedule_id", UUID.class),
            rs.getObject("practitioner_id", UUID.class),
            rs.getString("practitioner_display"),
            rs.getString("specialty"),
            rs.getDate("from_date").toLocalDate(),
            rs.getDate("to_date").toLocalDate(),
            rs.getString("shift"),
            rs.getString("reason"),
            rs.getString("status"),
            rs.getString("requested_by"),
            rs.getTimestamp("created_at").toInstant(),
            rs.getString("reviewed_by"),
            rs.getString("reviewed_by_role"),
            reviewedTs != null ? reviewedTs.toInstant() : null,
            rs.getString("review_note"),
            rs.getInt("blocked_slots_count"));
      };

  private final JdbcClient jdbc;

  public LeaveRequestRepository(JdbcClient jdbc) {
    this.jdbc = Objects.requireNonNull(jdbc, "jdbc must not be null");
  }

  @Transactional
  public LeaveRequestRecord insert(LeaveRequestRecord r) {
    Objects.requireNonNull(r, "r must not be null");
    return jdbc.sql(
            """
            INSERT INTO scheduling.leave_request (
                id, version_id, schedule_id, practitioner_id, practitioner_display,
                specialty, from_date, to_date, shift, reason, status,
                requested_by, created_at, reviewed_by, reviewed_by_role,
                reviewed_at, review_note, blocked_slots_count
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            RETURNING *
            """)
        .params(
            r.id(),
            r.versionId(),
            r.scheduleId(),
            r.practitionerId(),
            r.practitionerDisplay(),
            r.specialty(),
            Date.valueOf(r.fromDate()),
            Date.valueOf(r.toDate()),
            r.shift(),
            r.reason(),
            r.status(),
            r.requestedBy(),
            Timestamp.from(r.createdAt()),
            r.reviewedBy(),
            r.reviewedByRole(),
            r.reviewedAt() != null ? Timestamp.from(r.reviewedAt()) : null,
            r.reviewNote(),
            r.blockedSlotsCount())
        .query(MAPPER)
        .single();
  }

  @Transactional(readOnly = true)
  public Optional<LeaveRequestRecord> findById(UUID id) {
    Objects.requireNonNull(id, "id must not be null");
    return jdbc.sql("SELECT * FROM scheduling.leave_request WHERE id = ?")
        .param(id)
        .query(MAPPER)
        .optional();
  }

  @Transactional(readOnly = true)
  public boolean hasOverlappingPending(
      UUID practitionerId, LocalDate fromDate, LocalDate toDate, String shift) {
    Objects.requireNonNull(practitionerId, "practitionerId must not be null");
    Objects.requireNonNull(fromDate, "fromDate must not be null");
    Objects.requireNonNull(toDate, "toDate must not be null");
    Objects.requireNonNull(shift, "shift must not be null");
    return Boolean.TRUE.equals(
        jdbc.sql(
                """
                SELECT EXISTS (
                    SELECT 1
                    FROM scheduling.leave_request
                    WHERE practitioner_id = ?
                      AND status = 'pending'
                      AND from_date <= ?
                      AND to_date >= ?
                      AND (shift = 'all' OR ? = 'all' OR shift = ?)
                )
                """)
            .params(practitionerId, Date.valueOf(toDate), Date.valueOf(fromDate), shift, shift)
            .query(Boolean.class)
            .single());
  }

  @Transactional(readOnly = true)
  public List<LeaveRequestRecord> findFiltered(String status, UUID practitionerId, int limit) {
    StringBuilder sql = new StringBuilder("SELECT * FROM scheduling.leave_request WHERE 1=1");
    List<Object> params = new ArrayList<>();
    if (status != null && !status.isBlank()) {
      sql.append(" AND status = ?");
      params.add(status);
    }
    if (practitionerId != null) {
      sql.append(" AND practitioner_id = ?");
      params.add(practitionerId);
    }
    sql.append(
        " ORDER BY CASE WHEN status = 'pending' THEN 0 ELSE 1 END, from_date ASC, created_at DESC LIMIT ?");
    params.add(limit);
    return jdbc.sql(sql.toString()).params(params).query(MAPPER).list();
  }

  @Transactional
  public Optional<LeaveRequestRecord> cancelPending(UUID id, int expectedVersion) {
    Objects.requireNonNull(id, "id must not be null");
    return jdbc.sql(
            """
            UPDATE scheduling.leave_request
               SET status = 'cancelled',
                   version_id = version_id + 1
             WHERE id = ? AND version_id = ? AND status = 'pending'
            RETURNING *
            """)
        .params(id, expectedVersion)
        .query(MAPPER)
        .optional();
  }

  @Transactional
  public Optional<LeaveRequestRecord> completeReview(
      UUID id,
      int expectedVersion,
      String targetStatus,
      String reviewedBy,
      String reviewedByRole,
      Instant reviewedAt,
      String reviewNote,
      int blockedSlotsCount) {
    Objects.requireNonNull(id, "id must not be null");
    Objects.requireNonNull(targetStatus, "targetStatus must not be null");
    Objects.requireNonNull(reviewedAt, "reviewedAt must not be null");
    return jdbc.sql(
            """
            UPDATE scheduling.leave_request
               SET status = ?,
                   version_id = version_id + 1,
                   reviewed_by = ?,
                   reviewed_by_role = ?,
                   reviewed_at = ?,
                   review_note = ?,
                   blocked_slots_count = ?
             WHERE id = ? AND version_id = ? AND status = 'pending'
            RETURNING *
            """)
        .params(
            targetStatus,
            reviewedBy,
            reviewedByRole,
            Timestamp.from(reviewedAt),
            reviewNote,
            blockedSlotsCount,
            id,
            expectedVersion)
        .query(MAPPER)
        .optional();
  }
}
