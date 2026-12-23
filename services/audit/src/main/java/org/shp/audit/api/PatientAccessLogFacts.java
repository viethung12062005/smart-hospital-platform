package org.shp.audit.api;

import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.shp.authz.Principal;
import org.shp.authz.ResourceContext;
import org.shp.web.authz.ResourceContextResolver;
import org.springframework.stereotype.Component;

/** The log read by A7 is always the caller's own, so the audit record names that patient. */
@Component("patientAccessLogFacts")
class PatientAccessLogFacts implements ResourceContextResolver {

  @Override
  public ResourceContext resolve(
      HttpServletRequest request, Map<String, String> pathVariables, Principal principal) {
    return principal.roles().contains("patient")
        ? ResourceContext.builder().patientId(principal.fhirUserId()).build()
        : ResourceContext.empty();
  }
}
