package org.shp.audit.api;

import io.opentelemetry.api.trace.Span;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Clock;
import java.util.List;
import java.util.Set;
import org.shp.audit.app.AuditQueryService;
import org.shp.audit.domain.AuditQuery;
import org.shp.audit.domain.AuditQueryPage;
import org.shp.authz.AuthorizationEngine;
import org.shp.authz.AuthzDecision;
import org.shp.authz.Principal;
import org.shp.authz.ResourceContext;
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

  static final String RESOURCE = "Audit";
  static final String ACTION = "read";
  static final String READ_PATIENT_ACTION = "read-patient";

  /** Field the matrix hides from a restricted audit view ({@code hide: [reason]}). */
  static final String REASON_FIELD = "reason";

  private final AuditQueryService service;
  private final AuditSink audit;
  private final Clock clock;
  private final AuthorizationEngine engine;

  public AuditQueryController(
      AuditQueryService service, AuditSink audit, Clock clock, AuthorizationEngine engine) {
    this.service = service;
    this.audit = audit;
    this.clock = clock;
    this.engine = engine;
  }

  @GetMapping(value = "/api/v1/audit/events", produces = MediaType.APPLICATION_JSON_VALUE)
  @RequireShpAuthz(resource = "Audit", action = "read", auditAction = "audit-query")
  public ResponseEntity<AuditQueryPage> search(HttpServletRequest request) {

    var principal = IdentityInterceptor.principal(request);

    var view = View.of(engine, principal);
    boolean hideReason = view.hideReason();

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

    boolean patientFilter = query.patientId() != null;
    if (patientFilter) {
      AuthzDecision decision = decidePatientFilter(engine, principal);

      var span = Span.current().getSpanContext();

      audit.emit(
          AuthzAudit.fromDecision(
              clock,
              "audit",
              principal,
              AuthzAudit.fhirUserType(principal),
              READ_PATIENT_ACTION,
              "Audit?patientId",
              decision,
              null,
              span.isValid() ? span.getTraceId() : null,
              request.getRemoteAddr(),
              request.getHeader("User-Agent"),
              null));

      if (!decision.allowed()) {
        AuditContext.outcome(request, AuditActions.ERROR);
        AuditContext.reason(request, decision.denyReason());

        throw new ShpException(
            "forbidden", "Patient-specific audit queries require additional permission");
      }
    }

    try {
      AuditQueryPage page = service.search(query, patientFilter, hideReason);

      return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(page);

    } catch (ShpException e) {
      AuditContext.outcome(request, AuditActions.ERROR);
      throw e;
    }
  }

  private static AuthzDecision decidePatientFilter(
      AuthorizationEngine engine, Principal principal) {
    AuthzDecision decision =
        engine.decide(principal, RESOURCE, READ_PATIENT_ACTION, ResourceContext.empty());
    if (!decision.allowed()) {
      return decision;
    }
    for (String role : principal.roles()) {
      Principal single = singleRole(principal, role);
      if (engine.decide(single, RESOURCE, ACTION, ResourceContext.empty()).allowed()) {
        AuthzDecision roleDecision =
            engine.decide(single, RESOURCE, READ_PATIENT_ACTION, ResourceContext.empty());
        if (!roleDecision.allowed()) {
          return roleDecision;
        }
      }
    }
    return decision;
  }

  private static Principal singleRole(Principal principal, String role) {
    return new Principal(
        principal.subject(), Set.of(role), principal.fhirUserId(), principal.linkedProfiles());
  }

  /**
   * What the caller may see, taken from the authz matrix rules for {@code Audit/read} instead of
   * role names, so it cannot drift from {@code contracts/authz/matrix.yaml}.
   *
   * <p>The engine returns the first matching rule only, so a mixed-role account would get the least
   * restricted view. Each role is therefore decided on its own and the most restrictive grant wins
   * (fail closed): the reason is hidden when any granting rule hides it (or nothing grants).
   */
  record View(boolean hideReason) {

    static View of(AuthorizationEngine engine, Principal principal) {
      List<AuthzDecision> grants =
          principal.roles().stream()
              .map(role ->
                  engine.decide(
                      singleRole(principal, role), RESOURCE, ACTION, ResourceContext.empty()))
              .filter(AuthzDecision::allowed)
              .toList();
      boolean hideReason =
          grants.isEmpty() || grants.stream().anyMatch(d -> d.hide().contains(REASON_FIELD));
      return new View(hideReason);
    }
  }
}
