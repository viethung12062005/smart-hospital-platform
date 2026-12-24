package org.shp.audit.api;

import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import java.util.Set;
import org.shp.audit.app.PatientAccessLogService;
import org.shp.audit.domain.PatientAccessLogPage;
import org.shp.events.audit.AuditActions;
import org.shp.web.auth.IdentityInterceptor;
import org.shp.web.authz.AuditContext;
import org.shp.web.authz.RequireShpAuthz;
import org.shp.web.errors.ShpException;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** A7: patient views who accessed their own record in the last 12 months (AC-AL.1). */
@RestController
public class PatientAccessLogController {

  private static final Set<String> ALLOWED_PARAMS = Set.of("limit", "cursor");

  private final PatientAccessLogService service;

  public PatientAccessLogController(PatientAccessLogService service) {
    this.service = service;
  }

  @GetMapping(value = "/api/v1/audit/my-access-log", produces = MediaType.APPLICATION_JSON_VALUE)
  @RequireShpAuthz(
      resource = "PatientAccessLog",
      action = "read",
      context = "patientAccessLogFacts")
  public ResponseEntity<PatientAccessLogPage> myAccessLog(HttpServletRequest request) {
    Map<String, String[]> params = request.getParameterMap();
    for (String key : params.keySet()) {
      if (!ALLOWED_PARAMS.contains(key)) {
        AuditContext.outcome(request, AuditActions.ERROR);
        throw new ShpException("unsupported-parameter", "Unsupported access log query parameter");
      }
    }

    int limit = parseLimit(params.get("limit"), request);
    String cursor = parseSingle(params.get("cursor"), "cursor", request);

    var principal = IdentityInterceptor.principal(request);
    String patientId = principal.fhirUserId();
    if (patientId == null || patientId.isBlank()) {
      AuditContext.outcome(request, AuditActions.ERROR);
      throw new ShpException("forbidden");
    }

    try {
      PatientAccessLogPage page = service.listForPatient(patientId, limit, cursor);
      return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(page);
    } catch (ShpException e) {
      AuditContext.outcome(request, AuditActions.ERROR);
      throw e;
    }
  }

  private static int parseLimit(String[] values, HttpServletRequest request) {
    String raw = parseSingle(values, "limit", request);
    if (raw == null) {
      return PatientAccessLogService.DEFAULT_LIMIT;
    }
    try {
      return Integer.parseInt(raw);
    } catch (NumberFormatException e) {
      AuditContext.outcome(request, AuditActions.ERROR);
      throw new ShpException("validation-failed", "limit must be an integer between 1 and 100.");
    }
  }

  private static String parseSingle(String[] values, String name, HttpServletRequest request) {
    if (values == null || values.length == 0) {
      return null;
    }
    if (values.length > 1) {
      AuditContext.outcome(request, AuditActions.ERROR);
      throw new ShpException("validation-failed", name + " must not be repeated.");
    }
    return values[0];
  }
}
