package org.shp.document;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Instant;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.shp.document.domain.BlobStore;
import org.shp.document.domain.SignedUrl;
import org.shp.web.authz.UnprotectedEndpoints;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.core.env.Environment;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mongodb.MongoDBContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * Framework test: the service starts with a real DB, platform endpoints are correct, and NO
 * endpoint is missing its authorization declaration.
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {"shp.auth.authority=https://idp.test/realms/shp", "shp.auth.audience=shp-api"})
@Testcontainers
@Import(DocumentApplicationTest.Fakes.class)
class DocumentApplicationTest {
  /** No blob account in this test: the upload endpoint only needs a BlobStore to be injected. */
  @TestConfiguration
  static class Fakes {
    @Bean
    @Primary
    BlobStore testBlobs() {
      return new BlobStore() {
        public void put(String c, String p, byte[] d, String t) {}

        public byte[] get(String c, String p) {
          throw new BlobNotFoundException(c, p);
        }

        public Optional<BlobInfo> stat(String c, String p) {
          return Optional.empty();
        }

        public boolean delete(String c, String p) {
          return false;
        }

        public SignedUrl uploadUrl(String c, String p, String contentType) {
          return new SignedUrl("https://blob.test/" + c + "/" + p, Instant.now().plusSeconds(600));
        }

        public SignedUrl downloadUrl(String c, String p, String f, java.time.Duration ttl) {
          throw new UnsupportedOperationException();
        }

        public SignedUrl downloadUrl(String c, String p, String f) {
          throw new UnsupportedOperationException();
        }
      };
    }
  }

  @Container @ServiceConnection
  static final MongoDBContainer DB =
      new MongoDBContainer(
              DockerImageName.parse(System.getenv().getOrDefault("SHP_TEST_MONGO_IMAGE", "mongo:8"))
                  .asCompatibleSubstituteFor("mongo"))
          .withEnv(
              "GLIBC_TUNABLES",
              "glibc.pthread.rseq=1") // kernel 6.19-7.0.13: SERVER-121912, see MongoTestBase
          .withReplicaSet();

  @Autowired Environment env;
  @Autowired ApplicationContext ctx;

  private HttpResponse<String> get(String path) throws Exception {
    var uri = URI.create("http://localhost:" + env.getProperty("local.server.port") + path);
    try (var client = HttpClient.newHttpClient()) {
      return client.send(HttpRequest.newBuilder(uri).build(), HttpResponse.BodyHandlers.ofString());
    }
  }

  @Test
  void platformEndpointsWork() throws Exception {
    assertThat(get("/health/live").statusCode()).isEqualTo(200);
    assertThat(get("/health/ready").statusCode()).isEqualTo(200);
    assertThat(get("/info").body()).contains("\"name\":\"document\"");
  }

  @Test
  void everyEndpointDeclaresItsAuthorizationRule() {
    assertThat(UnprotectedEndpoints.find(ctx)).isEmpty();
  }

  @Test
  void apiRequiresAToken() throws Exception {
    var r = get("/api/v1/anything");
    assertThat(r.statusCode()).isEqualTo(401);
    assertThat(r.body()).contains("unauthenticated");
  }
}
