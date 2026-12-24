package org.shp.clinical.api;

import io.opentelemetry.api.trace.Span;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;
import org.shp.authz.AuthzDecision;
import org.shp.authz.LinkedProfile;
import org.shp.authz.Principal;
import org.shp.authz.ResourceContext;
import org.shp.clinical.app.ClinicalReads;
import org.shp.clinical.app.Encounters;
import org.shp.events.audit.AuditSink;
import org.shp.events.audit.AuthzAudit;
import org.shp.web.authz.ResourceContextResolver;
import org.shp.web.errors.ShpException;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Facts the authorization matrix needs for clinical resources (15 §3, §4): the patient, the
 * attending practitioner, whether the CALLER has care or an active break-glass session with that
 * patient, and whether the Encounter is finished.
 *
 * <ul>
 *   <li>{@code encounterFacts}: the Encounter of the {@code {id}} path variable (404 when absent).
 *   <li>{@code encounterEditFacts}: the same, but reports the Encounter as not finished, so the
 *       matrix checks care and the service answers a finished visit with 409 {@code
 *       invalid-state-transition} (US-024 AC-3) instead of 403.
 *   <li>{@code patientQueryFacts}: the patient of the {@code patient} query parameter (search).
 * </ul>
 *
 * <p>For a Patient caller reading a record that is not their own, the link facts come from the
 * principal's linked profiles ({@link #linked}); the matrix then decides (15 §3, §6, §8).
 */
@Configuration
class ClinicalFacts {
  private static final Pattern ID = Pattern.compile("^[A-Za-z0-9-]{1,64}$");
  private static final String SEARCH_PATIENT = ClinicalFacts.class.getName() + ".searchPatient";

  @Bean
  ResourceContextResolver encounterFacts(Encounters encounters, ClinicalReads reads, Clock clock) {
    return (req, vars, principal) ->
        encounter(vars, principal, encounters, reads, clock, true, false);
  }

  @Bean
  ResourceContextResolver encounterEditFacts(
      Encounters encounters, ClinicalReads reads, Clock clock) {
    return (req, vars, principal) ->
        encounter(vars, principal, encounters, reads, clock, false, false);
  }

  @Bean
  ResourceContextResolver addendumFacts(Encounters encounters, ClinicalReads reads, Clock clock) {
    return (req, vars, principal) ->
        encounter(vars, principal, encounters, reads, clock, false, true);
  }

  @Bean
  ResourceContextResolver patientQueryFacts(ClinicalReads reads, Clock clock) {
    return (req, vars, principal) -> {
      Instant now = clock.instant();
      String patientId = searchPatient(req, principal, now);
      req.setAttribute(SEARCH_PATIENT, patientId);
      // A Patient caller's search is restricted to finished Encounters by the service, so every
      // result satisfies the encounter-finished condition of the patient read rules.
      var b =
          ResourceContext.builder()
              .patientId(patientId)
              .encounterFinished(principal.roles().contains("patient"));
      linked(b, patientId, principal, now);
      return care(b, patientId, principal, reads, clock).build();
    };
  }

  /** C19: the patient of the {@code {id}} path variable, with the caller's care and break-glass. */
  @Bean
  ResourceContextResolver timelineFacts(ClinicalReads reads, Clock clock) {
    return (req, vars, principal) -> {
      String id = vars.get("id");
      if (id == null || !ID.matcher(id).matches()) {
        throw new ShpException("not-found");
      }
      return care(ResourceContext.builder().patientId(id), id, principal, reads, clock).build();
    };
  }

  /**
   * C32/C33: consent facts for {@code /api/v1/clinical/patients/{id}/consents}. A patient without
   * an active link to another patient gets 404 (audited as denied, 15 §6); a proxy delegate falls
   * through to the matrix (403, audited with {@code onBehalfOf}); a guardian matches {@code
   * CONSENT-*-GUARDIAN}; staff roles fall through to the matrix (403, audited).
   */
  @Bean
  ResourceContextResolver consentFacts(AuditSink audit, Clock clock) {
    List<String> staffRoles = List.of("doctor", "nurse", "admin", "dpo");
    return (req, vars, principal) -> {
      String id = vars.get("id");
      if (id == null || !ID.matcher(id).matches()) {
        throw new ShpException("not-found");
      }
      Instant now = clock.instant();
      var b = ResourceContext.builder().patientId(id);
      boolean staff = staffRoles.stream().anyMatch(principal.roles()::contains);
      if (!staff && principal.roles().contains("patient") && !id.equals(principal.fhirUserId())) {
        if (principal.linkTo(id, now).isEmpty()) {
          String action = "POST".equalsIgnoreCase(req.getMethod()) ? "update" : "read";
          var span = Span.current().getSpanContext();
          String traceId = span.isValid() ? span.getTraceId() : null;
          UUID patientUuid = null;
          try {
            patientUuid = UUID.fromString(id);
          } catch (IllegalArgumentException ignored) {
            // Non-UUID id; leave patientId null in audit record.
          }
          audit.emit(
              AuthzAudit.fromDecision(
                  clock,
                  "clinical",
                  principal,
                  AuthzAudit.fhirUserType(principal),
                  action,
                  "Consent/" + id,
                  AuthzDecision.deny("not-own"),
                  patientUuid,
                  traceId,
                  req.getRemoteAddr(),
                  req.getHeader("User-Agent"),
                  null));
          throw new ShpException("not-found");
        }
        b.linkedFrom(principal, id, now);
      }
      return b.build();
    };
  }

  /** The patient {@code patientQueryFacts} authorized: the service must search exactly that one. */
  static String searchedPatient(HttpServletRequest req) {
    return Objects.requireNonNull((String) req.getAttribute(SEARCH_PATIENT), "search facts");
  }

  /**
   * The link facts ({@code linked}, {@code linked-records}, {@code guardian}) of a Patient caller
   * for a record that is not their own; nothing for staff and for the own record.
   */
  static ResourceContext.Builder linked(
      ResourceContext.Builder b, String patientId, Principal principal, Instant now) {
    if (principal.roles().contains("patient") && !patientId.equals(principal.fhirUserId())) {
      b.linkedFrom(principal, patientId, now);
    }
    return b;
  }

  /**
   * The patient a search is about (15 §6). A Patient caller searches their own record, or a linked
   * profile they name in {@code patient} when their active link covers records. Any other value of
   * the parameter is overridden with their {@code fhirUser}, without an error (the search itself is
   * audited by the matrix decision); a Patient account with no record gets 404. Staff give the
   * {@code patient} parameter.
   */
  static String searchPatient(HttpServletRequest req, Principal principal, Instant now) {
    if (principal.roles().contains("patient")) {
      String own = principal.fhirUserId();
      if (own == null || !ID.matcher(own).matches()) {
        throw new ShpException("not-found");
      }
      return linkedPatient(req, principal, now).orElse(own);
    }
    return patientParam(req);
  }

  private static Optional<String> linkedPatient(
      HttpServletRequest req, Principal principal, Instant now) {
    String[] values = req.getParameterValues("patient");
    if (values == null || values.length != 1) {
      return Optional.empty();
    }
    return principal
        .linkTo(bareId(values[0]), now)
        .filter(LinkedProfile::coversRecords)
        .map(LinkedProfile::patientId)
        .filter(id -> ID.matcher(id).matches());
  }

  private static String bareId(String reference) {
    return reference.startsWith("Patient/") ? reference.substring(8) : reference;
  }

  /** The required {@code patient} parameter of a search, as a bare id (400 otherwise). */
  static String patientParam(HttpServletRequest req) {
    String[] values = req.getParameterValues("patient");
    if (values == null || values.length != 1) {
      throw new ShpException("validation-failed", "patient is required, once.");
    }
    String v = bareId(values[0]);
    if (!ID.matcher(v).matches()) {
      throw new ShpException("validation-failed", "patient must be a Patient id.");
    }
    return v;
  }

  private static ResourceContext encounter(
      Map<String, String> vars,
      Principal principal,
      Encounters encounters,
      ClinicalReads reads,
      Clock clock,
      boolean realState,
      boolean addendum) {
    String id = vars.get("id");
    var stored =
        (id == null || !ID.matcher(id).matches() ? null : encounters.find(id).orElse(null));
    if (stored == null) {
      throw new ShpException("not-found");
    }
    String status = stored.search().getString("status");
    var b =
        ResourceContext.builder()
            .patientId(stored.patientId())
            .practitionerId(stored.search().getString("practitionerId"))
            .encounterFinished(addendum || (realState && "finished".equals(status)));
    linked(b, stored.patientId(), principal, clock.instant());
    return care(b, stored.patientId(), principal, reads, clock).build();
  }

  /** Care and break-glass of the calling practitioner with the patient (15 §4, §5). */
  private static ResourceContext.Builder care(
      ResourceContext.Builder b,
      String patientId,
      Principal principal,
      ClinicalReads reads,
      Clock clock) {
    String practitionerId = principal.roles().contains("doctor") ? principal.fhirUserId() : null;
    if (practitionerId == null) {
      return b;
    }
    Instant now = Instant.now(clock);
    return b.hasCareRelationship(reads.careRelationship(practitionerId, patientId, now).isPresent())
        .hasActiveBreakGlass(reads.breakGlass(practitionerId, patientId, now).isPresent());
  }
}
