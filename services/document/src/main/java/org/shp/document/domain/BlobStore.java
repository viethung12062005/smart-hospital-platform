package org.shp.document.domain;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Object storage port of the document service (ADR-0008, 05-storage-audit-blob §2). One
 * implementation serves Azure Blob Storage and the local Azurite emulator, so the same code runs
 * everywhere; the signing method of the expiring links is chosen by configuration.
 */
public interface BlobStore {

  /** Writes the blob, replacing an existing one with the same path. */
  void put(String container, String path, byte[] data, String contentType);

  /** Streams exact {@code contentLength} bytes to the blob, replacing an existing one. */
  default void putStream(
      String container, String path, InputStream data, long contentLength, String contentType)
      throws IOException {
    byte[] bytes = data.readAllBytes();
    if (bytes.length != contentLength) {
      throw new IOException("Expected " + contentLength + " bytes but read " + bytes.length);
    }
    put(container, path, bytes, contentType);
  }

  /** Reads the whole blob; throws {@link BlobNotFoundException} when it does not exist. */
  byte[] get(String container, String path);

  /** Opens a read stream for the blob; throws {@link BlobNotFoundException} when absent. */
  default InputStream openStream(String container, String path) {
    return new ByteArrayInputStream(get(container, path));
  }

  /** Size and content type of the blob, or empty when it does not exist. */
  Optional<BlobInfo> stat(String container, String path);

  /** Deletes the blob; returns false when it did not exist. */
  boolean delete(String container, String path);

  /** Lists blobs in the container whose path starts with the given prefix. */
  default List<BlobEntry> list(String container, String prefix) {
    return List.of();
  }

  /**
   * Link for one direct upload of exactly this blob: create and write permission only, valid for 10
   * minutes (05 §2).
   */
  SignedUrl uploadUrl(String container, String path, String contentType);

  /** Headers the caller must include when uploading to {@link #uploadUrl}. */
  default Map<String, String> uploadHeaders(String contentType) {
    return Map.of("Content-Type", contentType);
  }

  /**
   * Link for one download of exactly this blob: read permission only, valid for 5 minutes (BR-08),
   * served as an attachment with the given file name.
   */
  SignedUrl downloadUrl(String container, String path, String fileName);

  /** Read-only link with the requested lifetime. */
  SignedUrl downloadUrl(String container, String path, String fileName, Duration ttl);

  /** Blob properties the service needs after an upload. */
  record BlobInfo(long size, String contentType) {}

  /** Path and last-modified timestamp of a blob returned by {@link #list(String, String)}. */
  record BlobEntry(String path, Instant lastModified) {}

  /** The blob to read does not exist. */
  class BlobNotFoundException extends RuntimeException {
    public BlobNotFoundException(String container, String path) {
      super("Blob not found: " + container + "/" + path);
    }
  }
}
