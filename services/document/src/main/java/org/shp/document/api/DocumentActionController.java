package org.shp.document.api;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.io.InputStream;
import java.util.LinkedHashMap;
import java.util.Map;
import org.shp.authz.Principal;
import org.shp.document.app.DocumentActionService;
import org.shp.document.app.DocumentResources;
import org.shp.events.CloudEvents;
import org.shp.events.audit.AuditActions;
import org.shp.fhir.FhirJson;
import org.shp.web.auth.IdentityInterceptor;
import org.shp.web.authz.AuditContext;
import org.shp.web.authz.RequireShpAuthz;
import org.shp.web.errors.ErrorCatalog;
import org.shp.web.errors.ErrorWriter;
import org.shp.web.errors.ShpException;
import org.shp.web.precondition.ETags;
import org.shp.web.precondition.PreconditionInterceptor;
import org.springframework.core.io.InputStreamResource;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;

/**
 * D5 {@code POST /api/v1/documents/{id}/download-url}, D6 {@code POST
 * /api/v1/documents/{id}/release} and D7 {@code PUT /fhir/DocumentReference/{id}} (10 §3). D5 uses
 * the matrix action {@code download} (as D3); D6 and D7 use {@code release}, the only write rule of
 * the Document resource (doctor with Care). Every decision is audited by the interceptor.
 */
@RestController
public class DocumentActionController {
  private static final MediaType FHIR = MediaType.parseMediaType(FhirJson.MEDIA_TYPE);
  private static final int MAX_BODY_BYTES = 4 * 1024;
  private static final int MAX_TEXT = 500;
  private static final String ATTR_CONTENT_LINK_REFUSED = "shp.document.contentLinkRefused";

  private final DocumentActionService actions;

  public DocumentActionController(DocumentActionService actions) {
    this.actions = actions;
  }

  @PostMapping(
      value = "/api/v1/documents/{id}/download-url",
      produces = MediaType.APPLICATION_JSON_VALUE)
  @RequireShpAuthz(resource = "Document", action = "download", context = "documentFacts")
  public ResponseEntity<Map<String, Object>> downloadUrl(
      @PathVariable("id") String id, HttpServletRequest request) {
    Principal principal = IdentityInterceptor.principal(request);
    DocumentActionService.Download download;
    try {
      download = actions.downloadLink(id, principal.subject());
    } catch (ShpException e) {
      AuditContext.outcome(request, AuditActions.ERROR); // no link was issued
      throw e;
    }
    Map<String, Object> out = new LinkedHashMap<>();
    out.put("url", download.link().url());
    out.put("expiresAt", download.link().expiresAt().toString());
    out.put("fileName", download.fileName());
    out.put("contentType", download.contentType());
    return ResponseEntity.ok().header(HttpHeaders.CACHE_CONTROL, "no-store").body(out);
  }

  /**
   * Same-origin document download stream ({@code GET /api/v1/documents/{id}/content}): enforces the
   * exact {@code Document/download} authorization matrix and audit trail as {@code download-url},
   * verifies the tamper-proof 5-minute signed expiry bound to document and user, and streams the
   * blob directly with {@code Cache-Control: no-store}.
   */
  @GetMapping(value = "/api/v1/documents/{id}/content")
  @RequireShpAuthz(resource = "Document", action = "download", context = "documentFacts")
  public ResponseEntity<Resource> content(
      @PathVariable("id") String id,
      @RequestParam(name = "exp", required = false) String exp,
      @RequestParam(name = "sig", required = false) String sig,
      HttpServletRequest request) {
    Principal principal = IdentityInterceptor.principal(request);
    DocumentActionService.StreamedContent content;
    try {
      content = actions.openContent(id, principal.subject(), exp, sig);
    } catch (ShpException e) {
      if ("forbidden".equals(e.info().code())) {
        request.setAttribute(ATTR_CONTENT_LINK_REFUSED, Boolean.TRUE);
      }
      AuditContext.outcome(request, AuditActions.ERROR);
      throw e;
    }
    String safeFileName = content.fileName().replaceAll("[\"\\\\\r\n]", "_");
    Resource body = new InputStreamResource(content.stream());
    var builder =
        ResponseEntity.ok()
            .contentType(MediaType.parseMediaType(content.contentType()))
            .header(
                HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + safeFileName + "\"")
            .header(HttpHeaders.CACHE_CONTROL, "no-store");
    if (content.size() >= 0) {
      builder = builder.contentLength(content.size());
    }
    return builder.body(body);
  }

  @PostMapping(
      value = "/api/v1/documents/{id}/release",
      produces = MediaType.APPLICATION_JSON_VALUE)
  @RequireShpAuthz(resource = "Document", action = "release", context = "documentFacts")
  public ResponseEntity<Map<String, Object>> release(
      @PathVariable("id") String id, HttpServletRequest request) {
    Principal principal = IdentityInterceptor.principal(request);
    JsonNode body = body(request, false);
    String note = body == null ? null : text(body, "note");
    var releasedAt = actions.release(id, principal.subject(), note);
    return ResponseEntity.ok()
        .header(HttpHeaders.CACHE_CONTROL, "no-store")
        .body(
            Map.of(
                "documentId", id, "releasedToPatient", true, "releasedAt", releasedAt.toString()));
  }

  /**
   * The body is a {@code DocumentReference} whose {@code status} is {@code entered-in-error}; the
   * optional string {@code reason} is kept with the document. Nothing else is read from it.
   */
  @PutMapping(value = "/fhir/DocumentReference/{id}")
  @RequireShpAuthz(resource = "Document", action = "release", context = "documentFacts")
  public ResponseEntity<String> enterInError(
      @PathVariable("id") String id, HttpServletRequest request) {
    Principal principal = IdentityInterceptor.principal(request);
    JsonNode body = body(request, true);
    JsonNode status = body.get("status");
    if (status == null
        || !status.isString()
        || !DocumentActionService.ENTERED_IN_ERROR.equals(status.asString())) {
      throw new ShpException("validation-failed", "status must be entered-in-error.");
    }
    org.bson.Document stored;
    try {
      stored =
          actions.enterInError(
              id,
              principal.subject(),
              text(body, "reason"),
              PreconditionInterceptor.expectedVersion(request));
    } catch (ShpException e) {
      if ("forbidden".equals(e.info().code())) {
        AuditContext.outcome(request, AuditActions.ERROR); // not the uploader: nothing changed
      }
      throw e;
    }
    return ResponseEntity.ok()
        .contentType(FHIR)
        .header(HttpHeaders.ETAG, ETags.format(stored.get("versionId", Number.class).longValue()))
        .header(HttpHeaders.CACHE_CONTROL, "no-store")
        .body(FhirJson.serialize(DocumentResources.toResource(stored)));
  }

  /**
   * Same refusals as D3 (10 §D3, 07 §4): a doctor who only lacks care is told to break the glass,
   * and a Patient who may not download is told 404 so the existence of an unreleased document is
   * not revealed. A refused release or correction stays 403.
   */
  @ExceptionHandler(ShpException.class)
  void refused(ShpException ex, HttpServletRequest request, HttpServletResponse response)
      throws IOException {
    String code = ex.info().code();
    boolean isDownload =
        request.getRequestURI().endsWith("/download-url")
            || request.getRequestURI().endsWith("/content");
    if (isDownload && "no-care-relationship".equals(code)) {
      code = "break-glass-required";
    } else if (isDownload
        && "forbidden".equals(code)
        && !Boolean.TRUE.equals(request.getAttribute(ATTR_CONTENT_LINK_REFUSED))
        && IdentityInterceptor.principal(request).roles().contains("patient")) {
      code = "not-found";
    }
    boolean unchanged = code.equals(ex.info().code());
    ErrorWriter.write(
        request,
        response,
        ErrorCatalog.get(code),
        unchanged ? ex.detail() : null,
        unchanged ? ex.retryAfter() : null);
  }

  private static String text(JsonNode json, String name) {
    JsonNode v = json.get(name);
    if (v == null || v.isNull()) {
      return null;
    }
    if (!v.isString() || v.asString().length() > MAX_TEXT) {
      throw new ShpException(
          "validation-failed", name + " must be text of at most 500 characters.");
    }
    return v.asString().isBlank() ? null : v.asString();
  }

  private static JsonNode body(HttpServletRequest request, boolean required) {
    try (InputStream in = request.getInputStream()) {
      byte[] bytes = in.readNBytes(MAX_BODY_BYTES + 1);
      if (bytes.length == 0 && !required) {
        return null;
      }
      JsonNode json = bytes.length > MAX_BODY_BYTES ? null : CloudEvents.JSON.readTree(bytes);
      if (json == null || !json.isObject()) {
        throw new ShpException("validation-failed");
      }
      return json;
    } catch (JacksonException | IOException e) {
      throw new ShpException("validation-failed");
    }
  }
}
