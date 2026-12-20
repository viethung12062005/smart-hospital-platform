package org.shp.scheduling.app;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Date;
import java.util.Objects;
import java.util.UUID;
import org.hl7.fhir.r4.model.Slot;
import org.shp.fhir.FhirJson;
import org.shp.scheduling.domain.SlotAvailabilityChangedEvent;
import org.shp.scheduling.domain.SlotRecord;
import org.shp.scheduling.infra.SlotRepository;
import org.shp.web.errors.ShpException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Use cases for blocking (S9) and unblocking (S10) examination slots with optimistic CAS. */
@Service
public class SlotBlockService {

  public static final int MAX_REASON_LENGTH = 200;
  public static final Duration DOCTOR_QUICK_BLOCK_MIN_LEAD = Duration.ofHours(4);
  public static final int DOCTOR_MAX_QUICK_BLOCKS_PER_DAY = 2;
  public static final String APPROVED_LEAVE_COMMENT_PREFIX = "Nghỉ phép đã duyệt: ";
  public static final ZoneId VN_ZONE = ZoneId.of("Asia/Ho_Chi_Minh");

  private final SlotRepository slotRepository;
  private final Clock clock;
  private final ApplicationEventPublisher events;

  public SlotBlockService(SlotRepository slotRepository, Clock clock) {
    this(slotRepository, clock, e -> {});
  }

  @Autowired
  public SlotBlockService(
      SlotRepository slotRepository, Clock clock, ApplicationEventPublisher events) {
    this.slotRepository = Objects.requireNonNull(slotRepository, "slotRepository must not be null");
    this.clock = Objects.requireNonNull(clock, "clock must not be null");
    this.events = Objects.requireNonNull(events, "events must not be null");
  }

  /** S9 overload for coordinator/admin or internal callers (no doctor quick-slot cap). */
  @Transactional
  public SlotRecord block(UUID slotId, long expectedVersion, String reason) {
    return block(slotId, expectedVersion, reason, false);
  }

  /**
   * S9: Block a {@code free} slot ({@code free -> busy-unavailable}) with a reason (1-200 chars).
   * Rejects {@code busy} or appointment-backed slots with 409 {@code slot-has-appointment}
   * (AC-02.2), already-blocked slots with 409 {@code invalid-state-transition}, and stale versions
   * with 412 {@code version-conflict}. When {@code enforceDoctorQuickRules} is {@code true},
   * enforces at least 4 hours lead time (422 {@code cancellation-too-late}) and at most 2
   * self-blocked quick slots per Vietnam calendar day (422 {@code outside-booking-window}).
   */
  @Transactional
  public SlotRecord block(
      UUID slotId, long expectedVersion, String reason, boolean enforceDoctorQuickRules) {
    Objects.requireNonNull(slotId, "slotId must not be null");
    if (reason == null) {
      throw new ShpException("validation-failed");
    }
    String trimmed = reason.strip();
    if (trimmed.isEmpty() || trimmed.length() > MAX_REASON_LENGTH) {
      throw new ShpException("validation-failed");
    }
    if (enforceDoctorQuickRules && trimmed.startsWith(APPROVED_LEAVE_COMMENT_PREFIX.strip())) {
      throw new ShpException("validation-failed");
    }

    SlotRecord existing =
        slotRepository.findById(slotId).orElseThrow(() -> new ShpException("not-found"));
    if (existing.versionId() != expectedVersion) {
      throw new ShpException("version-conflict");
    }
    if ("busy".equals(existing.status())) {
      throw new ShpException("slot-has-appointment");
    }
    if (!"free".equals(existing.status())) {
      throw new ShpException("invalid-state-transition");
    }
    if (slotRepository.hasActiveAppointment(slotId)) {
      throw new ShpException("slot-has-appointment");
    }
    if (enforceDoctorQuickRules) {
      Instant minAllowedStart = clock.instant().plus(DOCTOR_QUICK_BLOCK_MIN_LEAD);
      if (existing.startAt().isBefore(minAllowedStart)) {
        throw new ShpException("cancellation-too-late");
      }
      LocalDate vnDay = existing.startAt().atZone(VN_ZONE).toLocalDate();
      Instant dayStart = vnDay.atStartOfDay(VN_ZONE).toInstant();
      Instant dayEnd = vnDay.plusDays(1).atStartOfDay(VN_ZONE).toInstant();
      int quickBlockedToday =
          slotRepository.countDoctorQuickBlockedInWindow(
              existing.practitionerId(), dayStart, dayEnd, APPROVED_LEAVE_COMMENT_PREFIX.strip());
      if (quickBlockedToday >= DOCTOR_MAX_QUICK_BLOCKS_PER_DAY) {
        throw new ShpException("outside-booking-window");
      }
    }

    return transition(
        existing,
        expectedVersion,
        "free",
        "busy-unavailable",
        Slot.SlotStatus.BUSYUNAVAILABLE,
        trimmed,
        true);
  }

  /** S10 overload for coordinator/admin or internal callers. */
  @Transactional
  public SlotRecord unblock(UUID slotId, long expectedVersion) {
    return unblock(slotId, expectedVersion, false);
  }

  /**
   * S10: Unblock a {@code busy-unavailable} slot ({@code busy-unavailable -> free}) and clear its
   * block reason comment. Rejects any other state with 409 {@code invalid-state-transition}, and
   * stale versions with 412 {@code version-conflict}. When {@code enforceDoctorQuickRules} is
   * {@code true}, requires at least 4 hours lead time and forbids self-unblocking manager-approved
   * leave slots.
   */
  @Transactional
  public SlotRecord unblock(UUID slotId, long expectedVersion, boolean enforceDoctorQuickRules) {
    Objects.requireNonNull(slotId, "slotId must not be null");

    SlotRecord existing =
        slotRepository.findById(slotId).orElseThrow(() -> new ShpException("not-found"));
    if (existing.versionId() != expectedVersion) {
      throw new ShpException("version-conflict");
    }
    if (!"busy-unavailable".equals(existing.status())) {
      throw new ShpException("invalid-state-transition");
    }
    if (enforceDoctorQuickRules) {
      Instant minAllowedStart = clock.instant().plus(DOCTOR_QUICK_BLOCK_MIN_LEAD);
      if (existing.startAt().isBefore(minAllowedStart)) {
        throw new ShpException("cancellation-too-late");
      }
      Slot parsed = FhirJson.parse(existing.content(), Slot.class);
      String existingComment = parsed.getComment() != null ? parsed.getComment() : "";
      if (existingComment.startsWith(APPROVED_LEAVE_COMMENT_PREFIX.strip())) {
        throw new ShpException("invalid-state-transition");
      }
    }

    return transition(
        existing, expectedVersion, "busy-unavailable", "free", Slot.SlotStatus.FREE, null, false);
  }

  private SlotRecord transition(
      SlotRecord existing,
      long expectedVersion,
      String expectedStatus,
      String targetStatus,
      Slot.SlotStatus fhirStatus,
      String comment,
      boolean blocking) {
    Instant now = clock.instant();
    int nextVersion = existing.versionId() + 1;

    Slot fhirSlot = FhirJson.parse(existing.content(), Slot.class);
    fhirSlot.setId("Slot/" + existing.id());
    fhirSlot.getMeta().setVersionId(String.valueOf(nextVersion)).setLastUpdated(Date.from(now));
    fhirSlot.setStatus(fhirStatus);
    fhirSlot.setComment(comment);
    String updatedContent = FhirJson.serialize(fhirSlot);

    SlotRecord updated =
        slotRepository
            .updateStatusWithCas(
                existing.id(),
                existing.versionId(),
                expectedStatus,
                targetStatus,
                now,
                updatedContent)
            .orElseThrow(() -> conflictAfterCasMiss(existing.id(), expectedVersion, blocking));
    events.publishEvent(
        SlotAvailabilityChangedEvent.forSlot(
            updated.practitionerId(),
            updated.specialty(),
            updated.scheduleId(),
            updated.startAt()));
    return updated;
  }

  private RuntimeException conflictAfterCasMiss(
      UUID slotId, long expectedVersion, boolean blocking) {
    SlotRecord current =
        slotRepository.findById(slotId).orElseThrow(() -> new ShpException("not-found"));
    if (current.versionId() != expectedVersion) {
      return new ShpException("version-conflict");
    }
    if (blocking && "busy".equals(current.status())) {
      return new ShpException("slot-has-appointment");
    }
    return new ShpException("invalid-state-transition");
  }
}
