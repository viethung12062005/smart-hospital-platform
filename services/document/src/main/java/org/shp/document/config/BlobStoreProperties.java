package org.shp.document.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;

/**
 * Blob storage configuration ({@code shp.blob.*}, 05-storage-audit-blob §2).
 *
 * @param documentsContainer container for patient documents
 * @param quarantineContainer container for files quarantined after a malware finding
 * @param kbContainer container for the RAG knowledge base originals (ai service)
 * @param sameOriginProxy when true, D1/D5 return same-origin /api/v1/documents/{id}/* streaming
 *     URLs instead of cross-origin S3 presigned URLs (OCI Object Storage has no bucket CORS API)
 */
@ConfigurationProperties("shp.blob")
public record BlobStoreProperties(
    String documentsContainer,
    String quarantineContainer,
    String kbContainer,
    boolean sameOriginProxy) {

  @ConstructorBinding
  public BlobStoreProperties {
    documentsContainer = documentsContainer == null ? "documents" : documentsContainer;
    quarantineContainer = quarantineContainer == null ? "quarantine" : quarantineContainer;
    kbContainer = kbContainer == null ? "kb" : kbContainer;
  }

  public BlobStoreProperties(
      String documentsContainer, String quarantineContainer, String kbContainer) {
    this(documentsContainer, quarantineContainer, kbContainer, false);
  }
}
