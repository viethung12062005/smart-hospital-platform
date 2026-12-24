package org.shp.web.auth;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import org.shp.authz.Principal;
import org.shp.security.ShpJwt;
import org.shp.web.errors.ShpException;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;

/**
 * Layers 2 + 3 of 15-authorization: missing valid role → 403; not linked or locked → 403 (except
 * the {@link AllowUnlinkedIdentity} endpoint, but a locked account is still 403). Result: {@link
 * Principal} trong request.
 */
public final class IdentityInterceptor implements HandlerInterceptor {
  static final String ATTR = "shp.principal";

  private final IdentityResolver resolver;

  public IdentityInterceptor(IdentityResolver resolver) {
    this.resolver = resolver;
  }

  @Override
  public boolean preHandle(HttpServletRequest req, HttpServletResponse res, Object handler) {
    if (!(SecurityContextHolder.getContext().getAuthentication()
        instanceof JwtAuthenticationToken jwt)) {
      return true; // public endpoint: no caller
    }
    String subject = jwt.getToken().getSubject();
    var roles = new HashSet<>(ShpJwt.roles(jwt.getToken()));
    if (subject == null || subject.isEmpty() || roles.isEmpty()) {
      throw new ShpException("forbidden");
    }
    boolean allowUnlinked =
        handler instanceof HandlerMethod hm
            && (hm.hasMethodAnnotation(AllowUnlinkedIdentity.class)
                || hm.getBeanType().isAnnotationPresent(AllowUnlinkedIdentity.class));
    Optional<IdentityLink> link = resolver.resolve(subject, !allowUnlinked);
    if (link.map(IdentityLink::disabled).orElse(false)
        || (!allowUnlinked
            && (link.isEmpty()
                || link.get().fhirUserId() == null
                || link.get().fhirUserId().isBlank()))) {
      throw new ShpException("forbidden");
    }
    req.setAttribute(
        ATTR,
        new Principal(
            subject,
            roles,
            link.map(IdentityLink::fhirUserId).orElse(null),
            link.map(IdentityLink::linkedProfiles).orElse(List.of())));
    return true;
  }

  /**
   * Evicts the cached identity for the request's caller, re-resolves once from {@link
   * IdentityResolver}, updates the request {@link Principal}, and returns it.
   */
  public static Principal refreshPrincipal(HttpServletRequest req, IdentityResolver resolver) {
    Principal current = principal(req);
    if (resolver == null) {
      return current;
    }
    Optional<IdentityLink> link = resolver.refresh(current.subject());
    if (link.map(IdentityLink::disabled).orElse(false)
        || link.isEmpty()
        || link.get().fhirUserId() == null
        || link.get().fhirUserId().isBlank()) {
      throw new ShpException("forbidden");
    }
    Principal refreshed =
        new Principal(
            current.subject(),
            current.roles(),
            link.get().fhirUserId(),
            link.get().linkedProfiles());
    req.setAttribute(ATTR, refreshed);
    return refreshed;
  }

  /** The caller is authenticated and identity-resolved; throws 401 if not yet. */
  public static Principal principal(HttpServletRequest req) {
    if (req.getAttribute(ATTR) instanceof Principal p) {
      return p;
    }
    throw new ShpException("unauthenticated");
  }
}
