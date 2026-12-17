package org.shp.document.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Blob storage configuration ({@code shp.blob.*}, 05-storage-audit-blob §2).
 *
 * @param documentsContainer container for patient documents
 * @param quarantineContainer container for files quarantined after a malware finding
 * @param kbContainer container for the RAG knowledge base originals (ai service)
 */
@ConfigurationProperties("shp.blob")
public record BlobStoreProperties(
    String documentsContainer, String quarantineContainer, String kbContainer) {

  public BlobStoreProperties {
    documentsContainer = documentsContainer == null ? "documents" : documentsContainer;
    quarantineContainer = quarantineContainer == null ? "quarantine" : quarantineContainer;
    kbContainer = kbContainer == null ? "kb" : kbContainer;
  }
}
