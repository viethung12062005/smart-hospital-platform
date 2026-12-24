package org.shp.document.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Date;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.bson.Document;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.shp.authz.AuthorizationEngine;
import org.shp.authz.AuthzMatrix;
import org.shp.data.mongo.MongoIdempotency;
import org.shp.data.mongo.MongoOutbox;
import org.shp.document.app.DocumentActionService;
import org.shp.document.app.DocumentReadService;
import org.shp.document.app.UploadCompleteService;
import org.shp.document.app.UploadService;
import org.shp.document.config.BlobStoreProperties;
import org.shp.document.domain.BlobStore;
import org.shp.document.domain.CareLookup;
import org.shp.document.domain.EncounterLookup;
import org.shp.document.domain.SignedUrl;
import org.shp.document.infra.S3BlobStore;
import org.shp.events.audit.AuditActions;
import org.shp.events.audit.AuditRecord;
import org.shp.events.audit.InMemoryAuditSink;
import org.shp.security.ShpJwt;
import org.shp.web.auth.IdentityInterceptor;
import org.shp.web.auth.IdentityLink;
import org.shp.web.auth.IdentityResolver;
import org.shp.web.authz.AuthzInterceptor;
import org.shp.web.errors.ShpException;
import org.shp.web.errors.ShpExceptionHandler;
import org.shp.web.precondition.PreconditionInterceptor;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.http.MediaType;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;
import tools.jackson.databind.ObjectMapper;

/**
 * Container-free MVC and controller tests covering S3 upload headers, same-origin proxy upload and
 * download streaming endpoints, and internal clinician document visibility.
 */
class DocumentProxyAndInternalVisibilityUnitTest {
  private static final Instant NOW = Instant.parse("2026-12-01T08:00:00Z");
  private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
  private static final String PATIENT = "0192f8a4-6c1e-7b2a-9f00-1a2b3c4d5e01";
  private static final String DOCTOR = "0192f8a4-6c1e-7b2a-9f00-1a2b3c4d5e02";
  private static final String NURSE = "0192f8a4-6c1e-7b2a-9f00-1a2b3c4d5e11";
  private static final byte[] PDF_BYTES =
      "%PDF-1.4\nsame-origin proxy payload\n%%EOF\n".getBytes(StandardCharsets.UTF_8);
  private static final ObjectMapper JSON = new ObjectMapper();

  private final Map<String, Document> docs = new ConcurrentHashMap<>();
  private final Map<String, Document> sessions = new ConcurrentHashMap<>();
  private final Map<String, byte[]> blobsMap = new ConcurrentHashMap<>();
  private final InMemoryAuditSink audit = new InMemoryAuditSink();

  private MongoTemplate mongo;
  private MockMvc mvc;
  private boolean doctorHasCare;

  @BeforeEach
  void setUp() {
    docs.clear();
    sessions.clear();
    blobsMap.clear();
    audit.clear();
    doctorHasCare = false;
    SecurityContextHolder.clearContext();

    mongo = mock(MongoTemplate.class);
    when(mongo.findById(any(), eq(Document.class), eq("document_references")))
        .thenAnswer(inv -> docs.get(inv.getArgument(0)));
    when(mongo.findById(any(), eq(Document.class), eq("upload_sessions")))
        .thenAnswer(inv -> sessions.get(inv.getArgument(0)));
    when(mongo.findOne(any(Query.class), eq(Document.class), eq("upload_sessions")))
        .thenAnswer(inv -> {
          String q = inv.getArgument(0, Query.class).getQueryObject().toJson();
          return sessions.values().stream()
              .filter(s -> q.contains(s.getString("documentId")))
              .findFirst()
              .orElse(null);
        });
    when(mongo.insert(any(Document.class), eq("document_references")))
        .thenAnswer(inv -> {
          Document d = inv.getArgument(0);
          docs.put(d.getString("_id"), d);
          return d;
        });
    when(mongo.insert(any(Document.class), eq("upload_sessions")))
        .thenAnswer(inv -> {
          Document s = inv.getArgument(0);
          sessions.put(s.getString("_id"), s);
          return s;
        });

    TransactionTemplate tx =
        new TransactionTemplate() {
          @Override
          public <T> T execute(TransactionCallback<T> action) {
            TransactionStatus status = new SimpleTransactionStatus();
            return action.doInTransaction(status);
          }
        };

    BlobStore blobStore =
        new BlobStore() {
          @Override
          public void put(String c, String p, byte[] d, String t) {
            blobsMap.put(c + "/" + p, d.clone());
          }

          @Override
          public byte[] get(String c, String p) {
            byte[] data = blobsMap.get(c + "/" + p);
            if (data == null) throw new BlobNotFoundException(c, p);
            return data.clone();
          }

          @Override
          public Optional<BlobInfo> stat(String c, String p) {
            return Optional.ofNullable(blobsMap.get(c + "/" + p))
                .map(b -> new BlobInfo(b.length, "application/pdf"));
          }

          @Override
          public boolean delete(String c, String p) {
            return blobsMap.remove(c + "/" + p) != null;
          }

          @Override
          public SignedUrl uploadUrl(String c, String p, String contentType) {
            return new SignedUrl("https://s3.test/" + p, NOW.plus(Duration.ofMinutes(10)));
          }

          @Override
          public SignedUrl downloadUrl(String c, String p, String f) {
            return downloadUrl(c, p, f, Duration.ofMinutes(5));
          }

          @Override
          public SignedUrl downloadUrl(String c, String p, String f, Duration ttl) {
            return new SignedUrl("https://s3.test/" + p, NOW.plus(ttl));
          }
        };

    MongoIdempotency idempotency = mock(MongoIdempotency.class);
    when(idempotency.claim(any(), any(), any(), any()))
        .thenAnswer(inv ->
            new MongoIdempotency.Claim(
                UUID.fromString("0192f8a4-6c1e-7b2a-9f00-000000000099"), false));

    var proxyProps = new BlobStoreProperties("documents", "quarantine", "kb", true);
    var uploadService = new UploadService(mongo, tx, idempotency, blobStore, proxyProps, CLOCK);
    var completeService = new UploadCompleteService(mongo, tx, blobStore, CLOCK);
    var actionService =
        new DocumentActionService(mongo, tx, blobStore, mock(MongoOutbox.class), CLOCK, proxyProps);
    var readService = new DocumentReadService(mongo);
    CareLookup care = (prac, pat) -> doctorHasCare && DOCTOR.equals(prac) && PATIENT.equals(pat);

    var uploadController =
        new DocumentUploadController(
            uploadService, completeService, mock(EncounterLookup.class), blobStore);
    var actionController = new DocumentActionController(actionService);

    var facts = new StaticListableBeanFactory();
    facts.addBean("uploadFacts", new UploadFactsResolver(care));
    facts.addBean("completeUploadFacts", new CompleteUploadFactsResolver(completeService, care));
    facts.addBean("uploadContentFacts", new UploadContentFactsResolver(completeService, care));
    facts.addBean("documentFacts", new DocumentReadFacts().documentFacts(readService, care, CLOCK));

    Map<String, IdentityLink> links =
        Map.of(
            "nurse-1", new IdentityLink("Practitioner", NURSE, false),
            "nurse-2",
                new IdentityLink("Practitioner", "0192f8a4-6c1e-7b2a-9f00-1a2b3c4d5e99", false),
            "doc", new IdentityLink("Practitioner", DOCTOR, false),
            "pat-a", new IdentityLink("Patient", PATIENT, false));
    var resolver = new IdentityResolver(sub -> Optional.ofNullable(links.get(sub)), CLOCK);
    var engine = new AuthorizationEngine(AuthzMatrix.loadEmbedded(), CLOCK);

    var binaryPutFilter =
        new UploadContentFactsResolver.BinaryPutFilterConfig()
            .uploadContentIfMatchFilter()
            .getFilter();

    mvc =
        MockMvcBuilders.standaloneSetup(uploadController, actionController)
            .setControllerAdvice(new ShpExceptionHandler())
            .addFilter(binaryPutFilter)
            .addInterceptors(
                new IdentityInterceptor(resolver),
                new PreconditionInterceptor(),
                new AuthzInterceptor(engine, audit, CLOCK, "document", facts))
            .build();
  }

  private static void authenticateAs(String subject, String role) {
    Jwt jwt =
        Jwt.withTokenValue("tok-" + subject)
            .header("alg", "HS256")
            .subject(subject)
            .claim("roles", List.of(role))
            .claim("amr", List.of("mfa"))
            .issuedAt(NOW.minusSeconds(10))
            .expiresAt(NOW.plusSeconds(300))
            .build();
    var auth = ShpJwt.authenticationConverter().convert(jwt);
    SecurityContextHolder.getContext().setAuthentication(auth);
  }

  @Test
  void s3BlobStoreHeadersNeverIncludeAzureBlockBlobHeader() {
    var s3 = new S3BlobStore(mock(S3Client.class), mock(S3Presigner.class));
    assertThat(s3.uploadHeaders("application/pdf"))
        .containsExactlyEntriesOf(Map.of("Content-Type", "application/pdf"))
        .doesNotContainKey("x-ms-blob-type");
  }

  @Test
  void sameOriginUploadAndDownloadStreamingEnforceAuthzAndStreamBytes() throws Exception {
    String sha256 =
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(PDF_BYTES));
    String d1Body =
        "{\"patientId\":\""
            + PATIENT
            + "\",\"type\":\"11502-2\",\"title\":\"Lab PDF\",\"fileName\":\"lab.pdf\","
            + "\"contentType\":\"application/pdf\",\"size\":"
            + PDF_BYTES.length
            + ",\"sha256\":\""
            + sha256
            + "\"}";

    // 1. D1 returns same-origin upload-content URL and only Content-Type header
    authenticateAs("nurse-1", "nurse");
    String d1Resp =
        mvc.perform(
                post("/api/v1/documents/uploads")
                    .header("Idempotency-Key", "idem-proxy-001")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(d1Body))
            .andExpect(status().isCreated())
            .andReturn()
            .getResponse()
            .getContentAsString();
    var d1Json = JSON.readTree(d1Resp);
    String docId = d1Json.get("documentId").asString();
    String uploadUrl = d1Json.get("upload").get("url").asString();
    assertThat(uploadUrl).isEqualTo("/api/v1/documents/" + docId + "/upload-content");
    assertThat(d1Json.get("upload").get("headers").has("x-ms-blob-type")).isFalse();
    assertThat(d1Json.get("upload").get("headers").get("Content-Type").asString())
        .isEqualTo("application/pdf");

    // 2. Non-creator nurse gets 403; wrong Content-Type gets 415; oversize gets 413
    authenticateAs("nurse-2", "nurse");
    mvc.perform(put(uploadUrl).contentType(MediaType.APPLICATION_PDF).content(PDF_BYTES))
        .andExpect(status().isForbidden());

    authenticateAs("nurse-1", "nurse");
    mvc.perform(put(uploadUrl).contentType(MediaType.IMAGE_PNG).content(PDF_BYTES))
        .andExpect(status().isUnsupportedMediaType());
    mvc.perform(
            put(uploadUrl)
                .contentType(MediaType.APPLICATION_PDF)
                .content(new byte[PDF_BYTES.length + 10]))
        .andExpect(status().is(413));

    // 3. Creator streams raw bytes via PUT /upload-content without If-Match header
    audit.clear();
    mvc.perform(put(uploadUrl).contentType(MediaType.APPLICATION_PDF).content(PDF_BYTES))
        .andExpect(status().isOk())
        .andExpect(header().string("Cache-Control", "no-store"));
    assertThat(audit.records())
        .hasSize(1)
        .extracting(AuditRecord::action, AuditRecord::outcome, AuditRecord::resource)
        .containsExactly(
            org.assertj.core.groups.Tuple.tuple(
                AuditActions.CREATE, AuditActions.SUCCESS, "Document/" + docId));

    String storedPath = docs.get(docId).get("blob", Document.class).getString("path");
    assertThat(blobsMap.get("documents/" + storedPath)).isEqualTo(PDF_BYTES);

    // Move document to available state to test D5 + GET /content streaming
    docs.get(docId).put("processing", new Document("state", "available"));

    // 4. D5 returns signed same-origin /api/v1/documents/{id}/content?exp=...&sig=...
    String d5Resp =
        mvc.perform(post("/api/v1/documents/" + docId + "/download-url"))
            .andExpect(status().isOk())
            .andReturn()
            .getResponse()
            .getContentAsString();
    String nurseContentUrl = JSON.readTree(d5Resp).get("url").asString();
    assertThat(nurseContentUrl)
        .startsWith("/api/v1/documents/" + docId + "/content?exp=")
        .contains("&sig=");

    // 5. Patient on unreleased doc gets 404; doctor without care gets 403 break-glass-required
    authenticateAs("pat-a", "patient");
    mvc.perform(get(nurseContentUrl)).andExpect(status().isNotFound());

    authenticateAs("doc", "doctor");
    String noCareBody =
        mvc.perform(get(nurseContentUrl))
            .andExpect(status().isForbidden())
            .andReturn()
            .getResponse()
            .getContentAsString();
    assertThat(noCareBody).contains("break-glass-required");

    // 6. Doctor with Care cannot reuse nurse's link (403); requesting their own link streams exact
    // bytes synchronously with Cache-Control: no-store and emits exactly one audit event
    doctorHasCare = true;
    mvc.perform(get(nurseContentUrl)).andExpect(status().isForbidden());

    String docD5Resp =
        mvc.perform(post("/api/v1/documents/" + docId + "/download-url"))
            .andExpect(status().isOk())
            .andReturn()
            .getResponse()
            .getContentAsString();
    String docContentUrl = JSON.readTree(docD5Resp).get("url").asString();
    audit.clear();
    byte[] downloaded =
        mvc.perform(get(docContentUrl))
            .andExpect(status().isOk())
            .andExpect(header().string("Cache-Control", "no-store"))
            .andExpect(header().string("Content-Type", "application/pdf"))
            .andReturn()
            .getResponse()
            .getContentAsByteArray();
    assertThat(downloaded).isEqualTo(PDF_BYTES);
    assertThat(audit.records())
        .hasSize(1)
        .extracting(AuditRecord::action, AuditRecord::outcome, AuditRecord::resource)
        .containsExactly(
            org.assertj.core.groups.Tuple.tuple(
                AuditActions.DOWNLOAD_URL, AuditActions.SUCCESS, "Document/" + docId + "?exp&sig"));
  }

  @Test
  void
      internalDocumentControllerIncludesAvailableUnreleasedAndExcludesNonAvailableOrEnteredInError() {
    MongoTemplate mockMongo = mock(MongoTemplate.class);
    Document unreleased =
        new Document("_id", "doc-unreleased")
            .append("patientId", PATIENT)
            .append("processing", new Document("state", "available"))
            .append("releasedToPatient", false)
            .append(
                "resource",
                new Document("description", "Unreleased lab").append("status", "current"))
            .append("search", new Document("type", "11502-2"))
            .append("createdAt", Date.from(NOW));
    when(mockMongo.find(any(Query.class), eq(Document.class), eq("document_references")))
        .thenReturn(List.of(unreleased));

    var internal = new InternalDocumentController(mockMongo, mock(BlobStore.class));

    var defaultListing = internal.list(PATIENT, 50);
    assertThat(defaultListing.items()).hasSize(1);
    assertThat(defaultListing.items().getFirst().id()).isEqualTo("doc-unreleased");

    var captor = ArgumentCaptor.forClass(Query.class);
    org.mockito.Mockito.verify(mockMongo)
        .find(captor.capture(), eq(Document.class), eq("document_references"));
    Document defaultQuery = captor.getValue().getQueryObject();
    assertThat(defaultQuery.getString("patientId")).isEqualTo(PATIENT);
    assertThat(defaultQuery.getString("processing.state")).isEqualTo("available");
    assertThat(defaultQuery.containsKey("releasedToPatient")).isFalse();
    assertThat(defaultQuery.get("resource.status", Document.class).getString("$ne"))
        .isEqualTo("entered-in-error");

    internal.list(PATIENT, 50, true);
    org.mockito.Mockito.verify(mockMongo, org.mockito.Mockito.times(2))
        .find(captor.capture(), eq(Document.class), eq("document_references"));
    Document releasedQuery = captor.getValue().getQueryObject();
    assertThat(releasedQuery.getBoolean("releasedToPatient")).isTrue();

    assertThatThrownBy(() ->
            new UploadCompleteService(
                    mockMongo, mock(TransactionTemplate.class), mock(BlobStore.class), CLOCK)
                .uploadContent(
                    "missing",
                    "nurse-1",
                    "application/pdf",
                    4,
                    new ByteArrayInputStream(new byte[4])))
        .isInstanceOf(ShpException.class);
  }
}
