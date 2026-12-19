package org.shp.document.infra;

import static org.junit.jupiter.api.Assertions.*;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;

@EnabledIfEnvironmentVariable(named = "SHP_TEST_S3_CONTAINER", matches = "true")
class S3BlobStoreContainerTest {
  // MinIO 2025-05-24 repackaged by Bitnami (upstream minio/minio tags are no longer pullable).
  // Its entrypoint runs the server itself, so no command override is given.
  private static final String MINIO_IMAGE = "bitnamilegacy/minio:2025.5.24";

  @Test
  void uploadDownloadAndDelete() throws Exception {
    try (var container =
        new GenericContainer<>(DockerImageName.parse(MINIO_IMAGE))
            .withEnv("MINIO_ROOT_USER", "syntheticuser")
            .withEnv("MINIO_ROOT_PASSWORD", "syntheticpassword")
            .withExposedPorts(9000)
            .waitingFor(
                Wait.forHttp("/minio/health/ready")
                    .forPort(9000)
                    .withStartupTimeout(Duration.ofMinutes(2)))) {
      container.start();
      var endpoint =
          URI.create("http://" + container.getHost() + ":" + container.getMappedPort(9000));
      var credentials =
          StaticCredentialsProvider.create(
              AwsBasicCredentials.create("syntheticuser", "syntheticpassword"));
      var config = S3Configuration.builder().pathStyleAccessEnabled(true).build();
      try (var client =
              S3Client.builder()
                  .endpointOverride(endpoint)
                  .region(Region.US_EAST_1)
                  .credentialsProvider(credentials)
                  .serviceConfiguration(config)
                  .build();
          var signer =
              S3Presigner.builder()
                  .endpointOverride(endpoint)
                  .region(Region.US_EAST_1)
                  .credentialsProvider(credentials)
                  .serviceConfiguration(config)
                  .build()) {
        client.createBucket(b -> b.bucket("documents"));
        var store = new S3BlobStore(client, signer);
        var http = HttpClient.newHttpClient();
        var put =
            HttpRequest.newBuilder(
                    URI.create(store.uploadUrl("documents", "fake.txt", "text/plain").url()))
                .header("Content-Type", "text/plain")
                .PUT(HttpRequest.BodyPublishers.ofString("synthetic"))
                .build();
        assertEquals(200, http.send(put, HttpResponse.BodyHandlers.discarding()).statusCode());
        assertEquals(9, store.stat("documents", "fake.txt").orElseThrow().size());

        // A signed Content-Type cannot be changed by the uploader.
        var wrongType =
            HttpRequest.newBuilder(
                    URI.create(store.uploadUrl("documents", "wrong-type.txt", "text/plain").url()))
                .header("Content-Type", "application/pdf")
                .PUT(HttpRequest.BodyPublishers.ofString("synthetic"))
                .build();

        assertEquals(
            403, http.send(wrongType, HttpResponse.BodyHandlers.discarding()).statusCode());

        assertTrue(store.stat("documents", "wrong-type.txt").isEmpty());

        var get =
            HttpRequest.newBuilder(
                    URI.create(store.downloadUrl("documents", "fake.txt", "fake.txt").url()))
                .GET()
                .build();
        var response = http.send(get, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode());
        assertEquals("synthetic", response.body());
        assertTrue(
            response
                .headers()
                .firstValue("content-disposition")
                .orElseThrow()
                .startsWith("attachment"));
        assertTrue(store.delete("documents", "fake.txt"));
        assertFalse(store.delete("documents", "fake.txt"));
      }
    }
  }
}
