package org.shp.audit.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.shp.audit.TamperedBlobs.records;

import com.azure.storage.blob.BlobContainerClient;
import com.azure.storage.blob.BlobServiceClientBuilder;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.Optional;
import javax.crypto.spec.SecretKeySpec;
import org.bson.Document;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.shp.audit.AuditTestContainers;
import org.shp.audit.TamperedBlobs;
import org.shp.audit.app.AuditIntegrityCheck;
import org.shp.audit.infra.AuditIntegrityStore;
import org.shp.audit.infra.WormAuditLog;
import org.shp.security.ShpAuthProperties;
import org.shp.security.ShpJwt;
import org.shp.web.auth.IdentityLink;
import org.shp.web.auth.IdentityLinkClient;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.core.env.Environment;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mongodb.MongoDBContainer;

/**
 * A4 {@code GET /api/v1/audit/integrity} over real HTTP, MongoDB and Azurite (synthetic
 * identities): DPO and Admin read the result of the latest check, everybody else is refused and the
 * refusal is audited (matrix rules AUDIT-READ-DPO, AUDIT-READ-ADM).
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {
      "shp.auth.authority=https://idp.test/realms/shp",
      "shp.auth.audience=shp-api",
      "shp.audit-blob.container=audit-api",
      "shp.audit-blob.instance=api-0",
      "shp.audit-blob.create-container-if-missing=true",
      // The test starts each check itself.
      "shp.audit-integrity.initial-delay=1h",
      "shp.audit-integrity.write-grace=1ms"
    })
@Import(AuditIntegrityApiTest.Auth.class)
@Testcontainers
class AuditIntegrityApiTest {

  @Container @ServiceConnection static final MongoDBContainer DB = AuditTestContainers.mongo();
  @Container static final GenericContainer<?> AZURITE = AuditTestContainers.azurite();

  private static final String PATH = "/api/v1/audit/integrity";

  // A random signing key per run.
  private static final byte[] KEY = randomKey();

  @DynamicPropertySource
  static void blob(DynamicPropertyRegistry registry) {
    registry.add(
        "shp.audit-blob.connection-string", () -> AuditTestContainers.connectionString(AZURITE));
  }

  @TestConfiguration
  static class Auth {
    @Bean
    @Primary
    IdentityLinkClient testLinks() {
      return subject ->
          Optional.of(
              new IdentityLink("Practitioner", "0192f8a4-6c1e-7b2a-9f00-1a2b3c4d5e11", false));
    }

    @Bean
    JwtDecoder testJwtDecoder(ShpAuthProperties props, Clock clock) {
      var decoder =
          NimbusJwtDecoder.withSecretKey(new SecretKeySpec(KEY, "HmacSHA256"))
              .macAlgorithm(MacAlgorithm.HS256)
              .build();
      decoder.setJwtValidator(ShpJwt.validator(props, clock));
      return decoder;
    }
  }

  @Autowired Environment env;
  @Autowired MongoTemplate mongo;
  @Autowired AuditIntegrityCheck check;

  private BlobContainerClient container;

  @BeforeEach
  void emptyStores() {
    container =
        new BlobServiceClientBuilder()
            .connectionString(AuditTestContainers.connectionString(AZURITE))
            .buildClient()
            .getBlobContainerClient("audit-api");
    container.createIfNotExists();
    container.listBlobs().forEach(b -> container.getBlobClient(b.getName()).delete());
    mongo.remove(new Query(), AuditIntegrityStore.RESULT);
    mongo.remove(new Query(), AuditIntegrityStore.ANCHOR);
    mongo.remove(new Query(), "outbox");
  }

  @Test
  void beforeTheFirstCheckThereIsNoResult() throws Exception {
    assertThat(get("dpo").statusCode()).isEqualTo(404);
  }

  @Test
  void dpoAndAdminReadWhereTheChainBroke() throws Exception {
    var log = new WormAuditLog(container, "api-0", Clock.systemUTC());
    var first = log.append(records("a", 1));
    var second = log.append(records("b", 1));
    var third = log.append(records("c", 1));
    check.run();

    var intact = get("dpo");
    assertThat(intact.statusCode()).isEqualTo(200);
    assertThat(intact.body()).contains("\"status\":\"ok\"", "\"batches\":3", "\"breaks\":[]");

    TamperedBlobs.alter(container, first.blobName());
    container.getBlobClient(second.blobName()).delete();
    check.run();

    for (String role : List.of("dpo", "admin")) {
      var broken = get(role);
      assertThat(broken.statusCode()).as(role).isEqualTo(200);
      assertThat(broken.body())
          .contains(
              "\"status\":\"broken\"",
              "\"breakCount\":2",
              "\"type\":\"content-mismatch\"",
              "\"blob\":\"" + first.blobName() + "\"",
              "\"type\":\"missing-batch\"",
              "\"blob\":\"" + second.blobName() + "\"",
              "\"relatedBlob\":\"" + third.blobName() + "\"")
          .doesNotContain("eventId");
    }
  }

  @Test
  void otherRolesAreRefusedAndEveryDecisionIsAudited() throws Exception {
    for (String role : List.of("patient", "doctor", "nurse")) {
      assertThat(get(role).statusCode()).as(role).isEqualTo(403);
    }
    assertThat(audits("denied")).isEqualTo(3);

    check.run();
    assertThat(get("dpo").statusCode()).isEqualTo(200);
    assertThat(get("admin").statusCode()).isEqualTo(200);
    assertThat(audits("success")).isEqualTo(2);
  }

  @Test
  void withoutATokenItIs401() throws Exception {
    assertThat(get(null).statusCode()).isEqualTo(401);
  }

  private long audits(String outcome) {
    return mongo
        .find(
            Query.query(Criteria.where("eventType").is("shp.audit.recorded.v1")),
            Document.class,
            "outbox")
        .stream()
        .map(d -> d.get("payload", Document.class).get("data", Document.class))
        .filter(d -> outcome.equals(d.getString("outcome")))
        .count();
  }

  private HttpResponse<String> get(String role) throws Exception {
    var request =
        HttpRequest.newBuilder(
            URI.create("http://localhost:" + env.getProperty("local.server.port") + PATH));
    if (role != null) {
      request.header("Authorization", "Bearer " + token(role));
    }
    try (var client = HttpClient.newHttpClient()) {
      return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }
  }

  private static String token(String role) throws Exception {
    Instant now = Instant.now();
    var claims =
        new JWTClaimsSet.Builder()
            .issuer("https://idp.test/realms/shp")
            .subject("sub-" + role)
            .audience("shp-api")
            .claim("roles", List.of(role))
            .claim("amr", List.of("mfa"))
            .issueTime(Date.from(now.minusSeconds(60)))
            .notBeforeTime(Date.from(now.minusSeconds(60)))
            .expirationTime(Date.from(now.plusSeconds(600)))
            .build();
    var jwt = new SignedJWT(new JWSHeader(JWSAlgorithm.HS256), claims);
    jwt.sign(new MACSigner(KEY));
    return jwt.serialize();
  }

  private static byte[] randomKey() {
    byte[] key = new byte[32];
    new SecureRandom().nextBytes(key);
    return key;
  }
}
