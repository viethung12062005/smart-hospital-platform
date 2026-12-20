package org.shp.scheduling.api;

import jakarta.servlet.http.HttpServletRequest;
import java.net.URI;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.shp.authz.Principal;
import org.shp.scheduling.app.LeaveRequestService;
import org.shp.scheduling.app.LeaveRequestService.LeaveRequestView;
import org.shp.scheduling.domain.LeaveRequestRecord;
import org.shp.web.auth.IdentityInterceptor;
import org.shp.web.authz.RequireShpAuthz;
import org.shp.web.errors.ShpException;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Application API controller for doctor leave requests and staff approval (S19–S22). */
@RestController
public class LeaveRequestController {

  private final LeaveRequestService service;

  public LeaveRequestController(LeaveRequestService service) {
    this.service = Objects.requireNonNull(service, "service must not be null");
  }

  public record SubmitLeaveRequest(String fromDate, String toDate, String shift, String reason) {}

  public record ReviewLeaveRequest(String decision, String note) {}

  public record LeaveRequestItemResponse(
      String id,
      int versionId,
      String scheduleId,
      String practitionerId,
      String practitionerDisplay,
      String specialty,
      String fromDate,
      String toDate,
      String shift,
      String reason,
      String status,
      String requestedBy,
      String createdAt,
      String reviewedBy,
      String reviewedByRole,
      String reviewedAt,
      String reviewNote,
      int blockedSlotsCount,
      int freeSlotsCount,
      int bookedConflictCount) {

    static LeaveRequestItemResponse from(LeaveRequestView view) {
      LeaveRequestRecord r = view.record();
      return new LeaveRequestItemResponse(
          r.id().toString(),
          r.versionId(),
          r.scheduleId().toString(),
          r.practitionerId().toString(),
          r.practitionerDisplay(),
          r.specialty(),
          r.fromDate().toString(),
          r.toDate().toString(),
          r.shift(),
          r.reason(),
          r.status(),
          r.requestedBy(),
          r.createdAt().toString(),
          r.reviewedBy(),
          r.reviewedByRole(),
          r.reviewedAt() != null ? r.reviewedAt().toString() : null,
          r.reviewNote(),
          r.blockedSlotsCount(),
          view.freeSlotsCount(),
          view.bookedConflictCount());
    }
  }

  public record LeaveRequestListResponse(List<LeaveRequestItemResponse> items) {}

  /**
   * S19: {@code GET /api/v1/scheduling/leave-requests} — List doctor leave requests. Doctor-only
   * callers are restricted to their own {@code practitionerId}.
   */
  @GetMapping(
      value = "/api/v1/scheduling/leave-requests",
      produces = MediaType.APPLICATION_JSON_VALUE)
  @RequireShpAuthz(resource = "Schedule", action = "search")
  public ResponseEntity<LeaveRequestListResponse> listLeaveRequests(
      @RequestParam(required = false) String status,
      @RequestParam(required = false) String practitionerId,
      HttpServletRequest request) {
    Principal principal = IdentityInterceptor.principal(request);
    UUID targetPractitioner = null;
    if (practitionerId != null && !practitionerId.isBlank()) {
      String cleaned =
          practitionerId.startsWith("Practitioner/")
              ? practitionerId.substring("Practitioner/".length())
              : practitionerId;
      targetPractitioner = parseUuidOrValidationFailed(cleaned);
    }

    if (isDoctorOnly(principal)) {
      String ownId = principal.fhirUserId();
      if (ownId == null || ownId.isBlank()) {
        throw new ShpException("forbidden");
      }
      UUID selfUuid = parseUuidOrValidationFailed(ownId);
      if (targetPractitioner != null && !targetPractitioner.equals(selfUuid)) {
        throw new ShpException("forbidden");
      }
      targetPractitioner = selfUuid;
    }

    List<LeaveRequestItemResponse> items =
        service.list(status, targetPractitioner).stream()
            .map(LeaveRequestItemResponse::from)
            .toList();
    return ResponseEntity.ok(new LeaveRequestListResponse(items));
  }

  /**
   * S20: {@code POST /api/v1/scheduling/schedules/{id}/leave-requests} — Submit a leave request for
   * coordinator/admin approval.
   */
  @PostMapping(
      value = "/api/v1/scheduling/schedules/{id}/leave-requests",
      consumes = MediaType.APPLICATION_JSON_VALUE,
      produces = MediaType.APPLICATION_JSON_VALUE)
  @RequireShpAuthz(resource = "Slot", action = "block", context = "scheduleFacts")
  public ResponseEntity<LeaveRequestItemResponse> submitLeaveRequest(
      @PathVariable String id,
      @RequestBody(required = false) SubmitLeaveRequest body,
      HttpServletRequest request) {
    UUID scheduleId = parseUuidOrNotFound(id);
    if (body == null) {
      throw new ShpException("validation-failed");
    }
    Principal principal = IdentityInterceptor.principal(request);
    LeaveRequestView created =
        service.submit(
            scheduleId,
            body.fromDate(),
            body.toDate(),
            body.shift(),
            body.reason(),
            principal.subject());
    LeaveRequestItemResponse resp = LeaveRequestItemResponse.from(created);
    return ResponseEntity.created(URI.create("/api/v1/scheduling/leave-requests/" + resp.id()))
        .body(resp);
  }

  /** S21: {@code POST /api/v1/scheduling/leave-requests/{id}/cancel} — Cancel a pending request. */
  @PostMapping(
      value = "/api/v1/scheduling/leave-requests/{id}/cancel",
      produces = MediaType.APPLICATION_JSON_VALUE)
  @RequireShpAuthz(resource = "Slot", action = "block", context = "leaveRequestFacts")
  public ResponseEntity<LeaveRequestItemResponse> cancelLeaveRequest(@PathVariable String id) {
    UUID leaveId = parseUuidOrNotFound(id);
    LeaveRequestView cancelled = service.cancel(leaveId);
    return ResponseEntity.ok(LeaveRequestItemResponse.from(cancelled));
  }

  /**
   * S22: {@code POST /api/v1/scheduling/leave-requests/{id}/review} — Approve or reject a pending
   * leave request (Nurse or Admin only; doctors cannot self-approve).
   */
  @PostMapping(
      value = "/api/v1/scheduling/leave-requests/{id}/review",
      consumes = MediaType.APPLICATION_JSON_VALUE,
      produces = MediaType.APPLICATION_JSON_VALUE)
  @RequireShpAuthz(resource = "Schedule", action = "update")
  public ResponseEntity<LeaveRequestItemResponse> reviewLeaveRequest(
      @PathVariable String id,
      @RequestBody(required = false) ReviewLeaveRequest body,
      HttpServletRequest request) {
    UUID leaveId = parseUuidOrNotFound(id);
    if (body == null) {
      throw new ShpException("validation-failed");
    }
    Principal principal = IdentityInterceptor.principal(request);
    String reviewerRole = principal.roles().contains("admin") ? "admin" : "nurse";
    LeaveRequestView reviewed =
        service.review(leaveId, body.decision(), body.note(), principal.subject(), reviewerRole);
    return ResponseEntity.ok(LeaveRequestItemResponse.from(reviewed));
  }

  private static boolean isDoctorOnly(Principal principal) {
    var roles = principal.roles();
    return roles.contains("doctor") && !roles.contains("nurse") && !roles.contains("admin");
  }

  private static UUID parseUuidOrNotFound(String raw) {
    try {
      return UUID.fromString(raw);
    } catch (IllegalArgumentException e) {
      throw new ShpException("not-found");
    }
  }

  private static UUID parseUuidOrValidationFailed(String raw) {
    try {
      return UUID.fromString(raw);
    } catch (IllegalArgumentException e) {
      throw new ShpException("validation-failed");
    }
  }
}
