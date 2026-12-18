package org.shp.document.api;

import jakarta.servlet.http.HttpServletRequest;
import java.util.LinkedHashMap;
import java.util.Map;
import org.shp.authz.Principal;
import org.shp.document.app.UploadCompleteService;
import org.shp.document.app.UploadService;
import org.shp.document.domain.EncounterLookup;
import org.shp.events.audit.AuditActions;
import org.shp.web.auth.IdentityInterceptor;
import org.shp.web.authz.AuditContext;
import org.shp.web.authz.RequireShpAuthz;
import org.shp.web.errors.ShpException;
import org.shp.web.precondition.PreconditionInterceptor;
import org.shp.web.precondition.RequireIdempotencyKey;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/** D1 {@code POST /api/v1/documents/uploads}: start an upload and receive a signed link. */
@RestController
public class DocumentUploadController {
  private final UploadService service;
  private final UploadCompleteService completeService;
  private final EncounterLookup encounterLookup;

  public DocumentUploadController(
      UploadService service,
      UploadCompleteService completeService,
      EncounterLookup encounterLookup) {
    this.service = service;
    this.completeService = completeService;
    this.encounterLookup = encounterLookup;
  }

  /**
   * 201 with the ids and the upload link, or 200 when the same Idempotency-Key and body repeat an
   * earlier request (same ids, new link). The Care check and the audit of the decision belong to
   * {@code @RequireShpAuthz}; the file checks (415, 413, 400) run before any link is signed.
   */
  @PostMapping(value = "/api/v1/documents/uploads", produces = MediaType.APPLICATION_JSON_VALUE)
  @RequireIdempotencyKey
  @RequireShpAuthz(resource = "Document", action = "upload", context = "uploadFacts")
  public ResponseEntity<Map<String, Object>> start(HttpServletRequest request) {
    Principal principal = IdentityInterceptor.principal(request);
    UploadRequest body = UploadRequest.from(request);

    if (body.encounterId() != null) {
      var authentication = SecurityContextHolder.getContext().getAuthentication();

      if (!(authentication instanceof JwtAuthenticationToken jwt)) {
        throw new ShpException("forbidden");
      }

      encounterLookup.requirePatient(
          body.encounterId(), body.patientId(), jwt.getToken().getTokenValue());
    }
    var result =
        service.start(
            new UploadService.Command(
                principal.subject(),
                PreconditionInterceptor.idempotencyKey(request),
                body.hash(),
                body.patientId(),
                body.encounterId(),
                body.type(),
                body.title(),
                body.description(),
                body.fileName(),
                body.contentType(),
                body.size(),
                body.sha256(),
                UploadRequest.EXTENSIONS.get(body.contentType())));

    Map<String, Object> upload = new LinkedHashMap<>();
    upload.put("method", "PUT");
    upload.put("url", result.link().url());
    upload.put(
        "headers", Map.of("x-ms-blob-type", "BlockBlob", "Content-Type", result.contentType()));
    upload.put("expiresAt", result.link().expiresAt().toString());
    Map<String, Object> out = new LinkedHashMap<>();
    out.put("uploadId", result.uploadId().toString());
    out.put("documentId", result.documentId().toString());
    out.put("upload", upload);
    return ResponseEntity.status(result.replayed() ? HttpStatus.OK : HttpStatus.CREATED)
        .header("Cache-Control", "no-store")
        .body(out);
  }

  /**
   * D2: verify the uploaded object and move it to scanning. {@code @RequireShpAuthz} applies the
   * upload rule to the patient of the session; only the upload creator may then complete it.
   */
  @PostMapping(
      value = "/api/v1/documents/uploads/{uploadId}/complete",
      produces = MediaType.APPLICATION_JSON_VALUE)
  @RequireShpAuthz(resource = "Document", action = "upload", context = "completeUploadFacts")
  public ResponseEntity<Map<String, Object>> complete(
      @PathVariable("uploadId") String uploadId, HttpServletRequest request) {

    Principal principal = IdentityInterceptor.principal(request);
    UploadCompleteService.Result result;
    try {
      result =
          completeService.complete(
              CompleteUploadFactsResolver.uploadId(uploadId), principal.subject());
    } catch (ShpException e) {
      if ("forbidden".equals(e.info().code())) {
        AuditContext.outcome(request, AuditActions.ERROR); // not the creator: nothing was accessed
      }
      throw e;
    }

    return ResponseEntity.status(HttpStatus.ACCEPTED)
        .header("Cache-Control", "no-store")
        .body(
            Map.of(
                "documentId", result.documentId(),
                "state", result.state()));
  }
}
