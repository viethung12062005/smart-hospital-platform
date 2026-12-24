package org.shp.audit.api;

import io.opentelemetry.api.trace.Span;
import jakarta.servlet.http.HttpServletRequest;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.shp.audit.app.AuditExportService;
import org.shp.audit.domain.AuditExport;
import org.shp.audit.domain.AuditExportRequest;
import org.shp.authz.AuthorizationEngine;
import org.shp.authz.AuthzDecision;
import org.shp.authz.Principal;
import org.shp.authz.ResourceContext;
import org.shp.events.audit.AuditActions;
import org.shp.events.audit.AuditSink;
import org.shp.events.audit.AuthzAudit;
import org.shp.web.auth.IdentityInterceptor;
import org.shp.web.authz.AuditContext;
import org.shp.web.authz.AuthzInterceptor;
import org.shp.web.authz.RequireShpAuthz;
import org.shp.web.errors.ShpException;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

/** A2/A3: create and download asynchronous audit CSV reports. */
@RestController
public class AuditExportController {

  private static final String RESOURCE = "Audit";
  private static final String EXPORT = "export";
  private static final String READ_PATIENT = "read-patient";

  private static final Set<String> REQUEST_FIELDS =
      Set.of("from", "to", "patientId", "format", "purpose");

  private final AuditExportService service;
  private final AuthorizationEngine engine;
  private final AuditSink audit;
  private final Clock clock;

  public AuditExportController(
      AuditExportService service, AuthorizationEngine engine, AuditSink audit, Clock clock) {

    this.service = service;
    this.engine = engine;
    this.audit = audit;
    this.clock = clock;
  }

  /** A2: validate, authorize and enqueue a CSV export. */
  @PostMapping(
      value = "/api/v1/audit/exports",
      consumes = MediaType.APPLICATION_JSON_VALUE,
      produces = MediaType.APPLICATION_JSON_VALUE)
  @RequireShpAuthz(resource = "Audit", action = "export")
  public ResponseEntity<AuditExportService.CreatedExport> create(
      @RequestBody(required = false) Map<String, Object> body, HttpServletRequest request) {

    var principal = IdentityInterceptor.principal(request);

    try {

      AuditExportRequest criteria = parse(body);

      if (criteria.patientId() != null) {

        requirePatientFilter(principal, request);
      }

      // AC-EA.1: preserve the user-entered export purpose
      // in the allowed request's audit record.
      AuditContext.reason(request, criteria.purpose());

      boolean hideReason = hideReason(principal);

      var result = service.create(principal.subject(), criteria, hideReason);

      return ResponseEntity.accepted().cacheControl(CacheControl.noStore()).body(result);

    } catch (ShpException e) {

      AuditContext.outcome(request, AuditActions.ERROR);

      throw e;
    }
  }

  /** A3: return job state and a short-lived download link. */
  @GetMapping(value = "/api/v1/audit/exports/{id}", produces = MediaType.APPLICATION_JSON_VALUE)
  @RequireShpAuthz(resource = "Audit", action = "export", auditAction = "read")
  public ResponseEntity<AuditExportService.ExportState> status(
      @PathVariable("id") String id, HttpServletRequest request) {

    var principal = IdentityInterceptor.principal(request);

    try {

      var job = findAuthorizedJob(id, principal, request);

      var result = service.status(job);

      if (result.downloadUrl() != null) {

        emitDownloadAudit(principal, request, job.id(), job.request().purpose());
      }

      return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(result);

    } catch (ShpException e) {

      AuditContext.outcome(request, AuditActions.ERROR);

      throw e;
    }
  }

  /** A3: stream the generated CSV report for an authorized export job. */
  @GetMapping(value = "/api/v1/audit/exports/{id}/download", produces = "text/csv")
  @RequireShpAuthz(resource = "Audit", action = "export", auditAction = "read")
  public ResponseEntity<StreamingResponseBody> download(
      @PathVariable("id") String id, HttpServletRequest request) {

    var principal = IdentityInterceptor.principal(request);

    try {

      var job = findAuthorizedJob(id, principal, request);

      InputStream stream = service.openDownload(job);

      emitDownloadAudit(principal, request, job.id(), job.request().purpose());

      StreamingResponseBody body =
          outputStream -> {
            try (stream) {
              stream.transferTo(outputStream);
            }
          };

      return ResponseEntity.ok()
          .contentType(new MediaType("text", "csv", StandardCharsets.UTF_8))
          .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"audit-export.csv\"")
          .cacheControl(CacheControl.noStore())
          .body(body);

    } catch (ShpException e) {

      AuditContext.outcome(request, AuditActions.ERROR);

      throw e;
    }
  }

  private AuditExport findAuthorizedJob(
      String id, Principal principal, HttpServletRequest request) {

    var job = service.findOwned(exportId(id), principal.subject());

    if (job.request().patientId() != null) {

      requirePatientFilter(principal, request);
    }

    // A formerly privileged caller must not retrieve
    // an unredacted report after losing that permission.
    if (!job.hideReason() && hideReason(principal)) {

      throw new ShpException("forbidden", "The export requires additional permission");
    }

    return job;
  }

  /** Uses the most restrictive export grant for mixed-role users. */
  private boolean hideReason(Principal principal) {

    var grants =
        principal.roles().stream()
            .map(role ->
                engine.decide(
                    singleRole(principal, role), RESOURCE, EXPORT, ResourceContext.empty()))
            .filter(AuthzDecision::allowed)
            .toList();

    return grants.isEmpty()
        || grants.stream().anyMatch(decision -> decision.hide().contains("reason"));
  }

  /**
   * Patient-specific exports additionally require Audit/read-patient. As in A1, a restrictive role
   * in a mixed-role account wins.
   */
  private AuthzDecision patientFilterDecision(Principal principal) {

    AuthzDecision decision =
        engine.decide(principal, RESOURCE, READ_PATIENT, ResourceContext.empty());

    if (!decision.allowed()) {
      return decision;
    }

    for (String role : principal.roles()) {

      Principal single = singleRole(principal, role);

      if (engine.decide(single, RESOURCE, EXPORT, ResourceContext.empty()).allowed()) {

        AuthzDecision roleDecision =
            engine.decide(single, RESOURCE, READ_PATIENT, ResourceContext.empty());

        if (!roleDecision.allowed()) {
          return roleDecision;
        }
      }
    }

    return decision;
  }

  private void requirePatientFilter(Principal principal, HttpServletRequest request) {

    AuthzDecision decision = patientFilterDecision(principal);

    var span = Span.current().getSpanContext();

    audit.emit(
        AuthzAudit.fromDecision(
            clock,
            "audit",
            principal,
            AuthzAudit.fhirUserType(principal),
            READ_PATIENT,
            "Audit?patientId",
            decision,
            null,
            span.isValid() ? span.getTraceId() : null,
            request.getRemoteAddr(),
            request.getHeader("User-Agent"),
            null));

    if (!decision.allowed()) {

      AuditContext.reason(request, decision.denyReason());

      throw new ShpException("forbidden", "Patient-specific exports require additional permission");
    }
  }

  /** Audits link issuance without recording the SAS URL itself. */
  private void emitDownloadAudit(
      Principal principal, HttpServletRequest request, String id, String purpose) {

    var span = Span.current().getSpanContext();

    audit.emit(
        AuthzAudit.fromDecision(
            clock,
            "audit",
            principal,
            AuthzAudit.fhirUserType(principal),
            "download",
            "Audit/" + id,
            AuthzInterceptor.decision(request),
            null,
            span.isValid() ? span.getTraceId() : null,
            request.getRemoteAddr(),
            request.getHeader("User-Agent"),
            null,
            purpose));
  }

  private static Principal singleRole(Principal principal, String role) {

    return new Principal(
        principal.subject(), Set.of(role), principal.fhirUserId(), principal.linkedProfiles());
  }

  private static AuditExportRequest parse(Map<String, Object> body) {

    try {

      if (body == null || !REQUEST_FIELDS.containsAll(body.keySet())) {

        throw new IllegalArgumentException();
      }

      Instant from = Instant.parse(requiredString(body, "from"));

      Instant to = Instant.parse(requiredString(body, "to"));

      String patient = optionalString(body, "patientId");

      UUID patientId = null;

      if (patient != null) {

        patientId = UUID.fromString(patient);

        if (!patientId.toString().equalsIgnoreCase(patient)) {
          throw new IllegalArgumentException();
        }
      }

      return new AuditExportRequest(
          from, to, patientId, requiredString(body, "format"), requiredString(body, "purpose"));

    } catch (IllegalArgumentException | DateTimeParseException e) {

      // Do not echo submitted values in validation errors.
      throw new ShpException("validation-failed", "Invalid audit export request");
    }
  }

  private static String requiredString(Map<String, Object> body, String field) {

    String value = optionalString(body, field);

    if (value == null || value.isBlank()) {
      throw new IllegalArgumentException();
    }

    return value;
  }

  private static String optionalString(Map<String, Object> body, String field) {

    Object value = body.get(field);

    if (value == null) {
      return null;
    }

    if (!(value instanceof String text)) {
      throw new IllegalArgumentException();
    }

    return text;
  }

  private static String exportId(String id) {

    try {

      String canonical = UUID.fromString(id).toString();

      if (!canonical.equalsIgnoreCase(id)) {
        throw new IllegalArgumentException();
      }

      return canonical;

    } catch (IllegalArgumentException e) {

      throw new ShpException("not-found");
    }
  }
}
