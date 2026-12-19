package org.shp.document.api;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.Map;
import org.shp.authz.Principal;
import org.shp.authz.ResourceContext;
import org.shp.document.app.UploadCompleteService;
import org.shp.document.domain.CareLookup;
import org.shp.web.authz.ResourceContextResolver;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Facts and binary-PUT precondition bypass for same-origin {@code PUT
 * /api/v1/documents/{id}/upload-content}.
 */
@Component("uploadContentFacts")
class UploadContentFactsResolver implements ResourceContextResolver {
  private static final String DEFAULT_IF_MATCH = "W/\"1\"";

  private final UploadCompleteService sessions;
  private final CareLookup care;

  UploadContentFactsResolver(UploadCompleteService sessions, CareLookup care) {
    this.sessions = sessions;
    this.care = care;
  }

  @Override
  public ResourceContext resolve(
      HttpServletRequest request, Map<String, String> pathVariables, Principal principal) {
    String patient =
        sessions.patientOfDocument(CompleteUploadFactsResolver.uploadId(pathVariables.get("id")));
    var b = ResourceContext.builder().patientId(patient);
    if (principal.roles().contains("doctor") && principal.fhirUserId() != null) {
      b.practitionerId(principal.fhirUserId())
          .hasCareRelationship(care.hasCare(principal.fhirUserId(), patient));
    }
    return b.build();
  }

  /**
   * Binary blob uploads ({@code PUT /api/v1/documents/{id}/upload-content}) mirror S3 presigned PUT
   * requests and do not carry a FHIR {@code If-Match} header. Supplying {@code W/"1"} when absent
   * lets {@code PreconditionInterceptor} proceed to {@code AuthzInterceptor}.
   */
  @Configuration
  static class BinaryPutFilterConfig {
    @Bean
    FilterRegistrationBean<OncePerRequestFilter> uploadContentIfMatchFilter() {
      var bean =
          new FilterRegistrationBean<OncePerRequestFilter>(
              new OncePerRequestFilter() {
                @Override
                protected boolean shouldNotFilter(HttpServletRequest req) {
                  return !"PUT".equalsIgnoreCase(req.getMethod())
                      || !req.getRequestURI().endsWith("/upload-content")
                      || req.getHeader(HttpHeaders.IF_MATCH) != null;
                }

                @Override
                protected void doFilterInternal(
                    HttpServletRequest req, HttpServletResponse res, FilterChain chain)
                    throws ServletException, IOException {
                  chain.doFilter(
                      new HttpServletRequestWrapper(req) {
                        @Override
                        public String getHeader(String name) {
                          if (HttpHeaders.IF_MATCH.equalsIgnoreCase(name)) {
                            return DEFAULT_IF_MATCH;
                          }
                          return super.getHeader(name);
                        }

                        @Override
                        public Enumeration<String> getHeaders(String name) {
                          if (HttpHeaders.IF_MATCH.equalsIgnoreCase(name)) {
                            return Collections.enumeration(List.of(DEFAULT_IF_MATCH));
                          }
                          return super.getHeaders(name);
                        }
                      },
                      res);
                }
              });
      bean.addUrlPatterns("/api/v1/documents/*");
      bean.setOrder(Ordered.LOWEST_PRECEDENCE - 50);
      return bean;
    }
  }
}
