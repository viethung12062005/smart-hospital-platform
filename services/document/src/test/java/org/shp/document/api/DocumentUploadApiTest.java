package org.shp.document.api;

import static org.assertj.core.api.Assertions.assertThat;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.shp.document.domain.BlobStore;
import org.shp.document.domain.CareLookup;
import org.shp.document.domain.DocumentFileValidator;
import org.shp.document.domain.EncounterLookup;
import org.shp.document.domain.SignedUrl;
import org.shp.security.ShpAuthProperties;
import org.shp.security.ShpJwt;
import org.shp.web.auth.IdentityLink;
import org.shp.web.auth.IdentityLinkClient;
import org.shp.web.errors.ShpException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.core.env.Environment;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mongodb.MongoDBContainer;
import org.testcontainers.utility.DockerImageName;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** D1 through the real controller, authorization matrix and MongoDB (synthetic identities). */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {"shp.auth.authority=https://idp.test/realms/shp", "shp.auth.audience=shp-api"})
@Import(DocumentUploadApiTest.Fakes.class)
@Testcontainers
class DocumentUploadApiTest {
  @Container @ServiceConnection
  static final MongoDBContainer DB =
      new MongoDBContainer(
              DockerImageName.parse(System.getenv().getOrDefault("SHP_TEST_MONGO_IMAGE", "mongo:8"))
                  .asCompatibleSubstituteFor("mongo"))
          .withEnv("GLIBC_TUNABLES", "glibc.pthread.rseq=1")
          .withReplicaSet();

  static final byte[] KEY =
      "test-only-signing-key-32-bytes-minimum!!".getBytes(StandardCharsets.UTF_8);
  static final String PATIENT = "0192f8a4-6c1e-7b2a-9f00-1a2b3c4d5e01";
  static final String DOCTOR = "0192f8a4-6c1e-7b2a-9f00-1a2b3c4d5e02";
  static final String NURSE = "0192f8a4-6c1e-7b2a-9f00-1a2b3c4d5e11";
  static final String HASH = "9f86d081884c7d659a2feaa0c55ad015a3bf4f1b2b0b822cd15d6c15b0f00a08";
  static final ObjectMapper JSON = new ObjectMapper();
  static final Map<String, IdentityLink> LINKS = new ConcurrentHashMap<>();
  static final Set<String> CARE = ConcurrentHashMap.newKeySet();

  record FakeBlob(byte[] content, String contentType) {}

  static final Map<String, FakeBlob> BLOBS = new ConcurrentHashMap<>();

  static final String ENCOUNTER = "0192f8a4-6c1e-7b2a-9f00-1a2b3c4d5e21";

  static final String OTHER_PATIENT = "0192f8a4-6c1e-7b2a-9f00-1a2b3c4d5e22";

  static final Map<String, String> ENCOUNTER_PATIENTS = new ConcurrentHashMap<>();

  static final java.util.concurrent.atomic.AtomicInteger ENCOUNTER_CALLS =
      new java.util.concurrent.atomic.AtomicInteger();

  static volatile String encounterError;
  static volatile String encounterCallerToken;

  @TestConfiguration
  static class Fakes {
    @Bean
    @Primary
    IdentityLinkClient testLinks() {
      return subject -> Optional.ofNullable(LINKS.get(subject));
    }

    @Bean
    @Primary
    EncounterLookup testEncounterLookup() {
      return (encounter, patient, callerToken) -> {
        ENCOUNTER_CALLS.incrementAndGet();
        encounterCallerToken = callerToken;

        if (encounterError != null) {
          throw new ShpException(encounterError);
        }

        if (!patient.toString().equals(ENCOUNTER_PATIENTS.get(encounter.toString()))) {
          throw new ShpException("validation-failed");
        }
      };
    }

    @Bean
    @Primary
    CareLookup testCare() {
      return (practitioner, patient) -> CARE.contains(practitioner + "|" + patient);
    }

    @Bean
    @Primary
    BlobStore testBlobs() {
      return new BlobStore() {
        public void put(String c, String p, byte[] d, String t) {
          BLOBS.put(c + "/" + p, new FakeBlob(d.clone(), t));
        }

        public byte[] get(String c, String p) {
          FakeBlob blob = BLOBS.get(c + "/" + p);
          if (blob == null) {
            throw new BlobNotFoundException(c, p);
          }
          return blob.content().clone();
        }

        public Optional<BlobInfo> stat(String c, String p) {
          return Optional.ofNullable(BLOBS.get(c + "/" + p))
              .map(b -> new BlobInfo(b.content().length, b.contentType()));
        }

        public boolean delete(String c, String p) {
          return BLOBS.remove(c + "/" + p) != null;
        }

        public SignedUrl uploadUrl(String c, String p, String contentType) {
          return new SignedUrl(
              "https://blob.test/" + c + "/" + p + "?sig=test", Instant.now().plusSeconds(600));
        }

        public SignedUrl downloadUrl(String c, String p, String f, java.time.Duration ttl) {
          return new SignedUrl("https://blob.test/" + p, Instant.now().plus(ttl));
        }

        public SignedUrl downloadUrl(String c, String p, String f) {
          throw new UnsupportedOperationException();
        }
      };
    }

    @Bean
    JwtDecoder testJwtDecoder(ShpAuthProperties props, Clock clock) {
      var d =
          NimbusJwtDecoder.withSecretKey(new SecretKeySpec(KEY, "HmacSHA256"))
              .macAlgorithm(MacAlgorithm.HS256)
              .build();
      d.setJwtValidator(ShpJwt.validator(props, clock));
      return d;
    }
  }

  @Autowired Environment env;
  @Autowired MongoTemplate mongo;
  @Autowired com.mongodb.client.MongoClient client;

  @BeforeEach
  void reset() {
    ENCOUNTER_PATIENTS.clear();
    ENCOUNTER_CALLS.set(0);
    encounterError = null;
    encounterCallerToken = null;
    BLOBS.clear();
    LINKS.clear();
    CARE.clear();
    LINKS.put("doc", new IdentityLink("Practitioner", DOCTOR, false));
    LINKS.put("nurse-1", new IdentityLink("Practitioner", NURSE, false));
    LINKS.put("pat-a", new IdentityLink("Patient", PATIENT, false));
    mongo.dropCollection("document_references");
    mongo.dropCollection("upload_sessions");
    mongo.dropCollection("idempotency_keys");
    // Keep the TTL index: only the documents go.
    mongo.getCollection("upload_quota_guards").deleteMany(new org.bson.Document());
  }

  static String token(String role, String subject) {
    try {
      Instant now = Instant.now();
      var claims =
          new JWTClaimsSet.Builder()
              .issuer("https://idp.test/realms/shp")
              .subject(subject)
              .audience("shp-api")
              .claim("roles", List.of(role))
              .claim("amr", List.of("mfa"))
              .issueTime(Date.from(now.minusSeconds(60)))
              .notBeforeTime(Date.from(now.minusSeconds(60)))
              .expirationTime(Date.from(now.plusSeconds(600)));
      var jwt = new SignedJWT(new JWSHeader(JWSAlgorithm.HS256), claims.build());
      jwt.sign(new MACSigner(KEY));
      return jwt.serialize();
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }

  HttpResponse<String> post(String bearer, String idempotencyKey, String body) throws Exception {
    var b =
        HttpRequest.newBuilder(
                URI.create(
                    "http://localhost:"
                        + env.getProperty("local.server.port")
                        + "/api/v1/documents/uploads"))
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body));
    if (idempotencyKey != null) {
      b.header("Idempotency-Key", idempotencyKey);
    }
    if (bearer != null) {
      b.header("Authorization", "Bearer " + bearer);
    }
    try (var c = HttpClient.newHttpClient()) {
      return c.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }
  }

  static String body(String contentType, String size) {
    return UploadRequestTest.json(contentType, size, "11502-2", "synthetic.pdf");
  }

  static JsonNode json(HttpResponse<String> r) {
    return JSON.readTree(r.body());
  }

  @Test
  void aDoctorWithCareGets201AndTheDocumentIsPending() throws Exception {
    CARE.add(DOCTOR + "|" + PATIENT);
    var r = post(token("doctor", "doc"), "key-0000001", body("application/pdf", "482113"));
    assertThat(r.statusCode()).isEqualTo(201);
    var j = json(r);
    assertThat(j.get("upload").get("method").asString()).isEqualTo("PUT");
    var headers = j.get("upload").get("headers");
    assertThat(headers.get("Content-Type").asString()).isEqualTo("application/pdf");
    assertThat(headers.has("x-ms-blob-type")).isFalse();
    var doc =
        mongo.findById(
            j.get("documentId").asString(), org.bson.Document.class, "document_references");
    assertThat(doc.get("processing", org.bson.Document.class).getString("state"))
        .isEqualTo("pending-upload");
    assertThat(doc.get("resource", org.bson.Document.class).getString("docStatus"))
        .isEqualTo("preliminary");
  }

  @Test
  void aNurseNeedsNoCare() throws Exception {
    var r = post(token("nurse", "nurse-1"), "key-0000002", body("image/png", "1000"));
    assertThat(r.statusCode()).isEqualTo(201);
  }

  @Test
  void theSameKeyReturnsTheSameDocumentId() throws Exception {
    var first = post(token("nurse", "nurse-1"), "key-0000003", body("application/pdf", "10"));
    var again = post(token("nurse", "nurse-1"), "key-0000003", body("application/pdf", "10"));
    assertThat(json(again).get("documentId").asString())
        .isEqualTo(json(first).get("documentId").asString());
    assertThat(json(again).get("uploadId").asString())
        .isEqualTo(json(first).get("uploadId").asString());
    assertThat(mongo.getCollection("document_references").countDocuments()).isEqualTo(1);
  }

  @Test
  void replayAfterUploadSessionExpiryDoesNotIssueAnotherWriteLink() throws Exception {
    String caller = token("nurse", "nurse-1");
    String requestBody = body("application/pdf", "10");
    String key = "expired-replay-key";

    var first = post(caller, key, requestBody);
    assertThat(first.statusCode()).isEqualTo(201);

    String uploadId = json(first).get("uploadId").asString();

    mongo.updateFirst(
        org.springframework.data.mongodb.core.query.Query.query(
            org.springframework.data.mongodb.core.query.Criteria.where("_id").is(uploadId)),
        new org.springframework.data.mongodb.core.query.Update()
            .set("expiresAt", Date.from(Instant.now().minusSeconds(60))),
        "upload_sessions");

    var replay = post(caller, key, requestBody);

    assertThat(replay.statusCode()).isEqualTo(409);
    assertThat(mongo.getCollection("document_references").countDocuments()).isEqualTo(1);
  }

  @Test
  void replayAfterSessionWasDeletedDoesNotCreateAnotherSession() throws Exception {
    String caller = token("nurse", "nurse-1");
    String requestBody = body("application/pdf", "10");
    String key = "deleted-session-replay-key";

    var first = post(caller, key, requestBody);
    assertThat(first.statusCode()).isEqualTo(201);

    String uploadId = json(first).get("uploadId").asString();

    mongo.remove(
        org.springframework.data.mongodb.core.query.Query.query(
            org.springframework.data.mongodb.core.query.Criteria.where("_id").is(uploadId)),
        "upload_sessions");

    var replay = post(caller, key, requestBody);

    assertThat(replay.statusCode()).isEqualTo(409);
    assertThat(mongo.getCollection("upload_sessions").countDocuments()).isZero();
    assertThat(mongo.getCollection("document_references").countDocuments()).isEqualTo(1);
  }

  @Test
  void concurrentUploadsMustNotExceedThirtyPerUserPerHour() throws Exception {
    String caller = token("nurse", "nurse-1");
    String requestBody = body("application/pdf", "10");

    for (int i = 0; i < 29; i++) {
      var response = post(caller, "quota-seed-" + i, requestBody);
      assertThat(response.statusCode()).isEqualTo(201);
    }

    var ready = new java.util.concurrent.CountDownLatch(2);
    var start = new java.util.concurrent.CountDownLatch(1);

    try (var executor = java.util.concurrent.Executors.newFixedThreadPool(2)) {

      java.util.concurrent.Callable<Integer> first =
          () -> {
            ready.countDown();
            if (!start.await(10, java.util.concurrent.TimeUnit.SECONDS)) {
              throw new IllegalStateException("Start barrier timeout");
            }
            return post(caller, "quota-concurrent-a", requestBody).statusCode();
          };

      java.util.concurrent.Callable<Integer> second =
          () -> {
            ready.countDown();
            if (!start.await(10, java.util.concurrent.TimeUnit.SECONDS)) {
              throw new IllegalStateException("Start barrier timeout");
            }
            return post(caller, "quota-concurrent-b", requestBody).statusCode();
          };

      var a = executor.submit(first);
      var b = executor.submit(second);

      assertThat(ready.await(10, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
      start.countDown();

      int statusA = a.get(30, java.util.concurrent.TimeUnit.SECONDS);
      int statusB = b.get(30, java.util.concurrent.TimeUnit.SECONDS);

      assertThat(List.of(statusA, statusB)).containsExactlyInAnyOrder(201, 429);
    }

    assertThat(mongo.getCollection("document_references").countDocuments()).isEqualTo(30);
  }

  /** Fails without the guard: the upload would not wait for the other transaction. */
  @Test
  void anUploadIsRefusedWhileAnotherTransactionHoldsTheQuotaGuard() throws Exception {
    String caller = token("nurse", "nurse-1");
    String requestBody = body("application/pdf", "10");
    var guards = mongo.getCollection("upload_quota_guards");

    try (var other = client.startSession()) {
      other.startTransaction();
      guards.insertOne(
          other,
          new org.bson.Document("_id", "nurse-1")
              .append("version", 1L)
              .append("updatedAt", new Date()));

      var refused = post(caller, "quota-guard-held", requestBody);
      assertThat(refused.statusCode()).isEqualTo(429);
      assertThat(refused.headers().firstValue("Retry-After")).contains("1");
      assertThat(mongo.getCollection("document_references").countDocuments()).isZero();
      assertThat(mongo.getCollection("idempotency_keys").countDocuments()).isZero();
      other.abortTransaction();
    }

    assertThat(post(caller, "quota-guard-held", requestBody).statusCode()).isEqualTo(201);
    var guard = guards.find().first();
    assertThat(guard.getString("_id")).isEqualTo("nurse-1");
    assertThat(guard.getLong("version")).isEqualTo(1L);
    assertThat(guard.getDate("updatedAt")).isNotNull();
  }

  @Test
  void theQuotaGuardExpiresADayAfterTheLastUpload() {
    assertThat(mongo.getCollection("upload_quota_guards").listIndexes())
        .anySatisfy(index -> {
          assertThat(index.get("key", org.bson.Document.class)).containsOnlyKeys("updatedAt");
          assertThat(((Number) index.get("expireAfterSeconds")).longValue()).isEqualTo(86400L);
        });
  }

  @Test
  void replayAfterTheSessionWasCompletedIsAConflict() throws Exception {
    String caller = token("nurse", "nurse-1");
    String requestBody = body("application/pdf", "10");
    assertThat(post(caller, "completed-session", requestBody).statusCode()).isEqualTo(201);
    mongo.updateMulti(
        new org.springframework.data.mongodb.core.query.Query(),
        new org.springframework.data.mongodb.core.query.Update().set("state", "completed"),
        "upload_sessions");

    var replay = post(caller, "completed-session", requestBody);

    assertThat(replay.statusCode()).isEqualTo(409);
    assertThat(json(replay).get("code").asString()).isEqualTo("invalid-state-transition");
  }

  @Test
  void replayDoesNotConsumeAdditionalUploadQuota() throws Exception {
    String caller = token("nurse", "nurse-1");
    String requestBody = body("application/pdf", "10");

    String originalDocumentId = null;

    for (int i = 0; i < 30; i++) {
      var response = post(caller, "quota-replay-" + i, requestBody);
      assertThat(response.statusCode()).isEqualTo(201);

      if (i == 0) {
        originalDocumentId = json(response).get("documentId").asString();
      }
    }

    var replay = post(caller, "quota-replay-0", requestBody);

    assertThat(replay.statusCode()).isEqualTo(200);
    assertThat(json(replay).get("documentId").asString()).isEqualTo(originalDocumentId);

    var overLimit = post(caller, "quota-replay-31", requestBody);

    assertThat(overLimit.statusCode()).isEqualTo(429);
    assertThat(mongo.getCollection("document_references").countDocuments()).isEqualTo(30);
  }

  @Test
  void aReplayAfterReleaseNeverSignsAWriteLinkForTheReleasedFile() throws Exception {
    var first = post(token("nurse", "nurse-1"), "key-0000011", body("application/pdf", "10"));
    String id = json(first).get("documentId").asString();
    String uploadPath = storedDocument(id).get("blob", org.bson.Document.class).getString("path");
    mongo.updateFirst(
        org.springframework.data.mongodb.core.query.Query.query(
            org.springframework.data.mongodb.core.query.Criteria.where("_id").is(id)),
        new org.springframework.data.mongodb.core.query.Update()
            .set("processing.state", "available")
            .set("blob.path", "released/only/path.pdf")
            .set("blob.uploadPath", uploadPath),
        "document_references");

    var again = post(token("nurse", "nurse-1"), "key-0000011", body("application/pdf", "10"));

    assertThat(json(again).get("upload").get("url").asString())
        .contains("/" + uploadPath + "?")
        .doesNotContain("released/only");
  }

  @Test
  void theSameKeyWithAnotherBodyIs422() throws Exception {
    post(token("nurse", "nurse-1"), "key-0000004", body("application/pdf", "10"));
    var r = post(token("nurse", "nurse-1"), "key-0000004", body("application/pdf", "11"));
    assertThat(r.statusCode()).isEqualTo(422);
  }

  @Test
  void aMissingKeyIs428() throws Exception {
    assertThat(post(token("nurse", "nurse-1"), null, body("application/pdf", "10")).statusCode())
        .isEqualTo(428);
  }

  @Test
  void anotherFileTypeIs415AndATooLargeFileIs413() throws Exception {
    assertThat(
            post(token("nurse", "nurse-1"), "key-0000005", body("application/zip", "10"))
                .statusCode())
        .isEqualTo(415);
    assertThat(
            post(token("nurse", "nurse-1"), "key-0000006", body("application/pdf", "20971521"))
                .statusCode())
        .isEqualTo(413);
    assertThat(mongo.getCollection("document_references").countDocuments()).isZero();
  }

  @Test
  void aBadBodyIs400() throws Exception {
    assertThat(post(token("nurse", "nurse-1"), "key-0000007", "{}").statusCode()).isEqualTo(400);
  }

  @Test
  void aDoctorWithoutCareIs403AndNothingIsCreated() throws Exception {
    var r = post(token("doctor", "doc"), "key-0000008", body("application/pdf", "10"));
    assertThat(r.statusCode()).isEqualTo(403);
    assertThat(json(r).get("code").asString()).isEqualTo("no-care-relationship");
    assertThat(mongo.getCollection("document_references").countDocuments()).isZero();
  }

  @Test
  void aPatientAndAnAnonymousCallerAreRefused() throws Exception {
    assertThat(
            post(token("patient", "pat-a"), "key-0000009", body("application/pdf", "10"))
                .statusCode())
        .isEqualTo(403);
    assertThat(post(null, "key-0000010", body("application/pdf", "10")).statusCode())
        .isEqualTo(401);
  }

  private static String bodyWithEncounter() {
    String body = body("application/pdf", "10");
    return body.substring(0, body.lastIndexOf('}')) + ",\"encounterId\":\"" + ENCOUNTER + "\"}";
  }

  private void assertNoUploadCreated() {
    assertThat(mongo.getCollection("document_references").countDocuments()).isZero();

    assertThat(mongo.getCollection("upload_sessions").countDocuments()).isZero();

    assertThat(mongo.getCollection("idempotency_keys").countDocuments()).isZero();
  }

  @Test
  void anUploadWithoutEncounterDoesNotCallClinical() throws Exception {
    var response =
        post(token("nurse", "nurse-1"), "encounter-none-key", body("application/pdf", "10"));

    assertThat(response.statusCode()).isEqualTo(201);
    assertThat(ENCOUNTER_CALLS.get()).isZero();
  }

  @Test
  void anEncounterOfTheSamePatientIsAccepted() throws Exception {
    ENCOUNTER_PATIENTS.put(ENCOUNTER, PATIENT);

    String caller = token("nurse", "nurse-1");

    var response = post(caller, "encounter-valid-key", bodyWithEncounter());

    assertThat(response.statusCode()).isEqualTo(201);
    assertThat(ENCOUNTER_CALLS.get()).isEqualTo(1);
    assertThat(encounterCallerToken).isEqualTo(caller);

    var doc = storedDocument(json(response).get("documentId").asString());

    assertThat(doc.get("search", org.bson.Document.class).getString("encounterId"))
        .isEqualTo(ENCOUNTER);
  }

  @Test
  void anEncounterOfAnotherPatientIsRejectedBeforeCreation() throws Exception {

    ENCOUNTER_PATIENTS.put(ENCOUNTER, OTHER_PATIENT);

    var response = post(token("nurse", "nurse-1"), "encounter-mismatch-key", bodyWithEncounter());

    assertThat(response.statusCode()).isEqualTo(400);
    assertThat(json(response).get("code").asString()).isEqualTo("validation-failed");

    assertNoUploadCreated();
  }

  @Test
  void anUnknownEncounterIsRejectedBeforeCreation() throws Exception {
    var response = post(token("nurse", "nurse-1"), "encounter-unknown-key", bodyWithEncounter());

    assertThat(response.statusCode()).isEqualTo(400);

    assertNoUploadCreated();
  }

  @Test
  void anEncounterReadRefusalCreatesNothing() throws Exception {
    CARE.add(DOCTOR + "|" + PATIENT);
    encounterError = "forbidden";

    var response = post(token("doctor", "doc"), "encounter-forbidden-key", bodyWithEncounter());

    assertThat(response.statusCode()).isEqualTo(403);

    assertNoUploadCreated();
  }

  @Test
  void encounterLookupFailureFailsClosed() throws Exception {
    encounterError = "dependency-unavailable";

    var response =
        post(token("nurse", "nurse-1"), "encounter-unavailable-key", bodyWithEncounter());

    assertThat(response.statusCode()).isEqualTo(503);
    assertThat(json(response).get("code").asString()).isEqualTo("dependency-unavailable");

    assertNoUploadCreated();
  }

  @Test
  void aDoctorWithoutCareCannotReachEncounterLookup() throws Exception {

    var response = post(token("doctor", "doc"), "encounter-no-care-key", bodyWithEncounter());

    assertThat(response.statusCode()).isEqualTo(403);
    assertThat(ENCOUNTER_CALLS.get()).isZero();

    assertNoUploadCreated();
  }

  @Test
  void replayWithAValidEncounterReturnsTheSameDocument() throws Exception {

    ENCOUNTER_PATIENTS.put(ENCOUNTER, PATIENT);

    String caller = token("nurse", "nurse-1");

    var first = post(caller, "encounter-replay-key", bodyWithEncounter());

    var again = post(caller, "encounter-replay-key", bodyWithEncounter());

    assertThat(first.statusCode()).isEqualTo(201);
    assertThat(again.statusCode()).isEqualTo(200);

    assertThat(json(again).get("documentId").asString())
        .isEqualTo(json(first).get("documentId").asString());

    assertThat(json(again).get("uploadId").asString())
        .isEqualTo(json(first).get("uploadId").asString());

    assertThat(mongo.getCollection("document_references").countDocuments()).isEqualTo(1);

    assertThat(mongo.getCollection("upload_sessions").countDocuments()).isEqualTo(1);
  }

  private static final byte[] COMPLETE_PDF =
      "%PDF-1.7\nSynthetic document\n%%EOF".getBytes(StandardCharsets.US_ASCII);

  private record StartedUpload(String uploadId, String documentId, String blobKey) {}

  private StartedUpload startForComplete(byte[] declaredContent) throws Exception {

    String requestBody =
        body("application/pdf", String.valueOf(declaredContent.length))
            .replace(HASH, DocumentFileValidator.sha256(declaredContent));

    var response = post(token("nurse", "nurse-1"), "complete-test-key", requestBody);

    assertThat(response.statusCode()).isEqualTo(201);

    String uploadId = json(response).get("uploadId").asString();
    String documentId = json(response).get("documentId").asString();

    var doc = storedDocument(documentId);
    var blob = doc.get("blob", org.bson.Document.class);

    return new StartedUpload(
        uploadId, documentId, blob.getString("container") + "/" + blob.getString("path"));
  }

  private HttpResponse<String> complete(String uploadId, String bearer) throws Exception {

    var request =
        HttpRequest.newBuilder(
                URI.create(
                    "http://localhost:"
                        + env.getProperty("local.server.port")
                        + "/api/v1/documents/uploads/"
                        + uploadId
                        + "/complete"))
            .POST(HttpRequest.BodyPublishers.noBody());

    if (bearer != null) {
      request.header("Authorization", "Bearer " + bearer);
    }

    try (var client = HttpClient.newHttpClient()) {
      return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }
  }

  private org.bson.Document storedDocument(String id) {
    return mongo.findById(id, org.bson.Document.class, "document_references");
  }

  private String processingState(String id) {
    return storedDocument(id).get("processing", org.bson.Document.class).getString("state");
  }

  private String sessionState(String id) {
    return mongo.findById(id, org.bson.Document.class, "upload_sessions").getString("state");
  }

  @Test
  void validUploadCompletesWith202() throws Exception {
    var upload = startForComplete(COMPLETE_PDF);

    BLOBS.put(upload.blobKey(), new FakeBlob(COMPLETE_PDF, "application/pdf"));

    var response = complete(upload.uploadId(), token("nurse", "nurse-1"));

    assertThat(response.statusCode()).isEqualTo(202);
    assertThat(json(response).get("documentId").asString()).isEqualTo(upload.documentId());
    assertThat(json(response).get("state").asString()).isEqualTo("scanning");

    assertThat(processingState(upload.documentId())).isEqualTo("scanning");
    assertThat(sessionState(upload.uploadId())).isEqualTo("completed");
    assertThat(BLOBS).containsKey(upload.blobKey());
    // SHA-1 (base64) of the verified bytes: the FHIR Attachment.hash that D3 returns.
    assertThat(
            storedDocument(upload.documentId())
                .get("blob", org.bson.Document.class)
                .getString("sha1"))
        .isEqualTo(
            java.util.Base64.getEncoder()
                .encodeToString(
                    java.security.MessageDigest.getInstance("SHA-1").digest(COMPLETE_PDF)));

    assertThat(
            storedDocument(upload.documentId())
                .get("resource", org.bson.Document.class)
                .getString("docStatus"))
        .isEqualTo("preliminary");
  }

  @Test
  void missingBlobReturns422() throws Exception {
    var upload = startForComplete(COMPLETE_PDF);

    var response = complete(upload.uploadId(), token("nurse", "nurse-1"));

    assertThat(response.statusCode()).isEqualTo(422);
    assertThat(json(response).get("code").asString()).isEqualTo("upload-incomplete");

    assertThat(processingState(upload.documentId())).isEqualTo("pending-upload");
    assertThat(sessionState(upload.uploadId())).isEqualTo("open");
  }

  @Test
  void wrongSizeReturns422AndDeletesBlob() throws Exception {
    var upload = startForComplete(COMPLETE_PDF);

    BLOBS.put(upload.blobKey(), new FakeBlob(new byte[] {1, 2, 3}, "application/pdf"));

    var response = complete(upload.uploadId(), token("nurse", "nurse-1"));

    assertRejectedUpload(upload, response);
  }

  @Test
  void wrongHashReturns422AndDeletesBlob() throws Exception {
    var upload = startForComplete(COMPLETE_PDF);

    byte[] changed = COMPLETE_PDF.clone();
    changed[changed.length - 1] ^= 1;

    BLOBS.put(upload.blobKey(), new FakeBlob(changed, "application/pdf"));

    var response = complete(upload.uploadId(), token("nurse", "nurse-1"));

    assertRejectedUpload(upload, response);
  }

  @Test
  void executableRenamedToPdfIsRejectedAfterSignatureCheck() throws Exception {

    byte[] executable = {0x4D, 0x5A, 0x00, 0x00};

    // The declared size and hash both match.
    // Only the actual file signature is invalid.
    var upload = startForComplete(executable);

    BLOBS.put(upload.blobKey(), new FakeBlob(executable, "application/pdf"));

    var response = complete(upload.uploadId(), token("nurse", "nurse-1"));

    assertRejectedUpload(upload, response);
  }

  private void assertRejectedUpload(StartedUpload upload, HttpResponse<String> response) {

    assertThat(response.statusCode()).isEqualTo(422);
    assertThat(json(response).get("code").asString()).isEqualTo("upload-incomplete");
    assertThat(BLOBS).doesNotContainKey(upload.blobKey());
    assertThat(processingState(upload.documentId())).isEqualTo("pending-upload");
    assertThat(sessionState(upload.uploadId())).isEqualTo("open");
  }

  @Test
  void completingTwiceReturns409() throws Exception {
    var upload = startForComplete(COMPLETE_PDF);

    BLOBS.put(upload.blobKey(), new FakeBlob(COMPLETE_PDF, "application/pdf"));

    String bearer = token("nurse", "nurse-1");

    assertThat(complete(upload.uploadId(), bearer).statusCode()).isEqualTo(202);
    assertThat(complete(upload.uploadId(), bearer).statusCode()).isEqualTo(409);
  }

  @Test
  void anotherUserCannotCompleteUpload() throws Exception {
    var upload = startForComplete(COMPLETE_PDF);

    BLOBS.put(upload.blobKey(), new FakeBlob(COMPLETE_PDF, "application/pdf"));

    CARE.add(DOCTOR + "|" + PATIENT);

    var response = complete(upload.uploadId(), token("doctor", "doc"));

    assertThat(response.statusCode()).isEqualTo(403);
    assertThat(processingState(upload.documentId())).isEqualTo("pending-upload");
    assertThat(BLOBS).containsKey(upload.blobKey());
  }

  @Test
  void aDoctorWhoLostCareCannotCompleteTheirUpload() throws Exception {
    CARE.add(DOCTOR + "|" + PATIENT);
    var started = post(token("doctor", "doc"), "complete-care-key", body("application/pdf", "10"));
    assertThat(started.statusCode()).isEqualTo(201);
    String uploadId = json(started).get("uploadId").asString();
    CARE.clear();

    var response = complete(uploadId, token("doctor", "doc"));

    assertThat(response.statusCode()).isEqualTo(403);
    assertThat(json(response).get("code").asString()).isEqualTo("no-care-relationship");
    assertThat(sessionState(uploadId)).isEqualTo("open");
  }

  @Test
  void anonymousCompleteReturns401() throws Exception {
    var upload = startForComplete(COMPLETE_PDF);

    assertThat(complete(upload.uploadId(), null).statusCode()).isEqualTo(401);
  }

  @Test
  void expiredSessionReturns409() throws Exception {
    var upload = startForComplete(COMPLETE_PDF);

    mongo.updateFirst(
        org.springframework.data.mongodb.core.query.Query.query(
            org.springframework.data.mongodb.core.query.Criteria.where("_id")
                .is(upload.uploadId())),
        new org.springframework.data.mongodb.core.query.Update().set("state", "expired"),
        "upload_sessions");

    var response = complete(upload.uploadId(), token("nurse", "nurse-1"));

    assertThat(response.statusCode()).isEqualTo(409);
  }

  @Test
  void unknownUploadReturns404() throws Exception {
    var response = complete("0192f8a4-6c1e-7b2a-9f00-1a2b3c4d5eff", token("nurse", "nurse-1"));

    assertThat(response.statusCode()).isEqualTo(404);
  }

  @Test
  void concurrentCompleteAllowsOnlyOneSuccess() throws Exception {
    var upload = startForComplete(COMPLETE_PDF);

    BLOBS.put(upload.blobKey(), new FakeBlob(COMPLETE_PDF, "application/pdf"));

    String bearer = token("nurse", "nurse-1");

    var ready = new java.util.concurrent.CountDownLatch(2);
    var start = new java.util.concurrent.CountDownLatch(1);

    try (var executor = java.util.concurrent.Executors.newFixedThreadPool(2)) {

      java.util.concurrent.Callable<Integer> task =
          () -> {
            ready.countDown();
            if (!start.await(10, java.util.concurrent.TimeUnit.SECONDS)) {
              throw new IllegalStateException("Start timeout");
            }

            return complete(upload.uploadId(), bearer).statusCode();
          };

      var first = executor.submit(task);
      var second = executor.submit(task);

      assertThat(ready.await(10, java.util.concurrent.TimeUnit.SECONDS)).isTrue();

      start.countDown();

      int firstStatus = first.get(30, java.util.concurrent.TimeUnit.SECONDS);

      int secondStatus = second.get(30, java.util.concurrent.TimeUnit.SECONDS);

      assertThat(List.of(firstStatus, secondStatus)).containsExactlyInAnyOrder(202, 409);
    }

    assertThat(processingState(upload.documentId())).isEqualTo("scanning");

    assertThat(sessionState(upload.uploadId())).isEqualTo("completed");

    assertThat(BLOBS).containsKey(upload.blobKey());
  }

  @Test
  void sessionPastExpiryTimestampReturns409() throws Exception {
    var upload = startForComplete(COMPLETE_PDF);

    BLOBS.put(upload.blobKey(), new FakeBlob(COMPLETE_PDF, "application/pdf"));

    // Disable the TTL index for this test so MongoDB
    // cannot delete the expired session before the API reads it.
    mongo.indexOps("upload_sessions").getIndexInfo().stream()
        .filter(index -> index.getExpireAfter().isPresent())
        .forEach(index -> mongo.indexOps("upload_sessions").dropIndex(index.getName()));

    mongo.updateFirst(
        org.springframework.data.mongodb.core.query.Query.query(
            org.springframework.data.mongodb.core.query.Criteria.where("_id")
                .is(upload.uploadId())),
        new org.springframework.data.mongodb.core.query.Update()
            .set("expiresAt", Date.from(Instant.now().minusSeconds(60))),
        "upload_sessions");

    assertThat(sessionState(upload.uploadId())).isEqualTo("open");

    var response = complete(upload.uploadId(), token("nurse", "nurse-1"));

    assertThat(response.statusCode()).isEqualTo(409);

    assertThat(json(response).get("code").asString()).isEqualTo("invalid-state-transition");

    assertThat(processingState(upload.documentId())).isEqualTo("pending-upload");

    assertThat(BLOBS).containsKey(upload.blobKey());
  }

  @Test
  void malformedUploadIdReturns400() throws Exception {
    var response = complete("invalid-upload-id", token("nurse", "nurse-1"));

    assertThat(response.statusCode()).isEqualTo(400);

    assertThat(json(response).get("code").asString()).isEqualTo("validation-failed");
  }
}
