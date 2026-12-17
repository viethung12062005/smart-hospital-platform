package org.shp.document.api;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.bson.Document;
import org.shp.authz.Principal;
import org.shp.document.app.DocumentReadService;
import org.shp.document.app.DocumentResources;
import org.shp.events.audit.AuditActions;
import org.shp.fhir.FhirJson;
import org.shp.fhir.search.PageToken;
import org.shp.fhir.search.PageTokens;
import org.shp.fhir.search.SearchBundles;
import org.shp.fhir.search.SearchParser;
import org.shp.fhir.search.SearchQuery;
import org.shp.web.auth.IdentityInterceptor;
import org.shp.web.authz.AuditContext;
import org.shp.web.authz.RequireShpAuthz;
import org.shp.web.errors.ErrorCatalog;
import org.shp.web.errors.ErrorWriter;
import org.shp.web.errors.ShpException;
import org.shp.web.precondition.ETags;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.support.ServletUriComponentsBuilder;

/** D3 {@code GET /fhir/DocumentReference/{id}} and D4 {@code GET /fhir/DocumentReference}. */
@RestController
public class DocumentReadController {
  private static final MediaType FHIR = MediaType.parseMediaType(FhirJson.MEDIA_TYPE);
  private static final int MAX_COUNT = 100;
  private static final String KEY_ID = "_id";
  private static final String BY_ID_PREFIX = "/fhir/DocumentReference/";

  private final DocumentReadService documents;
  private final PageTokens pageTokens;
  private final SearchParser parser = SearchParser.standard();

  public DocumentReadController(DocumentReadService documents, PageTokens pageTokens) {
    this.documents = documents;
    this.pageTokens = pageTokens;
  }

  /** Metadata only. What a refused caller sees is decided by {@link #refused}. */
  @GetMapping(BY_ID_PREFIX + "{id}")
  @RequireShpAuthz(
      resource = "Document",
      action = "download",
      auditAction = "read",
      context = "documentFacts")
  public ResponseEntity<String> read(@PathVariable("id") String id, HttpServletRequest request) {
    Principal principal = IdentityInterceptor.principal(request);
    Document stored = documents.find(id).orElseThrow(() -> new ShpException("not-found"));
    if (!DocumentReadService.visibleTo(stored, principal.subject())) {
      AuditContext.outcome(request, AuditActions.ERROR); // nothing was disclosed
      throw new ShpException("not-found");
    }
    var resource = DocumentResources.toResource(stored);
    return ResponseEntity.ok()
        .contentType(FHIR)
        .header(HttpHeaders.ETAG, ETags.format(stored.get("versionId", Number.class).longValue()))
        .header(HttpHeaders.CACHE_CONTROL, "no-store")
        .body(FhirJson.serialize(resource));
  }

  @GetMapping("/fhir/DocumentReference")
  @RequireShpAuthz(
      resource = "Document",
      action = "download",
      auditAction = "search",
      context = "documentQueryFacts")
  public ResponseEntity<String> search(HttpServletRequest request) {
    Principal principal = IdentityInterceptor.principal(request);
    Map<String, List<String>> params =
        new LinkedHashMap<>(SearchParser.fromServlet(request.getParameterMap()));
    // The effective patient, so that the query, the page token and the links all agree.
    params.put("patient", List.of(DocumentReadFacts.searchPatient(request, principal)));
    SearchQuery query = parser.parse("DocumentReference", params);
    // The parser clamps _count above the maximum; 07 §4 says outside 1..100 is a 400.
    if (params.containsKey("_count")
        && Integer.parseInt(params.get("_count").getFirst()) > MAX_COUNT) {
      throw new ShpException("validation-failed");
    }
    var page =
        documents.search(
            query, afterId(query), principal.roles().contains("patient"), principal.subject());
    String next =
        page.nextAfterId() == null
            ? null
            : pageTokens.encode(query, List.of(new PageToken.Key(KEY_ID, page.nextAfterId())));
    String base =
        ServletUriComponentsBuilder.fromRequestUri(request).replaceQuery(null).toUriString();
    var bundle =
        SearchBundles.searchset(
            base, params, page.items().stream().map(DocumentResources::toResource).toList(), next);
    return ResponseEntity.ok()
        .contentType(FHIR)
        .header(HttpHeaders.CACHE_CONTROL, "no-store")
        .body(FhirJson.serialize(bundle));
  }

  /**
   * A doctor who only lacks care is told to break the glass (07 §4, 15 §5). Any other refusal of a
   * read by id is 404, so the existence of a document is not revealed. The interceptor has audited
   * the decision before this runs.
   */
  @ExceptionHandler(ShpException.class)
  void refused(ShpException ex, HttpServletRequest request, HttpServletResponse response)
      throws IOException {
    String code = ex.info().code();
    boolean byId = request.getRequestURI().startsWith(request.getContextPath() + BY_ID_PREFIX);
    if ("no-care-relationship".equals(code)) {
      code = "break-glass-required";
    } else if (byId && "forbidden".equals(code)) {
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

  private String afterId(SearchQuery query) {
    if (query.pageToken() == null) {
      return null;
    }
    PageToken token = pageTokens.decode(query.pageToken(), query);
    if (token.keyset().size() != 1 || !KEY_ID.equals(token.keyset().getFirst().name())) {
      throw new ShpException("validation-failed");
    }
    return token.keyset().getFirst().value();
  }
}
