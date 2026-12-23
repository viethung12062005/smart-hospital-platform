package org.shp.scheduling.app;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import org.hl7.fhir.r4.model.Schedule;
import org.shp.fhir.FhirJson;
import org.shp.scheduling.domain.LeaveRequestRecord;
import org.shp.scheduling.domain.ScheduleRecord;
import org.shp.scheduling.domain.SlotRecord;
import org.shp.scheduling.infra.LeaveRequestRepository;
import org.shp.scheduling.infra.ScheduleRepository;
import org.shp.scheduling.infra.SlotRepository;
import org.shp.web.errors.ShpException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Application service for doctor leave requests and coordinator/admin approval (S19–S22).
 *
 * <p>Governance &amp; timebound rules:
 *
 * <ul>
 *   <li>Leave requests must start at least 1 calendar day in advance ({@code fromDate >= tomorrow}
 *       in {@code Asia/Ho_Chi_Minh}), span at most 30 days, and end within 90 days.
 *   <li>Only {@code nurse} or {@code admin} can approve/reject (S22). Approval atomically blocks
 *       all matching {@code free} slots of that schedule while leaving {@code busy} appointments
 *       untouched for nurse rescheduling.
 * </ul>
 */
@Service
public class LeaveRequestService {

  public static final ZoneId VN_ZONE = ZoneId.of("Asia/Ho_Chi_Minh");
  public static final int MAX_REASON_LENGTH = 300;
  public static final int MAX_SPAN_DAYS = 30;
  public static final int MAX_HORIZON_DAYS = 90;

  private static final Set<String> VALID_SHIFTS = Set.of("all", "morning", "afternoon", "evening");
  private static final Set<String> VALID_STATUSES =
      Set.of("pending", "approved", "rejected", "cancelled");

  public record SlotImpact(int freeSlotsCount, int bookedConflictCount) {}

  public record LeaveRequestView(
      LeaveRequestRecord record, int freeSlotsCount, int bookedConflictCount) {}

  private final LeaveRequestRepository leaveRepository;
  private final ScheduleRepository scheduleRepository;
  private final SlotRepository slotRepository;
  private final SlotBlockService slotBlockService;
  private final Clock clock;

  public LeaveRequestService(
      LeaveRequestRepository leaveRepository,
      ScheduleRepository scheduleRepository,
      SlotRepository slotRepository,
      SlotBlockService slotBlockService,
      Clock clock) {
    this.leaveRepository =
        Objects.requireNonNull(leaveRepository, "leaveRepository must not be null");
    this.scheduleRepository =
        Objects.requireNonNull(scheduleRepository, "scheduleRepository must not be null");
    this.slotRepository = Objects.requireNonNull(slotRepository, "slotRepository must not be null");
    this.slotBlockService =
        Objects.requireNonNull(slotBlockService, "slotBlockService must not be null");
    this.clock = Objects.requireNonNull(clock, "clock must not be null");
  }

  /** S19: List leave requests filtered by optional status and practitionerId. */
  @Transactional(readOnly = true)
  public List<LeaveRequestView> list(String status, UUID practitionerId) {
    String normalizedStatus = null;
    if (status != null && !status.isBlank()) {
      normalizedStatus = status.strip();
      if (!VALID_STATUSES.contains(normalizedStatus)) {
        throw new ShpException("validation-failed");
      }
    }
    List<LeaveRequestRecord> rows =
        leaveRepository.findFiltered(normalizedStatus, practitionerId, 100);
    List<LeaveRequestView> out = new ArrayList<>(rows.size());
    for (LeaveRequestRecord r : rows) {
      SlotImpact impact = computeImpact(r.scheduleId(), r.fromDate(), r.toDate(), r.shift());
      out.add(new LeaveRequestView(r, impact.freeSlotsCount(), impact.bookedConflictCount()));
    }
    return out;
  }

  /** S20: Submit a new pending leave request for a schedule. */
  @Transactional
  public LeaveRequestView submit(
      UUID scheduleId,
      String fromDateRaw,
      String toDateRaw,
      String shiftRaw,
      String reasonRaw,
      String requestedBy) {
    Objects.requireNonNull(scheduleId, "scheduleId must not be null");
    ScheduleRecord schedule =
        scheduleRepository.findById(scheduleId).orElseThrow(() -> new ShpException("not-found"));
    if (!schedule.active()) {
      throw new ShpException("invalid-state-transition");
    }

    LocalDate fromDate = parseDate(fromDateRaw);
    LocalDate toDate = parseDate(toDateRaw);
    if (toDate.isBefore(fromDate)) {
      throw new ShpException("validation-failed");
    }

    String shift = shiftRaw != null ? shiftRaw.strip() : "";
    if (!VALID_SHIFTS.contains(shift)) {
      throw new ShpException("validation-failed");
    }

    String reason = reasonRaw != null ? reasonRaw.strip() : "";
    if (reason.isEmpty() || reason.length() > MAX_REASON_LENGTH) {
      throw new ShpException("validation-failed");
    }

    // Timebound rule: must give at least 1 calendar day notice (fromDate >= tomorrow in VN time).
    LocalDate todayVn = LocalDate.now(clock.withZone(VN_ZONE));
    if (fromDate.isBefore(todayVn.plusDays(1))) {
      throw new ShpException("outside-booking-window");
    }
    long spanDays = ChronoUnit.DAYS.between(fromDate, toDate) + 1;
    if (spanDays > MAX_SPAN_DAYS || toDate.isAfter(todayVn.plusDays(MAX_HORIZON_DAYS))) {
      throw new ShpException("outside-booking-window");
    }

    if (leaveRepository.hasOverlappingPending(schedule.practitionerId(), fromDate, toDate, shift)) {
      throw new ShpException("invalid-state-transition");
    }

    String practitionerDisplay = extractActorDisplay(schedule);
    Instant now = clock.instant();
    LeaveRequestRecord toInsert =
        new LeaveRequestRecord(
            UUID.randomUUID(),
            1,
            schedule.id(),
            schedule.practitionerId(),
            practitionerDisplay,
            schedule.specialty(),
            fromDate,
            toDate,
            shift,
            reason,
            "pending",
            requestedBy != null && !requestedBy.isBlank() ? requestedBy : "unknown",
            now,
            null,
            null,
            null,
            null,
            0);
    LeaveRequestRecord saved = leaveRepository.insert(toInsert);
    SlotImpact impact = computeImpact(saved.scheduleId(), saved.fromDate(), saved.toDate(), shift);
    return new LeaveRequestView(saved, impact.freeSlotsCount(), impact.bookedConflictCount());
  }

  /** S21: Cancel a pending leave request. */
  @Transactional
  public LeaveRequestView cancel(UUID leaveRequestId) {
    Objects.requireNonNull(leaveRequestId, "leaveRequestId must not be null");
    LeaveRequestRecord existing =
        leaveRepository.findById(leaveRequestId).orElseThrow(() -> new ShpException("not-found"));
    if (!"pending".equals(existing.status())) {
      throw new ShpException("invalid-state-transition");
    }
    LeaveRequestRecord updated =
        leaveRepository
            .cancelPending(existing.id(), existing.versionId())
            .orElseThrow(() -> new ShpException("invalid-state-transition"));
    SlotImpact impact =
        computeImpact(updated.scheduleId(), updated.fromDate(), updated.toDate(), updated.shift());
    return new LeaveRequestView(updated, impact.freeSlotsCount(), impact.bookedConflictCount());
  }

  /**
   * S22: Review ({@code approved} or {@code rejected}) a pending leave request. Approval atomically
   * blocks all matching {@code free} slots in the window and records {@code blockedSlotsCount}.
   */
  @Transactional
  public LeaveRequestView review(
      UUID leaveRequestId,
      String decisionRaw,
      String noteRaw,
      String reviewerSubject,
      String reviewerRole) {
    Objects.requireNonNull(leaveRequestId, "leaveRequestId must not be null");
    LeaveRequestRecord existing =
        leaveRepository.findById(leaveRequestId).orElseThrow(() -> new ShpException("not-found"));
    if (!"pending".equals(existing.status())) {
      throw new ShpException("invalid-state-transition");
    }

    String decision = decisionRaw != null ? decisionRaw.strip() : "";
    if (!"approved".equals(decision) && !"rejected".equals(decision)) {
      throw new ShpException("validation-failed");
    }

    String note = noteRaw != null ? noteRaw.strip() : "";
    if ("rejected".equals(decision) && note.isEmpty()) {
      throw new ShpException("validation-failed");
    }
    if (note.length() > MAX_REASON_LENGTH) {
      throw new ShpException("validation-failed");
    }
    String persistedNote = note.isEmpty() ? null : note;

    int blockedCount = 0;
    if ("approved".equals(decision)) {
      List<SlotRecord> windowSlots =
          matchingSlots(
              existing.scheduleId(), existing.fromDate(), existing.toDate(), existing.shift());
      String blockReason = buildApprovedLeaveComment(existing.reason());
      for (SlotRecord slot : windowSlots) {
        if ("free".equals(slot.status()) && !slotRepository.hasActiveAppointment(slot.id())) {
          slotBlockService.block(slot.id(), slot.versionId(), blockReason, false);
          blockedCount++;
        }
      }
    }

    Instant now = clock.instant();
    LeaveRequestRecord updated =
        leaveRepository
            .completeReview(
                existing.id(),
                existing.versionId(),
                decision,
                reviewerSubject != null && !reviewerSubject.isBlank() ? reviewerSubject : "unknown",
                reviewerRole,
                now,
                persistedNote,
                blockedCount)
            .orElseThrow(() -> new ShpException("invalid-state-transition"));
    SlotImpact impact =
        computeImpact(updated.scheduleId(), updated.fromDate(), updated.toDate(), updated.shift());
    return new LeaveRequestView(updated, impact.freeSlotsCount(), impact.bookedConflictCount());
  }

  private SlotImpact computeImpact(
      UUID scheduleId, LocalDate fromDate, LocalDate toDate, String shift) {
    List<SlotRecord> slots = matchingSlots(scheduleId, fromDate, toDate, shift);
    int freeCount = 0;
    int bookedCount = 0;
    for (SlotRecord s : slots) {
      if ("free".equals(s.status())) {
        freeCount++;
      } else if ("busy".equals(s.status())) {
        bookedCount++;
      }
    }
    return new SlotImpact(freeCount, bookedCount);
  }

  private List<SlotRecord> matchingSlots(
      UUID scheduleId, LocalDate fromDate, LocalDate toDate, String shift) {
    Instant start = fromDate.atStartOfDay(VN_ZONE).toInstant();
    Instant end = toDate.plusDays(1).atStartOfDay(VN_ZONE).toInstant();
    List<SlotRecord> raw = slotRepository.findByScheduleAndRange(scheduleId, start, end);
    List<SlotRecord> filtered = new ArrayList<>(raw.size());
    for (SlotRecord s : raw) {
      if (matchesShift(s.startAt(), shift)) {
        filtered.add(s);
      }
    }
    return filtered;
  }

  private static boolean matchesShift(Instant startAt, String shift) {
    if ("all".equals(shift)) {
      return true;
    }
    int vnHour = startAt.atZone(VN_ZONE).getHour();
    if ("morning".equals(shift)) {
      return vnHour < 12;
    }
    if ("afternoon".equals(shift)) {
      return vnHour >= 12 && vnHour < 17;
    }
    return vnHour >= 17;
  }

  private static String buildApprovedLeaveComment(String reason) {
    String full = SlotBlockService.APPROVED_LEAVE_COMMENT_PREFIX + reason;
    if (full.length() <= SlotBlockService.MAX_REASON_LENGTH) {
      return full;
    }
    return full.substring(0, SlotBlockService.MAX_REASON_LENGTH);
  }

  private static LocalDate parseDate(String raw) {
    if (raw == null || raw.isBlank()) {
      throw new ShpException("validation-failed");
    }
    try {
      return LocalDate.parse(raw.strip());
    } catch (DateTimeParseException e) {
      throw new ShpException("validation-failed");
    }
  }

  private static String extractActorDisplay(ScheduleRecord schedule) {
    try {
      Schedule parsed = FhirJson.parse(schedule.content(), Schedule.class);
      if (!parsed.getActor().isEmpty() && parsed.getActorFirstRep().hasDisplay()) {
        return parsed.getActorFirstRep().getDisplay();
      }
    } catch (RuntimeException ignored) {
      // Fall back to null if schedule JSON omits display.
    }
    return null;
  }
}
