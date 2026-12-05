package org.shp.audit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.shp.audit.TamperedBlobs.records;

import com.azure.storage.blob.BlobServiceClientBuilder;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.shp.audit.infra.WormAuditLog;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/** The {@code audit-verify} command on a real Blob endpoint. */
@Testcontainers
class AuditVerifyToolTest {

  @Container static final GenericContainer<?> AZURITE = AuditTestContainers.azurite();

  private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();

  private int run(String container) {
    bytes.reset();
    return AuditVerifyTool.run(
        Map.of(
            "AZURE_STORAGE_CONNECTION_STRING",
            AuditTestContainers.connectionString(AZURITE),
            "SHP_AUDIT_BLOB_CONTAINER",
            container),
        new PrintStream(bytes, true, StandardCharsets.UTF_8),
        Clock.offset(Clock.systemUTC(), Duration.ofHours(1)));
  }

  private String output() {
    return bytes.toString(StandardCharsets.UTF_8);
  }

  @Test
  void exitsZeroForAnIntactChainAndOneWithTheLocationOfABreak() {
    var container =
        new BlobServiceClientBuilder()
            .connectionString(AuditTestContainers.connectionString(AZURITE))
            .buildClient()
            .getBlobContainerClient("tool");
    container.create();
    var log = new WormAuditLog(container, "audit-0", Clock.systemUTC());
    var first = log.append(records("a", 1));
    log.append(records("b", 1));

    assertThat(run("tool")).isEqualTo(AuditVerifyTool.OK);
    assertThat(output()).contains("chains=1 batches=2 pending=0 breaks=0");

    TamperedBlobs.alter(container, first.blobName());

    assertThat(run("tool")).isEqualTo(AuditVerifyTool.BROKEN);
    assertThat(output()).contains("BREAK content-mismatch blob=" + first.blobName());
  }

  @Test
  void exitsTwoWhenItCannotRunAndPrintsNoSetting() {
    assertThat(run("absent")).isEqualTo(AuditVerifyTool.FAILED);
    assertThat(output()).contains("could not run").doesNotContain(AuditTestContainers.KEY);
    assertThat(
            AuditVerifyTool.run(
                Map.of(), new PrintStream(bytes, true, StandardCharsets.UTF_8), Clock.systemUTC()))
        .isEqualTo(AuditVerifyTool.FAILED);
  }
}
