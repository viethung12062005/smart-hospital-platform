package org.shp.document.api;

import jakarta.servlet.http.HttpServletRequest;
import java.time.Clock;
import java.util.regex.Pattern;
import org.bson.Document;
import org.shp.authz.Principal;
import org.shp.authz.ResourceContext;
import org.shp.document.app.DocumentReadService;
import org.shp.document.domain.CareLookup;
import org.shp.web.authz.ResourceContextResolver;
import org.shp.web.errors.ShpException;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Facts for reading documents (15 §3, §6). D3 and D4 use the matrix action {@code download}, whose
 * rules are the permission of the two endpoints (10 §1: as D5). {@link CareLookup} already counts
 * an active break-glass session as care.
 */
@Configuration
class DocumentReadFacts {
  private static final Pattern ID = Pattern.compile("^[A-Za-z0-9-]{1,64}$");

  /** The document of the {@code {id}} path variable (404 when absent). */
  @Bean
  ResourceContextResolver documentFacts(
      DocumentReadService documents, CareLookup care, Clock clock) {
    return (request, vars, principal) -> {
      String id = vars.get("id");
      Document stored =
          (id == null || !ID.matcher(id).matches() ? null : documents.find(id).orElse(null));
      if (stored == null) {
        throw new ShpException("not-found");
      }
      var b =
          ResourceContext.builder()
              .patientId(stored.getString("patientId"))
              .releasedToPatient(stored.getBoolean("releasedToPatient", false));
      if (principal.roles().contains("patient")) {
        // ADR-0018: DOC-DL-LINKED needs scope records or full; a booking link stays refused
        b.linkedFrom(principal, stored.getString("patientId"), clock.instant());
      }
      return care(b, stored.getString("patientId"), principal, care).build();
    };
  }

  /** The patient of a search. A Patient caller only gets released documents from the service. */
  @Bean
  ResourceContextResolver documentQueryFacts(CareLookup care) {
    return (request, vars, principal) -> {
      String patient = searchPatient(request, principal);
      var b =
          ResourceContext.builder()
              .patientId(patient)
              .releasedToPatient(principal.roles().contains("patient"));
      return care(b, patient, principal, care).build();
    };
  }

  /**
   * A Patient caller always searches their own record: the {@code patient} parameter is replaced by
   * their {@code fhirUser} without an error (15 §6). Staff must give the parameter once.
   */
  static String searchPatient(HttpServletRequest request, Principal principal) {
    if (principal.roles().contains("patient")) {
      String own = principal.fhirUserId();
      if (own == null || !ID.matcher(own).matches()) {
        throw new ShpException("not-found");
      }
      return own;
    }
    String[] values = request.getParameterValues("patient");
    if (values == null || values.length != 1) {
      throw new ShpException("validation-failed", "patient is required, once.");
    }
    String v = values[0].startsWith("Patient/") ? values[0].substring(8) : values[0];
    if (!ID.matcher(v).matches()) {
      throw new ShpException("validation-failed", "patient must be a Patient id.");
    }
    return v;
  }

  private static ResourceContext.Builder care(
      ResourceContext.Builder b, String patient, Principal principal, CareLookup care) {
    if (principal.roles().contains("doctor") && principal.fhirUserId() != null) {
      b.practitionerId(principal.fhirUserId())
          .hasCareRelationship(care.hasCare(principal.fhirUserId(), patient));
    }
    return b;
  }
}
