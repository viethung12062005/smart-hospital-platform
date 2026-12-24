package org.shp.scheduling.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.hl7.fhir.r4.model.Reference;
import org.hl7.fhir.r4.model.Schedule;
import org.hl7.fhir.r4.model.Slot;
import org.junit.jupiter.api.Test;
import org.shp.authz.LinkedProfile;
import org.shp.authz.Principal;
import org.shp.data.postgres.PostgresOutbox;
import org.shp.events.audit.InMemoryAuditSink;
import org.shp.fhir.FhirJson;
import org.shp.scheduling.api.AppointmentFactsResolver;
import org.shp.scheduling.api.BookingFactsResolver;
import org.shp.scheduling.api.CancelFactsResolver;
import org.shp.scheduling.domain.AppointmentFhir;
import org.shp.scheduling.domain.AppointmentRecord;
import org.shp.scheduling.domain.AppointmentSearchCriteria.AppointmentRow;
import org.shp.scheduling.domain.LeaveRequestRecord;
import org.shp.scheduling.domain.ScheduleRecord;
import org.shp.scheduling.domain.SlotRecord;
import org.shp.scheduling.infra.AppointmentRepository;
import org.shp.scheduling.infra.AppointmentSearchRepository;
import org.shp.scheduling.infra.LeaveRequestRepository;
import org.shp.scheduling.infra.ScheduleRepository;
import org.shp.scheduling.infra.SlotRepository;
import org.shp.web.auth.IdentityInterceptor;
import org.shp.web.auth.IdentityLink;
import org.shp.web.auth.IdentityResolver;
import org.shp.web.errors.ShpException;
import org.springframework.mock.web.MockHttpServletRequest;

class SchedulingFreshnessAndWindowUnitTest {

  private static final ZoneId VN_ZONE = ZoneId.of("Asia/Ho_Chi_Minh");

  @Test
  void checkInForceAllowsSameVietnamDayAndRejectsOtherDaysOrNonBooked() {
    AppointmentRepository repo = mock(AppointmentRepository.class);
    PostgresOutbox outbox = mock(PostgresOutbox.class);
    // 2026-12-21 09:00 +07:00 = 2026-12-21T02:00:00Z
    Instant now = ZonedDateTime.of(2026, 12, 21, 9, 0, 0, 0, VN_ZONE).toInstant();
    CheckInService svc = new CheckInService(repo, outbox, Clock.fixed(now, VN_ZONE), true);

    UUID sameDayId = UUID.randomUUID();
    Instant sameDayAfternoon = ZonedDateTime.of(2026, 12, 21, 16, 30, 0, 0, VN_ZONE).toInstant();
    AppointmentRecord draft =
        new AppointmentRecord(
            sameDayId,
            1,
            now.minus(1, ChronoUnit.DAYS),
            "booked",
            UUID.randomUUID(),
            UUID.randomUUID(),
            UUID.randomUUID(),
            "cardiology",
            sameDayAfternoon,
            sameDayAfternoon.plusSeconds(900),
            "web",
            "pat",
            "{}");
    AppointmentRecord booked = draft.withContent(AppointmentFhir.booked(draft, null));
    when(repo.findById(sameDayId)).thenReturn(Optional.of(booked));
    when(repo.checkIn(eq(booked), eq("nurse-1"), eq(now), any()))
        .thenAnswer(inv -> Optional.of(booked.withContent(inv.getArgument(3))));

    // Default force=false rejects >60m early
    assertThatThrownBy(() -> svc.checkIn(sameDayId, 1, "nurse-1", false))
        .isInstanceOf(ShpException.class)
        .extracting(e -> ((ShpException) e).info().code())
        .isEqualTo("checkin-out-of-window");

    // force=true succeeds on the same Vietnam calendar day
    AppointmentRecord checkedIn = svc.checkIn(sameDayId, 1, "nurse-1", true);
    assertThat(checkedIn).isNotNull();
    verify(outbox).add(any(), eq(true));

    // Tomorrow in VN time (2026-12-22 00:05 +07:00) is still rejected even with force=true
    UUID nextDayId = UUID.randomUUID();
    Instant nextDayStart = ZonedDateTime.of(2026, 12, 22, 0, 5, 0, 0, VN_ZONE).toInstant();
    AppointmentRecord nextDayDraft =
        new AppointmentRecord(
            nextDayId,
            1,
            now,
            "booked",
            UUID.randomUUID(),
            UUID.randomUUID(),
            UUID.randomUUID(),
            "cardiology",
            nextDayStart,
            nextDayStart.plusSeconds(900),
            "web",
            "pat",
            "{}");
    when(repo.findById(nextDayId))
        .thenReturn(
            Optional.of(nextDayDraft.withContent(AppointmentFhir.booked(nextDayDraft, null))));

    assertThatThrownBy(() -> svc.checkIn(nextDayId, 1, "nurse-1", true))
        .isInstanceOf(ShpException.class)
        .extracting(e -> ((ShpException) e).info().code())
        .isEqualTo("checkin-out-of-window");
  }

  @Test
  void eveningLeaveShiftBlocksOnlySlotsFrom1700OnwardInVietnamTime() {
    LeaveRequestRepository leaveRepo = mock(LeaveRequestRepository.class);
    ScheduleRepository schedRepo = mock(ScheduleRepository.class);
    SlotRepository slotRepo = mock(SlotRepository.class);
    SlotBlockService blockSvc = mock(SlotBlockService.class);
    Instant now = ZonedDateTime.of(2026, 12, 20, 10, 0, 0, 0, VN_ZONE).toInstant();
    LeaveRequestService svc =
        new LeaveRequestService(
            leaveRepo, schedRepo, slotRepo, blockSvc, Clock.fixed(now, VN_ZONE));

    UUID docId = UUID.randomUUID();
    UUID schedId = UUID.randomUUID();
    Schedule fhirSched = new Schedule();
    fhirSched.setActive(true);
    fhirSched.addActor(new Reference("Practitioner/" + docId).setDisplay("BS. Evening"));
    when(schedRepo.findById(schedId))
        .thenReturn(
            Optional.of(
                new ScheduleRecord(
                    schedId,
                    1,
                    now,
                    true,
                    docId,
                    "cardiology",
                    LocalDate.of(2026, 12, 20),
                    LocalDate.of(2027, 1, 20),
                    FhirJson.serialize(fhirSched))));

    LocalDate day = LocalDate.of(2026, 12, 22);
    SlotRecord afternoon =
        slot(schedId, docId, now, ZonedDateTime.of(day, LocalTime.of(16, 30), VN_ZONE).toInstant());
    SlotRecord evening =
        slot(schedId, docId, now, ZonedDateTime.of(day, LocalTime.of(17, 0), VN_ZONE).toInstant());
    when(leaveRepo.hasOverlappingPending(docId, day, day, "evening")).thenReturn(false);
    when(leaveRepo.insert(any())).thenAnswer(inv -> inv.getArgument(0));
    when(slotRepo.findByScheduleAndRange(eq(schedId), any(), any()))
        .thenReturn(List.of(afternoon, evening));

    var submitted =
        svc.submit(schedId, "2026-12-22", "2026-12-22", "evening", "Evening duty", "doc");
    assertThat(submitted.record().shift()).isEqualTo("evening");
    assertThat(submitted.freeSlotsCount()).isEqualTo(1);

    UUID leaveId = submitted.record().id();
    when(leaveRepo.findById(leaveId)).thenReturn(Optional.of(submitted.record()));
    when(slotRepo.hasActiveAppointment(evening.id())).thenReturn(false);
    when(leaveRepo.completeReview(
            eq(leaveId), eq(1), eq("approved"), eq("nurse"), eq("nurse"), any(), any(), eq(1)))
        .thenReturn(
            Optional.of(
                new LeaveRequestRecord(
                    leaveId,
                    2,
                    schedId,
                    docId,
                    "BS. Evening",
                    "cardiology",
                    day,
                    day,
                    "evening",
                    "Evening duty",
                    "approved",
                    "doc",
                    now,
                    "nurse",
                    "nurse",
                    now,
                    null,
                    1)));

    svc.review(leaveId, "approved", null, "nurse", "nurse");
    verify(blockSvc).block(eq(evening.id()), eq(1L), any(), eq(false));
    verify(blockSvc, never()).block(eq(afternoon.id()), eq(1L), any(), eq(false));
  }

  @Test
  void bookingWindowEndIncludesEntireThirtiethCalendarDayInVietnamTime() {
    // Now = 2026-12-21 09:30 +07:00
    Instant now = ZonedDateTime.of(2026, 12, 21, 9, 30, 0, 0, VN_ZONE).toInstant();
    Instant windowEnd = BookingService.bookingWindowEnd(now);
    Instant lateOnDay30 = ZonedDateTime.of(2027, 1, 20, 23, 45, 0, 0, VN_ZONE).toInstant();
    Instant startOfDay31 = ZonedDateTime.of(2027, 1, 21, 0, 0, 0, 0, VN_ZONE).toInstant();

    assertThat(lateOnDay30).isBefore(windowEnd);
    assertThat(startOfDay31).isEqualTo(windowEnd);
  }

  @Test
  void factsResolversRefreshCachedIdentityWhenPatientAddsNewLinkedProfile() {
    Instant now = Instant.parse("2026-12-21T03:00:00Z");
    Clock clock = Clock.fixed(now, VN_ZONE);
    Map<String, IdentityLink> store = new HashMap<>();
    UUID parentId = UUID.randomUUID();
    UUID childId = UUID.randomUUID();
    UUID slotId = UUID.randomUUID();
    UUID apptId = UUID.randomUUID();

    store.put("guardian-sub", new IdentityLink("Patient", parentId.toString(), false));
    IdentityResolver resolver =
        new IdentityResolver(sub -> Optional.ofNullable(store.get(sub)), clock);
    // Prime 60-second cache without childId
    assertThat(resolver.resolve("guardian-sub").orElseThrow().linkedProfiles()).isEmpty();

    // Guardian adds childId in clinical while scheduling still has the 60s cached entry
    store.put(
        "guardian-sub",
        new IdentityLink(
            "Patient",
            parentId.toString(),
            false,
            List.of(new LinkedProfile(childId.toString(), "guardian", "full", null))));

    Principal stalePrincipal =
        new Principal("guardian-sub", Set.of("patient"), parentId.toString(), List.of());

    // 1) BookingFactsResolver refreshes principal and resolves linked profile context
    MockHttpServletRequest bookReq = new MockHttpServletRequest("POST", "/fhir/Appointment/$book");
    bookReq.setContent(
        ("{\"resourceType\":\"Parameters\",\"parameter\":["
                + "{\"name\":\"slot\",\"valueReference\":{\"reference\":\"Slot/"
                + slotId
                + "\"}},"
                + "{\"name\":\"patient\",\"valueReference\":{\"reference\":\"Patient/"
                + childId
                + "\"}}]}")
            .getBytes(StandardCharsets.UTF_8));
    bookReq.setAttribute("shp.principal", stalePrincipal);

    var bookCtx =
        new BookingFactsResolver(clock, resolver).resolve(bookReq, Map.of(), stalePrincipal);
    assertThat(bookCtx.linkedProfile()).isTrue();
    assertThat(bookCtx.patientId()).isEqualTo(childId.toString());
    assertThat(IdentityInterceptor.principal(bookReq).linkedProfiles()).hasSize(1);

    // 2) AppointmentFactsResolver & CancelFactsResolver also refresh when cached entry was stale
    store.put("guardian-sub-2", new IdentityLink("Patient", parentId.toString(), false));
    resolver.resolve("guardian-sub-2");
    store.put(
        "guardian-sub-2",
        new IdentityLink(
            "Patient",
            parentId.toString(),
            false,
            List.of(new LinkedProfile(childId.toString(), "guardian", "booking", null))));
    Principal stale2 =
        new Principal("guardian-sub-2", Set.of("patient"), parentId.toString(), List.of());

    AppointmentSearchRepository searchRepo = mock(AppointmentSearchRepository.class);
    when(searchRepo.findById(apptId))
        .thenReturn(
            Optional.of(
                new AppointmentRow(
                    apptId,
                    1,
                    now,
                    "booked",
                    slotId,
                    childId,
                    UUID.randomUUID(),
                    "cardiology",
                    now.plus(5, ChronoUnit.HOURS),
                    now.plus(5, ChronoUnit.HOURS).plusSeconds(900),
                    "{}")));

    MockHttpServletRequest readReq =
        new MockHttpServletRequest("GET", "/fhir/Appointment/" + apptId);
    readReq.setAttribute("shp.principal", stale2);
    var readResolver =
        new AppointmentFactsResolver()
            .appointmentReadFacts(searchRepo, new InMemoryAuditSink(), clock, resolver);
    var readCtx = readResolver.resolve(readReq, Map.of("id", apptId.toString()), stale2);
    assertThat(readCtx.linkedProfile()).isTrue();

    store.put("guardian-sub-3", new IdentityLink("Patient", parentId.toString(), false));
    resolver.resolve("guardian-sub-3");
    store.put(
        "guardian-sub-3",
        new IdentityLink(
            "Patient",
            parentId.toString(),
            false,
            List.of(new LinkedProfile(childId.toString(), "guardian", "booking", null))));
    Principal stale3 =
        new Principal("guardian-sub-3", Set.of("patient"), parentId.toString(), List.of());
    MockHttpServletRequest cancelReq =
        new MockHttpServletRequest("POST", "/fhir/Appointment/" + apptId + "/$cancel");
    cancelReq.setAttribute("shp.principal", stale3);
    var cancelResolver =
        new CancelFactsResolver().appointmentCancelFacts(searchRepo, clock, resolver);
    var cancelCtx = cancelResolver.resolve(cancelReq, Map.of("id", apptId.toString()), stale3);
    assertThat(cancelCtx.linkedProfile()).isTrue();
  }

  private static SlotRecord slot(UUID schedId, UUID docId, Instant now, Instant start) {
    UUID id = UUID.randomUUID();
    Slot fhir = new Slot();
    fhir.setId("Slot/" + id);
    fhir.getMeta().setVersionId("1").setLastUpdated(Date.from(now));
    fhir.setSchedule(new Reference("Schedule/" + schedId));
    fhir.setStatus(Slot.SlotStatus.FREE);
    fhir.setStart(Date.from(start));
    fhir.setEnd(Date.from(start.plusSeconds(900)));
    return new SlotRecord(
        id,
        1,
        now,
        schedId,
        docId,
        "cardiology",
        "free",
        start,
        start.plusSeconds(900),
        FhirJson.serialize(fhir));
  }
}
