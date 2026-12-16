package org.shp.document.api;

import jakarta.servlet.http.HttpServletRequest;
import java.util.Locale;
import java.util.Map;
import org.shp.authz.Principal;
import org.shp.authz.ResourceContext;
import org.shp.document.app.UploadCompleteService;
import org.shp.document.domain.CareLookup;
import org.shp.web.authz.ResourceContextResolver;
import org.shp.web.errors.ShpException;
import org.springframework.stereotype.Component;

/**
 * Facts for completing an upload, which is the second step of {@code Document/upload} (10 §D2): the
 * patient of the stored upload session and, for a doctor, whether the doctor still has Care with
 * that patient. That the caller created the session is checked by {@link UploadCompleteService}.
 */
@Component("completeUploadFacts")
class CompleteUploadFactsResolver implements ResourceContextResolver {
  private final UploadCompleteService sessions;
  private final CareLookup care;

  CompleteUploadFactsResolver(UploadCompleteService sessions, CareLookup care) {
    this.sessions = sessions;
    this.care = care;
  }

  /** The canonical form of the path id; anything that is not a UUID is a validation error. */
  static String uploadId(String value) {
    if (value == null
        || !value.matches(
            "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")) {
      throw new ShpException("validation-failed");
    }
    return value.toLowerCase(Locale.ROOT);
  }

  @Override
  public ResourceContext resolve(
      HttpServletRequest request, Map<String, String> pathVariables, Principal principal) {
    String patient = sessions.patientOf(uploadId(pathVariables.get("uploadId")));
    var b = ResourceContext.builder().patientId(patient);
    if (principal.roles().contains("doctor") && principal.fhirUserId() != null) {
      b.practitionerId(principal.fhirUserId())
          .hasCareRelationship(care.hasCare(principal.fhirUserId(), patient));
    }
    return b.build();
  }
}
