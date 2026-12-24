package org.shp.clinical.api;

import jakarta.servlet.http.HttpServletRequest;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.shp.authz.Principal;
import org.shp.clinical.app.ConsentService;
import org.shp.clinical.domain.ConsentRecord;
import org.shp.events.CloudEvents;
import org.shp.events.audit.AuditActions;
import org.shp.web.auth.IdentityInterceptor;
import org.shp.web.authz.AuditContext;
import org.shp.web.authz.AuthzInterceptor;
import org.shp.web.authz.RequireShpAuthz;
import org.shp.web.errors.ShpException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

/**
 * 09 C32/C33 {@code /api/v1/clinical/patients/{id}/consents}: view and append versioned data
 * processing consent records (AC-CS.1). Authorized via {@code Consent:read} and {@code
 * Consent:update} ({@code own} or {@code guardian}); every decision is audited.
 */
@RestController
public class ConsentController {
  private static final Pattern WEAK_ETAG = Pattern.compile("^W/\"(\\d+)\"$");

  private final ConsentService consents;

  public ConsentController(ConsentService consents) {
    this.consents = consents;
  }

  @GetMapping(path = "/api/v1/clinical/patients/{id}/consents", produces = "application/json")
  @RequireShpAuthz(resource = "Consent", action = "read", context = "consentFacts")
  public ResponseEntity<Map<String, Object>> list(
      @PathVariable String id, @RequestParam(name = "purpose", required = false) String purpose) {
    var view = consents.list(id, purpose);
    Map<String, Object> current = new LinkedHashMap<>();
    view.current().forEach((k, v) -> current.put(k, v == null ? null : toMap(v)));
    List<Map<String, Object>> history =
        view.history().stream().map(ConsentController::toMap).toList();
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("patientId", view.patientId());
    body.put("current", current);
    body.put("history", history);
    return ResponseEntity.ok().header(HttpHeaders.ETAG, etag(view.latestVersion())).body(body);
  }

  @PostMapping(
      path = "/api/v1/clinical/patients/{id}/consents",
      consumes = "application/json",
      produces = "application/json")
  @RequireShpAuthz(resource = "Consent", action = "update", context = "consentFacts")
  public ResponseEntity<Map<String, Object>> record(
      @PathVariable String id,
      @RequestHeader(name = HttpHeaders.IF_MATCH, required = false) String ifMatch,
      HttpServletRequest req) {
    Principal principal = IdentityInterceptor.principal(req);
    var delegation = AuthzInterceptor.delegation(req);
    String actorRole =
        principal.roles().contains("patient")
            ? "patient"
            : principal.roles().stream().findFirst().orElse("patient");
    String actorFhirUser =
        principal.fhirUserId() != null ? "Patient/" + principal.fhirUserId() : null;
    String onBehalfOf = delegation != null ? "Patient/" + delegation.patientId() : null;
    String relationship = delegation != null ? delegation.relationship() : null;
    try {
      int expectedVersion = parseIfMatch(ifMatch);
      JsonNode body;
      try {
        body = CloudEvents.JSON.readTree(RequestBodies.read(req));
      } catch (Exception parseEx) {
        throw new ShpException("validation-failed", "Request body must be valid JSON.");
      }
      if (body == null || !body.isObject()) {
        throw new ShpException("validation-failed", "Request body must be a JSON object.");
      }
      String purpose = text(body, "purpose");
      String status = text(body, "status");
      String termsVersion = text(body, "termsVersion");
      ConsentRecord saved =
          consents.record(
              id,
              purpose,
              status,
              termsVersion,
              expectedVersion,
              principal.subject(),
              actorRole,
              actorFhirUser,
              onBehalfOf,
              relationship);
      AuditContext.reason(req, saved.purpose() + ":" + saved.status() + ":v" + saved.version());
      return ResponseEntity.status(HttpStatus.CREATED)
          .header(HttpHeaders.ETAG, etag(saved.version()))
          .body(toMap(saved));
    } catch (ShpException e) {
      AuditContext.outcome(req, AuditActions.ERROR);
      throw e;
    }
  }

  private static int parseIfMatch(String header) {
    if (header == null || header.isBlank()) {
      throw new ShpException("precondition-required", "If-Match header is required.");
    }
    Matcher m = WEAK_ETAG.matcher(header.strip());
    if (!m.matches()) {
      throw new ShpException("validation-failed", "If-Match must be W/\"<version>\".");
    }
    try {
      return Integer.parseInt(m.group(1));
    } catch (NumberFormatException e) {
      throw new ShpException("validation-failed", "If-Match version is out of range.");
    }
  }

  private static String etag(int version) {
    return "W/\"" + version + "\"";
  }

  private static String text(JsonNode node, String field) {
    JsonNode v = node.get(field);
    return v != null && v.isString() ? v.asString() : null;
  }

  private static Map<String, Object> toMap(ConsentRecord r) {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("consentId", r.consentId());
    m.put("patientId", r.patientId());
    m.put("purpose", r.purpose());
    m.put("version", r.version());
    m.put("status", r.status());
    m.put("termsVersion", r.termsVersion());
    m.put("actorFhirUser", r.actorFhirUser());
    m.put("onBehalfOf", r.onBehalfOf());
    m.put("relationship", r.relationship());
    m.put("recordedAt", r.recordedAt().toString());
    return m;
  }
}
