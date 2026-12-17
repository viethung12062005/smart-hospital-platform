package org.shp.audit.infra;

import com.azure.storage.blob.BlobContainerClient;
import com.azure.storage.blob.models.BlobErrorCode;
import com.azure.storage.blob.models.BlobItem;
import com.azure.storage.blob.models.BlobListDetails;
import com.azure.storage.blob.models.BlobStorageException;
import com.azure.storage.blob.models.ListBlobsOptions;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.shp.audit.domain.ChainVerifier;

/** Read-only view of the batches in the WORM container, used by the integrity check. */
public class WormChainReader {

  private final BlobContainerClient container;

  public WormChainReader(BlobContainerClient container) {
    this.container = container;
  }

  /** Every blob under the batch prefix, of all instances, with its {@code batchHash}. */
  public List<ChainVerifier.Blob> list() {
    ListBlobsOptions options =
        new ListBlobsOptions()
            .setPrefix(WormAuditLog.PREFIX)
            .setDetails(new BlobListDetails().setRetrieveMetadata(true));
    List<ChainVerifier.Blob> blobs = new ArrayList<>();
    for (BlobItem item : container.listBlobs(options, null)) {
      blobs.add(
          new ChainVerifier.Blob(
              item.getName(),
              item.getMetadata() == null
                  ? null
                  : item.getMetadata().get(WormAuditLog.HASH_METADATA),
              item.getProperties().getLastModified().toInstant()));
    }
    return blobs;
  }

  /** NDJSON content of a batch, or null when its bytes are not valid UTF-8. */
  public String read(String blobName) {
    byte[] bytes;
    try {
      bytes = container.getBlobClient(blobName).downloadContent().toBytes();
    } catch (BlobStorageException e) {
      if (BlobErrorCode.BLOB_NOT_FOUND.equals(e.getErrorCode())) {
        throw new ChainVerifier.MissingBlobException();
      }
      throw e;
    }
    try {
      return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
    } catch (CharacterCodingException e) {
      return null;
    }
  }
}
