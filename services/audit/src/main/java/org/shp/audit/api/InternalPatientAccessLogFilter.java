package org.shp.audit.api;

import jakarta.servlet.FilterChain;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.shp.audit.app.PatientAccessLogService;
import org.shp.audit.domain.PatientAccessLogPage;
import org.shp.events.CloudEvents;
import org.shp.security.ShpJwt;
import org.shp.web.errors.ErrorCatalog;
import org.shp.web.errors.ErrorWriter;
import org.shp.web.errors.ShpException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * A8: {@code GET /internal/v1/patients/{id}/access-log?limit=&cursor=} for {@code svc-clinical}
 * personal data export (11 A8). Requires a service token with {@code internal.audit} and an allowed
 * {@code azp}; never routed through the gateway.
 */
public final class InternalPatientAccessLogFilter extends OncePerRequestFilter {

  private static final Pattern PATH = Pattern.compile("^/internal/v1/patients/([^/]+)/access-log$");
  private static final Pattern ID = Pattern.compile("^[A-Za-z0-9-]{1,64}$");
  private static final Set<String> ALLOWED_PARAMS = Set.of("limit", "cursor");

  private final PatientAccessLogService service;
  private final String[] allowedClients;

  public InternalPatientAccessLogFilter(
      PatientAccessLogService service, Set<String> allowedClients) {
    this.service = service;
    this.allowedClients = allowedClients.toArray(String[]::new);
  }

  @Override
  protected boolean shouldNotFilter(HttpServletRequest request) {
    return !PATH.matcher(request.getRequestURI()).matches();
  }

  @Override
  protected void doFilterInternal(
      HttpServletRequest req, HttpServletResponse res, FilterChain chain) throws IOException {
    Matcher m = PATH.matcher(req.getRequestURI());
    if (!m.matches()) {
      return;
    }
    String patientId = m.group(1);

    Authentication auth = SecurityContextHolder.getContext().getAuthentication();
    if (!(auth instanceof JwtAuthenticationToken jwt)) {
      ErrorWriter.write(req, res, ErrorCatalog.get("unauthenticated"), null, null);
      return;
    }
    if (!ShpJwt.isServiceToken(jwt.getToken(), "audit", allowedClients)) {
      ErrorWriter.write(req, res, ErrorCatalog.get("forbidden"), null, null);
      return;
    }
    if (!"GET".equals(req.getMethod())) {
      ErrorWriter.write(req, res, ErrorCatalog.get("validation-failed"), null, null);
      return;
    }
    if (!ID.matcher(patientId).matches()) {
      ErrorWriter.write(
          req, res, ErrorCatalog.get("validation-failed"), "patient id is invalid.", null);
      return;
    }

    Map<String, String[]> params = req.getParameterMap();
    for (String key : params.keySet()) {
      if (!ALLOWED_PARAMS.contains(key)) {
        ErrorWriter.write(
            req,
            res,
            ErrorCatalog.get("unsupported-parameter"),
            "Unsupported access log query parameter",
            null);
        return;
      }
    }

    try {
      int limit = parseLimit(params.get("limit"));
      String cursor = parseSingle(params.get("cursor"), "cursor");
      PatientAccessLogPage page = service.listForPatient(patientId, limit, cursor);
      res.setStatus(200);
      res.setContentType("application/json");
      res.setCharacterEncoding("UTF-8");
      res.setHeader("Cache-Control", "no-store");
      res.getWriter().write(CloudEvents.JSON.writeValueAsString(page));
    } catch (ShpException e) {
      ErrorWriter.write(req, res, e.info(), e.detail(), null);
    }
  }

  private static int parseLimit(String[] values) {
    String raw = parseSingle(values, "limit");
    if (raw == null) {
      return PatientAccessLogService.DEFAULT_LIMIT;
    }
    try {
      return Integer.parseInt(raw);
    } catch (NumberFormatException e) {
      throw new ShpException("validation-failed", "limit must be an integer between 1 and 100.");
    }
  }

  private static String parseSingle(String[] values, String name) {
    if (values == null || values.length == 0) {
      return null;
    }
    if (values.length > 1) {
      throw new ShpException("validation-failed", name + " must not be repeated.");
    }
    return values[0];
  }
}
