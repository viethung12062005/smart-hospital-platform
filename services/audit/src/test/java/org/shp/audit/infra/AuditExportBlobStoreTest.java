package org.shp.audit.infra;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.azure.storage.blob.BlobServiceClient;
import com.azure.storage.blob.BlobServiceClientBuilder;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.shp.audit.AuditTestContainers;
import org.shp.web.errors.ShpException;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@Testcontainers
class AuditExportBlobStoreTest {

  @Container static final GenericContainer<?> AZURITE = AuditTestContainers.azurite();

  private static final byte[] CSV =
      "eventId,action\r\nsynthetic-event,read\r\n".getBytes(StandardCharsets.UTF_8);

  private BlobServiceClient service;

  private AuditExportBlobStore store;

  private Instant now;

  private String exportId;

  @BeforeEach
  void setup() {

    now = Instant.now().truncatedTo(ChronoUnit.SECONDS);

    exportId = UUID.randomUUID().toString();

    service =
        new BlobServiceClientBuilder()
            .connectionString(AuditTestContainers.connectionString(AZURITE))
            .buildClient();

    store = new AuditExportBlobStore(service, false, true, Clock.fixed(now, ZoneOffset.UTC));
  }

  private static Map<String, String> query(String url) {

    return Arrays.stream(URI.create(url).getRawQuery().split("&"))
        .map(value -> value.split("=", 2))
        .collect(
            Collectors.toMap(
                value -> value[0], value -> URLDecoder.decode(value[1], StandardCharsets.UTF_8)));
  }

  @Test
  void writesCsvToTheDedicatedExportContainer() {

    String name = store.put(exportId, CSV);

    assertThat(name).isEqualTo(exportId + ".csv");

    var blob = service.getBlobContainerClient("audit-exports").getBlobClient(name);

    assertThat(blob.exists()).isTrue();

    assertThat(blob.downloadContent().toBytes()).isEqualTo(CSV);

    assertThat(blob.getProperties().getContentType()).isEqualTo("text/csv; charset=utf-8");
  }

  @Test
  void downloadSasIsReadOnlyAndScopedToOneBlob() {

    String name = store.put(exportId, CSV);

    var link = store.downloadUrl(name, now.plus(Duration.ofHours(24)));

    assertThat(query(link.url()))
        .containsEntry("sp", "r")
        .containsEntry("sr", "b")
        .containsKey("sig");

    assertThat(link.url()).contains(name);
  }

  @Test
  void downloadLinkExpiresAfterFiveMinutes() {

    String name = store.put(exportId, CSV);

    var link = store.downloadUrl(name, now.plus(Duration.ofHours(24)));

    assertThat(link.expiresAt()).isEqualTo(now.plusSeconds(300));

    assertThat(Instant.parse(query(link.url()).get("se"))).isEqualTo(link.expiresAt());
  }

  @Test
  void linkCannotOutliveTheExport() {

    String name = store.put(exportId, CSV);

    Instant deadline = now.plusSeconds(120);

    var link = store.downloadUrl(name, deadline);

    assertThat(link.expiresAt()).isEqualTo(deadline);

    assertThat(Instant.parse(query(link.url()).get("se"))).isEqualTo(deadline);
  }

  @Test
  void expiredExportCannotReceiveDownloadLink() {

    String name = store.put(exportId, CSV);

    assertThatThrownBy(() -> store.downloadUrl(name, now)).isInstanceOf(ShpException.class);
  }

  @Test
  void downloadLinkReturnsTheOriginalCsv() throws Exception {

    String name = store.put(exportId, CSV);

    var link = store.downloadUrl(name, now.plusSeconds(3600));

    try (var client = HttpClient.newHttpClient()) {

      var response =
          client.send(
              HttpRequest.newBuilder(URI.create(link.url())).GET().build(),
              HttpResponse.BodyHandlers.ofByteArray());

      assertThat(response.statusCode()).isEqualTo(200);
      assertThat(response.body()).isEqualTo(CSV);

      assertThat(response.headers().firstValue("Content-Disposition").orElse(""))
          .contains("attachment");
    }
  }

  @Test
  void downloadSasCannotOverwriteBlob() throws Exception {

    String name = store.put(exportId, CSV);

    var link = store.downloadUrl(name, now.plusSeconds(3600));

    try (var client = HttpClient.newHttpClient()) {

      var response =
          client.send(
              HttpRequest.newBuilder(URI.create(link.url()))
                  .header("x-ms-blob-type", "BlockBlob")
                  .PUT(HttpRequest.BodyPublishers.ofString("unauthorized replacement"))
                  .build(),
              HttpResponse.BodyHandlers.ofString());

      assertThat(response.statusCode()).isEqualTo(403);
    }

    assertThat(
            service
                .getBlobContainerClient("audit-exports")
                .getBlobClient(name)
                .downloadContent()
                .toBytes())
        .isEqualTo(CSV);
  }

  @Test
  void downloadSasCannotDeleteBlob() throws Exception {

    String name = store.put(exportId, CSV);

    var link = store.downloadUrl(name, now.plusSeconds(3600));

    try (var client = HttpClient.newHttpClient()) {

      var response =
          client.send(
              HttpRequest.newBuilder(URI.create(link.url())).DELETE().build(),
              HttpResponse.BodyHandlers.ofString());

      assertThat(response.statusCode()).isEqualTo(403);
    }

    assertThat(service.getBlobContainerClient("audit-exports").getBlobClient(name).exists())
        .isTrue();
  }

  @Test
  void removesExportBlob() {

    String name = store.put(exportId, CSV);

    assertThat(store.delete(name)).isTrue();

    assertThat(service.getBlobContainerClient("audit-exports").getBlobClient(name).exists())
        .isFalse();
  }

  @Test
  void deletingMissingBlobIsHarmless() {

    String name = store.put(exportId, CSV);

    assertThat(store.delete(name)).isTrue();
    assertThat(store.delete(name)).isFalse();
  }

  @Test
  void missingBlobCannotReceiveDownloadLink() {

    String name = store.put(exportId, CSV);

    store.delete(name);

    assertThatThrownBy(() -> store.downloadUrl(name, now.plusSeconds(3600)))
        .isInstanceOf(ShpException.class);
  }

  @Test
  void rejectsInvalidExportId() {

    assertThatThrownBy(() -> store.put("../audit", CSV))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void rejectsUnsafeBlobName() {

    assertThatThrownBy(() -> store.downloadUrl("../audit.csv", now.plusSeconds(3600)))
        .isInstanceOf(ShpException.class);
  }

  @Test
  void exportBlobNameContainsOnlyTheExportId() {

    assertThat(AuditExportBlobStore.blobName(exportId)).isEqualTo(exportId + ".csv");
  }
}
