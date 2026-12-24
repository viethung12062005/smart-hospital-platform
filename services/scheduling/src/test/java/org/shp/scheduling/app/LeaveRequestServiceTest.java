package org.shp.scheduling.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;
import java.util.Date;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.hl7.fhir.r4.model.Reference;
import org.hl7.fhir.r4.model.Schedule;
import org.hl7.fhir.r4.model.Slot;
import org.junit.jupiter.api.Test;
import org.shp.fhir.FhirJson;
import org.shp.scheduling.domain.LeaveRequestRecord;
import org.shp.scheduling.domain.ScheduleRecord;
import org.shp.scheduling.domain.SlotRecord;
import org.shp.scheduling.infra.LeaveRequestRepository;
import org.shp.scheduling.infra.ScheduleRepository;
import org.shp.scheduling.infra.SlotRepository;
import org.shp.web.errors.ShpException;

class LeaveRequestServiceTest {

  private static final ZoneId VN_ZONE = ZoneId.of("Asia/Ho_Chi_Minh");
  private static final Instant FIXED_NOW = Instant.parse("2026-12-20T03:00:00Z"); // 10:00 VN
  private static final Clock CLOCK = Clock.fixed(FIXED_NOW, VN_ZONE);

  @Test
  void doctorQuickSlotBlockEnforcesFourHourLeadTimeAndTwoPerDayCap() {
    SlotRepository repo = mock(SlotRepository.class);
    SlotBlockService svc = new SlotBlockService(repo, CLOCK);
    UUID docId = UUID.randomUUID();
    UUID schedId = UUID.randomUUID();

    // 1) Slot starting in 2 hours (< 4h) -> 422 cancellation-too-late for doctor
    UUID nearId = UUID.randomUUID();
    SlotRecord nearSlot =
        makeSlot(nearId, schedId, docId, "free", FIXED_NOW.plus(2, ChronoUnit.HOURS), null);
    when(repo.findById(nearId)).thenReturn(Optional.of(nearSlot));
    when(repo.hasActiveAppointment(nearId)).thenReturn(false);

    assertThatThrownBy(() -> svc.block(nearId, 1, "Meeting", true))
        .isInstanceOf(ShpException.class)
        .extracting(e -> ((ShpException) e).info().code())
        .isEqualTo("cancellation-too-late");

    // 2) Slot starting in 6 hours (>= 4h), already 2 quick-blocked today -> 422
    // outside-booking-window
    UUID okId = UUID.randomUUID();
    SlotRecord okSlot =
        makeSlot(okId, schedId, docId, "free", FIXED_NOW.plus(6, ChronoUnit.HOURS), null);
    when(repo.findById(okId)).thenReturn(Optional.of(okSlot));
    when(repo.hasActiveAppointment(okId)).thenReturn(false);
    when(repo.countDoctorQuickBlockedInWindow(eq(docId), any(), any(), anyString())).thenReturn(2);

    assertThatThrownBy(() -> svc.block(okId, 1, "Third quick slot", true))
        .isInstanceOf(ShpException.class)
        .extracting(e -> ((ShpException) e).info().code())
        .isEqualTo("outside-booking-window");

    // 3) When quick-blocked count is 1 (< 2), doctor quick block succeeds
    when(repo.countDoctorQuickBlockedInWindow(eq(docId), any(), any(), anyString())).thenReturn(1);
    when(repo.updateStatusWithCas(
            eq(okId), eq(1), eq("free"), eq("busy-unavailable"), any(), any()))
        .thenAnswer(inv ->
            Optional.of(
                new SlotRecord(
                    okId,
                    2,
                    FIXED_NOW,
                    schedId,
                    docId,
                    "cardiology",
                    "busy-unavailable",
                    okSlot.startAt(),
                    okSlot.endAt(),
                    inv.getArgument(5))));

    SlotRecord blocked = svc.block(okId, 1, "Personal errand", true);
    assertThat(blocked.status()).isEqualTo("busy-unavailable");
  }

  @Test
  void submitRequiresTomorrowNoticeAndReviewApprovesOnlyMatchingFreeSlots() {
    LeaveRequestRepository leaveRepo = mock(LeaveRequestRepository.class);
    ScheduleRepository schedRepo = mock(ScheduleRepository.class);
    SlotRepository slotRepo = mock(SlotRepository.class);
    SlotBlockService blockSvc = mock(SlotBlockService.class);
    LeaveRequestService svc =
        new LeaveRequestService(leaveRepo, schedRepo, slotRepo, blockSvc, CLOCK);

    UUID docId = UUID.randomUUID();
    UUID schedId = UUID.randomUUID();
    Schedule fhirSched = new Schedule();
    fhirSched.setActive(true);
    fhirSched.addActor(new Reference("Practitioner/" + docId).setDisplay("BS. Le Minh Quan"));
    ScheduleRecord sched =
        new ScheduleRecord(
            schedId,
            1,
            FIXED_NOW,
            true,
            docId,
            "cardiology",
            LocalDate.of(2026, 12, 20),
            LocalDate.of(2027, 1, 20),
            FhirJson.serialize(fhirSched));
    when(schedRepo.findById(schedId)).thenReturn(Optional.of(sched));

    // Same-day request (2026-12-20 in VN time) -> 422 outside-booking-window
    assertThatThrownBy(
            () -> svc.submit(schedId, "2026-12-20", "2026-12-20", "morning", "Same day", "doc-sub"))
        .isInstanceOf(ShpException.class)
        .extracting(e -> ((ShpException) e).info().code())
        .isEqualTo("outside-booking-window");

    // Tomorrow request (2026-12-21) morning -> succeeds
    LocalDate tomorrow = LocalDate.of(2026, 12, 21);
    UUID freeMorningId = UUID.randomUUID();
    UUID busyMorningId = UUID.randomUUID();
    UUID freeAfternoonId = UUID.randomUUID();
    SlotRecord freeMorning =
        makeSlot(
            freeMorningId,
            schedId,
            docId,
            "free",
            ZonedDateTime.of(tomorrow, LocalTime.of(8, 30), VN_ZONE).toInstant(),
            null);
    SlotRecord busyMorning =
        makeSlot(
            busyMorningId,
            schedId,
            docId,
            "busy",
            ZonedDateTime.of(tomorrow, LocalTime.of(9, 0), VN_ZONE).toInstant(),
            null);
    SlotRecord freeAfternoon =
        makeSlot(
            freeAfternoonId,
            schedId,
            docId,
            "free",
            ZonedDateTime.of(tomorrow, LocalTime.of(14, 0), VN_ZONE).toInstant(),
            null);

    when(leaveRepo.hasOverlappingPending(docId, tomorrow, tomorrow, "morning")).thenReturn(false);
    when(leaveRepo.insert(any())).thenAnswer(inv -> inv.getArgument(0));
    when(slotRepo.findByScheduleAndRange(eq(schedId), any(), any()))
        .thenReturn(List.of(freeMorning, busyMorning, freeAfternoon));

    var created =
        svc.submit(schedId, "2026-12-21", "2026-12-21", "morning", "Cardiology summit", "doc-sub");
    assertThat(created.record().status()).isEqualTo("pending");
    assertThat(created.freeSlotsCount()).isEqualTo(1);
    assertThat(created.bookedConflictCount()).isEqualTo(1);

    // Rejecting without note -> 400 validation-failed
    UUID leaveId = created.record().id();
    when(leaveRepo.findById(leaveId)).thenReturn(Optional.of(created.record()));
    assertThatThrownBy(() -> svc.review(leaveId, "rejected", "  ", "nurse-sub", "nurse"))
        .isInstanceOf(ShpException.class)
        .extracting(e -> ((ShpException) e).info().code())
        .isEqualTo("validation-failed");

    // Approving -> blocks only freeMorning (not busyMorning, not freeAfternoon)
    when(slotRepo.hasActiveAppointment(freeMorningId)).thenReturn(false);
    when(leaveRepo.completeReview(
            eq(leaveId),
            eq(1),
            eq("approved"),
            eq("admin-sub"),
            eq("admin"),
            any(),
            eq("Approved"),
            eq(1)))
        .thenReturn(
            Optional.of(
                new LeaveRequestRecord(
                    leaveId,
                    2,
                    schedId,
                    docId,
                    "BS. Le Minh Quan",
                    "cardiology",
                    tomorrow,
                    tomorrow,
                    "morning",
                    "Cardiology summit",
                    "approved",
                    "doc-sub",
                    FIXED_NOW,
                    "admin-sub",
                    "admin",
                    FIXED_NOW,
                    "Approved",
                    1)));

    var approved = svc.review(leaveId, "approved", "Approved", "admin-sub", "admin");
    assertThat(approved.record().status()).isEqualTo("approved");
    assertThat(approved.record().blockedSlotsCount()).isEqualTo(1);
    verify(blockSvc)
        .block(eq(freeMorningId), eq(1L), eq("Nghỉ phép đã duyệt: Cardiology summit"), eq(false));
    verify(blockSvc, never()).block(eq(busyMorningId), anyLong(), anyString(), anyBoolean());
    verify(blockSvc, never()).block(eq(freeAfternoonId), anyLong(), anyString(), anyBoolean());
  }

  private static SlotRecord makeSlot(
      UUID id, UUID schedId, UUID docId, String status, Instant start, String comment) {
    Slot fhir = new Slot();
    fhir.setId("Slot/" + id);
    fhir.getMeta().setVersionId("1").setLastUpdated(Date.from(FIXED_NOW));
    fhir.setSchedule(new Reference("Schedule/" + schedId));
    fhir.setStatus("busy".equals(status) ? Slot.SlotStatus.BUSY : Slot.SlotStatus.FREE);
    fhir.setStart(Date.from(start));
    fhir.setEnd(Date.from(start.plus(15, ChronoUnit.MINUTES)));
    if (comment != null) {
      fhir.setComment(comment);
    }
    return new SlotRecord(
        id,
        1,
        FIXED_NOW,
        schedId,
        docId,
        "cardiology",
        status,
        start,
        start.plus(15, ChronoUnit.MINUTES),
        FhirJson.serialize(fhir));
  }
}
