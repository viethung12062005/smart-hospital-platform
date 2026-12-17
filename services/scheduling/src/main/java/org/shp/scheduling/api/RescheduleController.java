package org.shp.scheduling.api;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.URI;
import java.time.Clock;
import java.util.Objects;
import java.util.UUID;
import org.shp.authz.Principal;
import org.shp.fhir.FhirJson;
import org.shp.scheduling.app.RescheduleService;
import org.shp.scheduling.domain.RescheduleCommand;
import org.shp.scheduling.domain.SlotUnavailableException;
import org.shp.scheduling.infra.SuggestedSlotRepository;
import org.shp.web.auth.IdentityInterceptor;
import org.shp.web.authz.RequireShpAuthz;
import org.shp.web.errors.ShpException;
import org.shp.web.precondition.ETags;
import org.shp.web.precondition.PreconditionInterceptor;
import org.shp.web.precondition.RequireIdempotencyKey;
import org.shp.web.precondition.RequireIfMatch;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * S15 {@code POST /fhir/Appointment/{id}/$reschedule}: atomically book a new slot and cancel the
 * old appointment in one transaction.
 */
@RestController
public class RescheduleController {
  private static final MediaType FHIR_MEDIA_TYPE = MediaType.parseMediaType(FhirJson.MEDIA_TYPE);

  private final RescheduleService service;
  private final SuggestedSlotRepository suggestions;
  private final Clock clock;

  public RescheduleController(
      RescheduleService service, SuggestedSlotRepository suggestions, Clock clock) {
    this.service = Objects.requireNonNull(service, "service must not be null");
    this.suggestions = Objects.requireNonNull(suggestions, "suggestions must not be null");
    this.clock = Objects.requireNonNull(clock, "clock must not be null");
  }

  /**
   * 201 with the new Appointment, or 200 on an idempotent replay. A patient reschedules their own
   * (or a linked profile's) appointment at least 2 hours before it starts (BR-02); a nurse may
   * always reschedule.
   */
  @PostMapping(
      value = "/fhir/Appointment/{id}/$reschedule",
      consumes = {FhirJson.MEDIA_TYPE, MediaType.APPLICATION_JSON_VALUE},
      produces = {FhirJson.MEDIA_TYPE, MediaType.APPLICATION_JSON_VALUE})
  @RequireIdempotencyKey
  @RequireIfMatch
  @RequireShpAuthz(
      resource = "Appointment",
      action = "reschedule",
      context = "appointmentCancelFacts")
  public ResponseEntity<String> reschedule(@PathVariable String id, HttpServletRequest request) {
    Principal principal = IdentityInterceptor.principal(request);
    RescheduleRequest body = RescheduleRequest.from(request);
    UUID oldId;
    try {
      oldId = UUID.fromString(id);
    } catch (IllegalArgumentException e) {
      throw new ShpException("not-found");
    }
    var result =
        service.reschedule(
            new RescheduleCommand(
                principal.subject(),
                PreconditionInterceptor.idempotencyKey(request),
                body.hash(),
                oldId,
                PreconditionInterceptor.expectedVersion(request),
                body.slotId(),
                body.comment(),
                principal.roles().contains("nurse")));
    var a = result.appointment();
    String location = "/fhir/Appointment/" + a.id() + "/_history/" + a.versionId();
    return ResponseEntity.status(result.replayed() ? HttpStatus.OK : HttpStatus.CREATED)
        .contentType(FHIR_MEDIA_TYPE)
        .header(HttpHeaders.ETAG, ETags.format(a.versionId()))
        .location(URI.create(location))
        .body(a.content());
  }

  /**
   * 409 {@code slot-unavailable} as an OperationOutcome carrying the 3 nearest free slots when the
   * target slot is already booked, blocked, or in the past.
   */
  @ExceptionHandler(SlotUnavailableException.class)
  void slotUnavailable(SlotUnavailableException ex, HttpServletRequest req, HttpServletResponse res)
      throws IOException {
    SlotUnavailableResponder.write(ex, suggestions, clock, req, res);
  }
}
