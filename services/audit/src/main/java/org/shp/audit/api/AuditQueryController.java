package org.shp.audit.api;

import io.opentelemetry.api.trace.Span;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Clock;
import org.shp.audit.app.AuditQueryService;
import org.shp.audit.domain.AuditQuery;
import org.shp.audit.domain.AuditQueryPage;
import org.shp.authz.AuthzDecision;
import org.shp.events.audit.AuditActions;
import org.shp.events.audit.AuditSink;
import org.shp.events.audit.AuthzAudit;
import org.shp.web.auth.IdentityInterceptor;
import org.shp.web.authz.AuditContext;
import org.shp.web.authz.RequireShpAuthz;
import org.shp.web.errors.ShpException;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** A1: search the interactive audit log. */
@RestController
public class AuditQueryController {

  private final AuditQueryService service;
  private final AuditSink audit;
  private final Clock clock;

  public AuditQueryController(AuditQueryService service, AuditSink audit, Clock clock) {
    this.service = service;
    this.audit = audit;
    this.clock = clock;
  }

  @GetMapping(value = "/api/v1/audit/events", produces = MediaType.APPLICATION_JSON_VALUE)
  @RequireShpAuthz(resource = "Audit", action = "read", auditAction = "audit-query")
  public ResponseEntity<AuditQueryPage> search(HttpServletRequest request) {

    var principal = IdentityInterceptor.principal(request);

    boolean admin = principal.roles().contains("admin");
    boolean dpo = principal.roles().contains("dpo");

    // Fail closed for unexpected roles and mixed-role accounts.
    boolean allowPatientFilter = dpo && !admin;
    boolean hideReason = admin || !dpo;

    AuditQuery query;

    try {
      query = AuditQuery.fromParameters(request.getParameterMap());

    } catch (AuditQuery.UnsupportedParameterException e) {
      AuditContext.outcome(request, AuditActions.ERROR);

      throw new ShpException("unsupported-parameter", "Unsupported audit query parameter");

    } catch (IllegalArgumentException e) {
      AuditContext.outcome(request, AuditActions.ERROR);

      throw new ShpException("validation-failed", e.getMessage());
    }

    if (!allowPatientFilter && query.patientId() != null) {
      AuditContext.outcome(request, AuditActions.ERROR);
      AuditContext.reason(request, "patient-filter-not-authorized");

      var span = Span.current().getSpanContext();

      audit.emit(
          AuthzAudit.fromDecision(
              clock,
              "audit",
              principal,
              AuthzAudit.fhirUserType(principal),
              "audit-query",
              "Audit?patientId",
              AuthzDecision.deny("patient-filter-not-authorized"),
              null,
              span.isValid() ? span.getTraceId() : null,
              request.getRemoteAddr(),
              request.getHeader("User-Agent"),
              null));

      throw new ShpException(
          "forbidden", "Patient-specific audit queries require additional permission");
    }

    try {
      AuditQueryPage page = service.search(query, allowPatientFilter, hideReason);

      return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(page);

    } catch (ShpException e) {
      AuditContext.outcome(request, AuditActions.ERROR);
      throw e;
    }
  }
}
