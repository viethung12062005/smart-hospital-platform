package org.shp.audit.api;

import jakarta.servlet.http.HttpServletRequest;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.shp.audit.app.BreakGlassReviewService;
import org.shp.audit.domain.BreakGlassReview;
import org.shp.authz.Principal;
import org.shp.events.audit.AuditActions;
import org.shp.web.auth.IdentityInterceptor;
import org.shp.web.authz.AuditContext;
import org.shp.web.authz.AuthzInterceptor;
import org.shp.web.authz.RequireShpAuthz;
import org.shp.web.errors.ShpException;
import org.shp.web.precondition.ETags;
import org.shp.web.precondition.PreconditionInterceptor;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** A5: list emergency access sessions awaiting review. */
@RestController
public class BreakGlassReviewController {

  private final BreakGlassReviewService service;

  public BreakGlassReviewController(BreakGlassReviewService service) {
    this.service = service;
  }

  @GetMapping("/api/v1/audit/break-glass")
  @RequireShpAuthz(resource = "Audit", action = "read")
  public ResponseEntity<Map<String, Object>> pending(
      HttpServletRequest request, @RequestParam(defaultValue = "100") int limit) {

    Principal principal = IdentityInterceptor.principal(request);

    var decision = AuthzInterceptor.decision(request);

    boolean canSeeReason =
        principal.roles().contains("dpo")
            && !principal.roles().contains("admin")
            && !decision.hide().contains("reason");

    try {
      List<Map<String, Object>> items =
          service.pending(limit, canSeeReason).stream()
              .map(review -> toResponse(review, canSeeReason))
              .toList();

      return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(Map.of("items", items));

    } catch (ShpException e) {
      AuditContext.outcome(request, AuditActions.ERROR);
      throw e;
    }
  }

  public record ReviewRequest(String decision, String note) {}

  @PutMapping("/api/v1/audit/break-glass/{id}")
  @RequireShpAuthz(resource = "Audit", action = "review")
  public ResponseEntity<Map<String, Object>> acknowledge(
      HttpServletRequest request, @PathVariable String id, @RequestBody ReviewRequest body) {

    Principal principal = IdentityInterceptor.principal(request);

    try {
      BreakGlassReview reviewed =
          service.acknowledgeVersioned(
              id,
              body.decision(),
              body.note(),
              principal.subject(),
              PreconditionInterceptor.expectedVersion(request));

      Map<String, Object> result = new LinkedHashMap<>();

      result.put("id", reviewed.id());
      result.put("status", reviewed.status());
      result.put("version", reviewed.version());
      result.put("decision", reviewed.decision());
      result.put("note", reviewed.note());
      result.put("reviewedBy", reviewed.reviewedBy());
      result.put("reviewedAt", reviewed.reviewedAt().toString());

      return ResponseEntity.ok()
          .cacheControl(CacheControl.noStore())
          .eTag(ETags.format(reviewed.version()))
          .body(result);

    } catch (ShpException e) {
      AuditContext.outcome(request, AuditActions.ERROR);
      throw e;
    }
  }

  private static Map<String, Object> toResponse(BreakGlassReview review, boolean canSeeReason) {

    Map<String, Object> result = new LinkedHashMap<>();

    result.put("id", review.id());
    result.put("patientId", review.patientId());
    result.put("actorSubject", review.actorSubject());
    result.put("practitionerRef", review.practitionerRef());
    result.put("occurredAt", review.occurredAt().toString());
    result.put("status", review.status());
    result.put("version", review.version());

    if (canSeeReason) {
      result.put("reason", review.reason());
    }

    return result;
  }
}
