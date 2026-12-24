package org.shp.clinical.api;

import jakarta.servlet.http.HttpServletRequest;
import java.time.Clock;
import java.util.List;
import java.util.Optional;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.hl7.fhir.r4.model.HumanName;
import org.hl7.fhir.r4.model.Patient;
import org.hl7.fhir.r4.model.Practitioner;
import org.hl7.fhir.r4.model.PrimitiveType;
import org.shp.clinical.app.ProfileLinks;
import org.shp.clinical.domain.LinkedProfile;
import org.shp.clinical.infra.PatientRepository;
import org.shp.clinical.infra.PractitionerRepository;
import org.shp.data.mongo.MongoResourceStore.Entry;
import org.shp.fhir.FhirJson;
import org.shp.web.auth.AllowUnlinkedIdentity;
import org.shp.web.auth.IdentityInterceptor;
import org.shp.web.auth.IdentityLink;
import org.shp.web.auth.IdentityResolver;
import org.shp.web.authz.ShpPublicEndpoint;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * C2 {@code GET /api/v1/me}: who the caller is. Open to every authenticated account (including one
 * not linked yet, so the web app can send it to registration); a locked account is rejected by the
 * identity layer before this runs.
 */
@RestController
@AllowUnlinkedIdentity
class MeController {
  /**
   * @param fhirUser {@code Patient/{id}} or {@code Practitioner/{id}}; null when not linked yet
   * @param name formatted display name from the linked FHIR Patient or Practitioner, or null
   * @param linkedProfiles active, unexpired {@code profile_links} of the account (09 §5)
   */
  record Me(
      String subject,
      String fhirUser,
      String name,
      List<String> roles,
      List<LinkedProfile> linkedProfiles) {}

  private final IdentityResolver identity;
  private final ProfileLinks links;
  private final PatientRepository patients;
  private final PractitionerRepository practitioners;
  private final Clock clock;

  MeController(
      IdentityResolver identity,
      ProfileLinks links,
      PatientRepository patients,
      PractitionerRepository practitioners,
      Clock clock) {
    this.identity = identity;
    this.links = links;
    this.patients = patients;
    this.practitioners = practitioners;
    this.clock = clock;
  }

  // Authentication is enforced by the security filter chain; the matrix has no rule for "me".
  @GetMapping("/api/v1/me")
  @ShpPublicEndpoint
  Me me(HttpServletRequest req) {
    var principal = IdentityInterceptor.principal(req);
    Optional<IdentityLink> resolved = identity.resolve(principal.subject());
    String fhirUser =
        resolved.map((IdentityLink l) -> l.fhirUserType() + "/" + l.fhirUserId()).orElse(null);
    String name =
        resolved
            .map((IdentityLink l) -> resolveDisplayName(l.fhirUserType(), l.fhirUserId()))
            .orElse(null);
    return new Me(
        principal.subject(),
        fhirUser,
        name,
        principal.roles().stream().sorted().toList(),
        links.activeFor(principal.subject(), clock.instant()));
  }

  private String resolveDisplayName(String fhirUserType, String fhirUserId) {
    if (fhirUserId == null || fhirUserId.isBlank()) {
      return null;
    }
    try {
      if ("Patient".equals(fhirUserType)) {
        return patients.find(fhirUserId).map(MeController::extractPatientName).orElse(null);
      }
      if ("Practitioner".equals(fhirUserType)) {
        return practitioners
            .find("Practitioner", fhirUserId)
            .map(MeController::extractPractitionerName)
            .orElse(null);
      }
    } catch (RuntimeException e) {
      return null;
    }
    return null;
  }

  static String extractPatientName(Entry entry) {
    if (entry == null || entry.resource() == null || entry.resource().isEmpty()) {
      return null;
    }
    try {
      Patient patient = PatientRepository.toFhir(entry);
      if (!patient.hasName()) {
        return null;
      }
      HumanName hn = patient.getNameFirstRep();
      if (hn.hasText() && !hn.getText().isBlank()) {
        return hn.getText().strip();
      }
      String family = hn.hasFamily() ? hn.getFamily().strip() : "";
      String given = joinParts(hn.getGiven());
      return joinNonBlank(family, given);
    } catch (RuntimeException e) {
      return null;
    }
  }

  static String extractPractitionerName(Entry entry) {
    if (entry == null || entry.resource() == null || entry.resource().isEmpty()) {
      return null;
    }
    try {
      Practitioner practitioner = FhirJson.parse(entry.resource().toJson(), Practitioner.class);
      if (!practitioner.hasName()) {
        return null;
      }
      HumanName hn = practitioner.getNameFirstRep();
      if (hn.hasText() && !hn.getText().isBlank()) {
        return hn.getText().strip();
      }
      String prefix = joinParts(hn.getPrefix());
      String family = hn.hasFamily() ? hn.getFamily().strip() : "";
      String given = joinParts(hn.getGiven());
      return joinNonBlank(prefix, family, given);
    } catch (RuntimeException e) {
      return null;
    }
  }

  private static String joinParts(List<? extends PrimitiveType<String>> parts) {
    if (parts == null || parts.isEmpty()) {
      return "";
    }
    return parts.stream()
        .map(PrimitiveType::getValue)
        .filter(v -> v != null && !v.isBlank())
        .map(String::strip)
        .collect(Collectors.joining(" "));
  }

  private static String joinNonBlank(String... segments) {
    String joined =
        Stream.of(segments)
            .filter(s -> s != null && !s.isBlank())
            .map(String::strip)
            .collect(Collectors.joining(" "));
    return joined.isEmpty() ? null : joined;
  }
}
