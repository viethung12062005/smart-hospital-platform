package org.shp.document.api;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.time.Clock;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;
import org.shp.events.audit.AuditActions;
import org.shp.events.audit.AuditRecord;
import org.shp.events.audit.AuditRecordBuilder;
import org.shp.events.audit.AuditSink;
import org.shp.web.errors.ErrorCatalog;
import org.shp.web.errors.ErrorWriter;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.filter.OncePerRequestFilter;

/** Authorizes and audits workload identity calls after token validation. */
public final class InternalDocumentFilter extends OncePerRequestFilter {
  private static final Pattern SAFE_ID = Pattern.compile("[A-Za-z0-9-]{1,64}");

  private final AuditSink audit;
  private final Clock clock;
  private final InternalDocumentController documents;

  InternalDocumentFilter(AuditSink audit, Clock clock, InternalDocumentController documents) {
    this.audit = audit;
    this.clock = clock;
    this.documents = documents;
  }

  @Override
  protected boolean shouldNotFilter(HttpServletRequest req) {
    String path = req.getRequestURI();
    return !path.equals("/internal/v1/documents")
        && !path.matches("/internal/v1/documents/[^/]+/read-url");
  }

  @Override
  protected void doFilterInternal(
      HttpServletRequest req, HttpServletResponse res, FilterChain chain)
      throws IOException, ServletException {
    var auth = SecurityContextHolder.getContext().getAuthentication();
    var jwt = auth instanceof JwtAuthenticationToken token ? token.getToken() : null;
    List<String> roles = jwt == null ? null : jwt.getClaimAsStringList("roles");
    String client = jwt == null ? null : jwt.getClaimAsString("azp");
    String path = req.getRequestURI();
    boolean list = path.equals("/internal/v1/documents");
    String docId =
        list
            ? null
            : path.substring(
                "/internal/v1/documents/".length(), path.length() - "/read-url".length());
    String resource =
        docId != null && SAFE_ID.matcher(docId).matches() ? "Document/" + docId : "Document";
    UUID patientId = list ? parseUuid(req.getParameter("patient")) : null;
    boolean allowed =
        roles != null
            && roles.contains("internal.document")
            && (list ? "svc-clinical".equals(client) : "svc-ai".equals(client));
    String subject = jwt == null || jwt.getSubject() == null ? "unknown" : jwt.getSubject();
    audit.emit(
        AuditRecordBuilder.build(
            clock,
            "document",
            AuditActions.READ,
            allowed ? AuditActions.SUCCESS : AuditActions.DENIED,
            new AuditRecord.Actor(subject, "system", null),
            resource,
            patientId,
            "HOPERAT",
            null,
            null,
            req.getRemoteAddr(),
            req.getHeader("User-Agent")));
    if (!allowed) {
      ErrorWriter.write(req, res, ErrorCatalog.get("forbidden"), null, null);
      return;
    }
    try {
      Object body;
      if (list) {
        String patient = req.getParameter("patient");
        String rawLimit = req.getParameter("limit");
        String rawReleasedOnly = req.getParameter("releasedOnly");
        if (!"GET".equals(req.getMethod()) || patient == null)
          throw new org.shp.web.errors.ShpException("validation-failed");
        int limit = rawLimit == null ? 50 : Integer.parseInt(rawLimit);
        boolean releasedOnly = Boolean.parseBoolean(rawReleasedOnly);
        body = documents.list(patient, limit, releasedOnly);
      } else {
        if (!"GET".equals(req.getMethod()) && !"POST".equals(req.getMethod()))
          throw new org.shp.web.errors.ShpException("validation-failed");
        body = documents.readUrl(docId);
      }
      res.setContentType("application/json");
      res.setCharacterEncoding("UTF-8");
      res.setHeader("Cache-Control", "no-store");
      res.getWriter().write(org.shp.events.CloudEvents.JSON.writeValueAsString(body));
    } catch (org.shp.web.errors.ShpException ex) {
      ErrorWriter.write(req, res, ex.info(), ex.detail(), ex.retryAfter());
    } catch (NumberFormatException ex) {
      ErrorWriter.write(req, res, ErrorCatalog.get("validation-failed"), null, null);
    }
  }

  private static UUID parseUuid(String raw) {
    if (raw == null || raw.isEmpty()) {
      return null;
    }
    try {
      return UUID.fromString(raw);
    } catch (IllegalArgumentException e) {
      return null;
    }
  }

  @Configuration
  static class Registration {
    @Bean
    FilterRegistrationBean<InternalDocumentFilter> internalDocumentRegistration(
        AuditSink audit, Clock clock, InternalDocumentController documents) {
      var bean = new FilterRegistrationBean<>(new InternalDocumentFilter(audit, clock, documents));
      bean.addUrlPatterns("/internal/v1/documents", "/internal/v1/documents/*");
      bean.setOrder(Ordered.LOWEST_PRECEDENCE - 100);
      return bean;
    }
  }
}
