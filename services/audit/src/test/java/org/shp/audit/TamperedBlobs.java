package org.shp.audit;

import com.azure.storage.blob.BlobContainerClient;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

/**
 * What an attacker (or a failed write) leaves in the container. Azurite has no immutability policy,
 * so a blob can be deleted and written again, which the locked cloud container refuses.
 */
public final class TamperedBlobs {
  private TamperedBlobs() {}

  /** Synthetic record lines. */
  public static List<String> records(String prefix, int n) {
    return IntStream.range(0, n)
        .mapToObj(i -> "{\"eventId\":\"" + prefix + "-" + i + "\",\"action\":\"read\"}")
        .toList();
  }

  public static String read(BlobContainerClient container, String name) {
    return container.getBlobClient(name).downloadContent().toString();
  }

  public static String hashOf(BlobContainerClient container, String name) {
    return container.getBlobClient(name).getProperties().getMetadata().get("batchHash");
  }

  /** Writes an append blob with exactly this content and {@code batchHash}, replacing any. */
  public static void put(
      BlobContainerClient container, String name, String content, String batchHash) {
    var blob = container.getBlobClient(name);
    blob.deleteIfExists();
    var append = blob.getAppendBlobClient();
    append.create();
    append.setMetadata(Map.of("batchHash", batchHash));
    byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
    if (bytes.length > 0) {
      append.appendBlock(new ByteArrayInputStream(bytes), bytes.length);
    }
  }

  /** Changes one record and leaves the metadata hash as it was. */
  public static void alter(BlobContainerClient container, String name) {
    put(
        container,
        name,
        read(container, name).replaceFirst("\"read\"", "\"delete\""),
        hashOf(container, name));
  }
}
