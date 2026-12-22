package org.shp.scheduling.api;

import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import java.util.UUID;
import org.shp.authz.Principal;
import org.shp.authz.ResourceContext;
import org.shp.scheduling.infra.LeaveRequestRepository;
import org.shp.web.authz.ResourceContextResolver;
import org.shp.web.errors.ShpException;
import org.springframework.stereotype.Component;

/**
 * Resolves facts about a {@code leave_request} row for matrix-based authorization. Provides {@code
 * practitionerId} so predicate {@code self-practitioner} applies to S21 cancel.
 */
@Component("leaveRequestFacts")
public class LeaveRequestFactsResolver implements ResourceContextResolver {

  private final LeaveRequestRepository repository;

  public LeaveRequestFactsResolver(LeaveRequestRepository repository) {
    this.repository = repository;
  }

  @Override
  public ResourceContext resolve(
      HttpServletRequest request, Map<String, String> pathVariables, Principal principal) {
    String idStr = pathVariables.get("id");
    if (idStr == null || idStr.isBlank()) {
      return ResourceContext.empty();
    }
    UUID id;
    try {
      id = UUID.fromString(idStr);
    } catch (IllegalArgumentException e) {
      throw new ShpException("not-found");
    }
    return repository
        .findById(id)
        .map(r -> ResourceContext.builder().practitionerId(r.practitionerId().toString()).build())
        .orElseGet(ResourceContext::empty);
  }
}
