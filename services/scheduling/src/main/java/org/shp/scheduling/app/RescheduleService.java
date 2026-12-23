package org.shp.scheduling.app;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.shp.data.postgres.IdempotencyClaim;
import org.shp.data.postgres.PostgresIdempotency;
import org.shp.data.postgres.PostgresOutbox;
import org.shp.events.CloudEvent;
import org.shp.events.CloudEvents;
import org.shp.scheduling.domain.AppointmentFhir;
import org.shp.scheduling.domain.AppointmentRecord;
import org.shp.scheduling.domain.RescheduleCommand;
import org.shp.scheduling.domain.SlotAvailabilityChangedEvent;
import org.shp.scheduling.domain.SlotUnavailableException;
import org.shp.scheduling.infra.AppointmentRepository;
import org.shp.scheduling.infra.SlotRepository;
import org.shp.scheduling.infra.SlotRepository.SlotFacts;
import org.shp.web.errors.ShpException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * S15 {@code $reschedule} in one transaction (02-db-scheduling §3.1, 08 §4): claim the
 * Idempotency-Key, lock the patient and check BR-03 excluding the old appointment, lock and verify
 * the old appointment (version, status, BR-02), claim the new slot (BR-04), cancel the old
 * appointment ({@code cancelReason = rescheduled}), release the old slot if future, insert the new
 * appointment with {@code rescheduled_from}, and emit {@code appointment-rescheduled.v1}. Any
 * failure rolls everything back so the old appointment remains unchanged.
 */
@Service
public class RescheduleService {
  static final String EVENT_TYPE = "shp.scheduling.appointment-rescheduled.v1";
  static final String CANCEL_REASON_RESCHEDULED = "rescheduled";
  static final Duration CANCEL_WINDOW = Duration.ofHours(2);

  private final PostgresIdempotency idempotency;
  private final BookingGuard guard;
  private final SlotRepository slots;
  private final AppointmentRepository appointments;
  private final PostgresOutbox outbox;
  private final Clock clock;
  private final boolean validateEvents;
  private final ApplicationEventPublisher events;

  public RescheduleService(
      PostgresIdempotency idempotency,
      BookingGuard guard,
      SlotRepository slots,
      AppointmentRepository appointments,
      PostgresOutbox outbox,
      Clock clock,
      @Value("${shp.events.validate-schema:false}") boolean validateEvents,
      ApplicationEventPublisher events) {
    this.idempotency = Objects.requireNonNull(idempotency, "idempotency must not be null");
    this.guard = Objects.requireNonNull(guard, "guard must not be null");
    this.slots = Objects.requireNonNull(slots, "slots must not be null");
    this.appointments = Objects.requireNonNull(appointments, "appointments must not be null");
    this.outbox = Objects.requireNonNull(outbox, "outbox must not be null");
    this.clock = Objects.requireNonNull(clock, "clock must not be null");
    this.validateEvents = validateEvents;
    this.events = Objects.requireNonNull(events, "events must not be null");
  }

  /** The new appointment and whether this was a replay of an earlier request. */
  public record Result(AppointmentRecord appointment, boolean replayed) {}

  /**
   * @throws ShpException {@code not-found} (404), {@code version-conflict} (412), {@code
   *     invalid-state-transition} (409), {@code cancellation-too-late} / {@code
   *     max-future-appointments} / {@code outside-booking-window} / {@code idempotency-key-reused}
   *     (422)
   * @throws SlotUnavailableException 409 {@code slot-unavailable}
   */
  @Transactional
  public Result reschedule(RescheduleCommand cmd) {
    IdempotencyClaim claim =
        idempotency.claim(
            cmd.subject(),
            cmd.idempotencyKey(),
            "Appointment/$reschedule/" + cmd.oldAppointmentId(),
            cmd.requestHash());
    if (claim.replay()) {
      AppointmentRecord first =
          appointments
              .findOriginalBooking(claim.resourceId())
              .orElseThrow(
                  () -> new IllegalStateException("idempotency claim without an appointment"));
      return new Result(first, true);
    }

    AppointmentRecord initial =
        appointments
            .findById(cmd.oldAppointmentId())
            .orElseThrow(() -> new ShpException("not-found"));
    guard.checkRescheduleLimit(initial.patientId(), initial.id());

    AppointmentRecord old =
        appointments
            .findByIdForUpdate(cmd.oldAppointmentId())
            .orElseThrow(() -> new ShpException("not-found"));
    if (old.versionId() != cmd.expectedVersion()) {
      throw new ShpException("version-conflict");
    }
    if (!"booked".equals(old.status())) {
      throw new ShpException("invalid-state-transition");
    }

    Instant now = clock.instant();
    if (!cmd.staff() && Duration.between(now, old.start()).compareTo(CANCEL_WINDOW) < 0) {
      throw new ShpException("cancellation-too-late");
    }

    Instant windowEnd = BookingService.bookingWindowEnd(now);
    SlotFacts newSlot =
        slots
            .claimFree(cmd.newSlotId(), now, windowEnd)
            .orElseThrow(() -> whyNotClaimed(cmd.newSlotId(), windowEnd));

    String cancelledContent =
        AppointmentFhir.cancelled(
            old.content(), old.versionId() + 1, now, CANCEL_REASON_RESCHEDULED);
    appointments
        .cancel(
            old, List.of("booked"), CANCEL_REASON_RESCHEDULED, cmd.subject(), now, cancelledContent)
        .orElseThrow(() -> new ShpException("version-conflict"));

    boolean oldSlotReleased = slots.releaseIfFuture(old.slotId(), now);

    String channel = cmd.staff() ? "staff" : ("chatbot".equals(old.channel()) ? "chatbot" : "web");
    AppointmentRecord draft =
        new AppointmentRecord(
            claim.resourceId(),
            1,
            now,
            "booked",
            newSlot.id(),
            old.patientId(),
            newSlot.practitionerId(),
            newSlot.specialty(),
            newSlot.start(),
            newSlot.end(),
            channel,
            cmd.subject(),
            "{}");
    AppointmentRecord booked =
        draft.withContent(AppointmentFhir.rescheduled(draft, old, cmd.comment()));
    String storedContent;
    try {
      storedContent = appointments.insertWithHistory(booked, old.id());
    } catch (DuplicateKeyException e) {
      throw new SlotUnavailableException(
          newSlot.id(), newSlot.practitionerId(), newSlot.specialty());
    }

    outbox.add(rescheduledEvent(old, booked), validateEvents);

    SlotAvailabilityChangedEvent newSlotEvent =
        SlotAvailabilityChangedEvent.forSlot(
            newSlot.practitionerId(), newSlot.specialty(), null, newSlot.start());
    events.publishEvent(newSlotEvent);
    if (oldSlotReleased) {
      SlotAvailabilityChangedEvent oldSlotEvent =
          SlotAvailabilityChangedEvent.forSlot(
              old.practitionerId(), old.specialty(), null, old.start());
      if (!oldSlotEvent.equals(newSlotEvent)) {
        events.publishEvent(oldSlotEvent);
      }
    }
    return new Result(booked.withContent(storedContent), false);
  }

  private ShpException whyNotClaimed(UUID slotId, Instant windowEnd) {
    return slots
        .find(slotId)
        .<ShpException>map(s ->
            !s.start().isBefore(windowEnd)
                ? new ShpException("outside-booking-window")
                : new SlotUnavailableException(s.id(), s.practitionerId(), s.specialty()))
        .orElseGet(() -> new ShpException("not-found"));
  }

  private CloudEvent rescheduledEvent(AppointmentRecord old, AppointmentRecord booked) {
    Map<String, Object> data = new LinkedHashMap<>();
    data.put("oldAppointmentId", old.id().toString());
    data.put("newAppointmentId", booked.id().toString());
    data.put("version", booked.versionId());
    data.put("patientId", booked.patientId().toString());
    data.put("practitionerId", booked.practitionerId().toString());
    data.put("oldStart", old.start().toString());
    data.put("newStart", booked.start().toString());
    data.put("newEnd", booked.end().toString());
    data.put("specialty", booked.specialty());
    return CloudEvents.create(
        "scheduling", EVENT_TYPE, "Appointment/" + booked.id(), data, clock, null);
  }
}
