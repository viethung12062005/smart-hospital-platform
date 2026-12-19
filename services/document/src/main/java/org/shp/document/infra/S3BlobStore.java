package org.shp.document.infra;

import java.io.InputStream;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.shp.document.domain.BlobStore;
import org.shp.document.domain.SignedUrl;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.DeleteObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectRequest;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Request;
import software.amazon.awssdk.services.s3.model.NoSuchBucketException;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.S3Exception;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;
import software.amazon.awssdk.services.s3.presigner.model.GetObjectPresignRequest;
import software.amazon.awssdk.services.s3.presigner.model.PutObjectPresignRequest;

/** S3-compatible implementation of the document object storage port. */
public class S3BlobStore implements BlobStore {
  private final S3Client client;
  private final S3Presigner presigner;

  public S3BlobStore(S3Client client, S3Presigner presigner) {
    this.client = client;
    this.presigner = presigner;
  }

  public void put(String container, String path, byte[] data, String contentType) {
    client.putObject(
        PutObjectRequest.builder().bucket(container).key(path).contentType(contentType).build(),
        RequestBody.fromBytes(data));
  }

  @Override
  public void putStream(
      String container, String path, InputStream data, long contentLength, String contentType) {
    client.putObject(
        PutObjectRequest.builder()
            .bucket(container)
            .key(path)
            .contentType(contentType)
            .contentLength(contentLength)
            .build(),
        RequestBody.fromInputStream(data, contentLength));
  }

  public byte[] get(String container, String path) {
    try {
      return client
          .getObjectAsBytes(GetObjectRequest.builder().bucket(container).key(path).build())
          .asByteArray();
    } catch (S3Exception e) {
      if (e.statusCode() == 404) throw new BlobNotFoundException(container, path);
      throw e;
    }
  }

  @Override
  public InputStream openStream(String container, String path) {
    try {
      return client.getObject(GetObjectRequest.builder().bucket(container).key(path).build());
    } catch (S3Exception e) {
      if (e.statusCode() == 404) throw new BlobNotFoundException(container, path);
      throw e;
    }
  }

  public Optional<BlobInfo> stat(String container, String path) {
    try {
      var result =
          client.headObject(HeadObjectRequest.builder().bucket(container).key(path).build());
      return Optional.of(new BlobInfo(result.contentLength(), result.contentType()));
    } catch (S3Exception e) {
      if (e.statusCode() == 404) return Optional.empty();
      throw e;
    }
  }

  public boolean delete(String container, String path) {
    if (stat(container, path).isEmpty()) return false;
    client.deleteObject(DeleteObjectRequest.builder().bucket(container).key(path).build());
    return true;
  }

  @Override
  public List<BlobEntry> list(String container, String prefix) {
    try {
      var request = ListObjectsV2Request.builder().bucket(container).prefix(prefix).build();
      return client.listObjectsV2Paginator(request).contents().stream()
          .map(obj -> new BlobEntry(obj.key(), obj.lastModified()))
          .toList();
    } catch (NoSuchBucketException e) {
      return List.of();
    } catch (S3Exception e) {
      if (e.statusCode() == 404) return List.of();
      throw e;
    }
  }

  public SignedUrl uploadUrl(String container, String path, String contentType) {
    var signed =
        presigner.presignPutObject(
            PutObjectPresignRequest.builder()
                .signatureDuration(Duration.ofMinutes(10))
                .putObjectRequest(
                    PutObjectRequest.builder()
                        .bucket(container)
                        .key(path)
                        .contentType(contentType)
                        .build())
                .build());
    return new SignedUrl(signed.url().toString(), signed.expiration());
  }

  @Override
  public Map<String, String> uploadHeaders(String contentType) {
    return Map.of("Content-Type", contentType);
  }

  public SignedUrl downloadUrl(String container, String path, String fileName) {
    return downloadUrl(container, path, fileName, Duration.ofMinutes(5));
  }

  public SignedUrl downloadUrl(String container, String path, String fileName, Duration ttl) {
    String disposition =
        "attachment; filename=\"" + fileName.replaceAll("[\"\\\\\r\n]", "_") + "\"";
    var signed =
        presigner.presignGetObject(
            GetObjectPresignRequest.builder()
                .signatureDuration(ttl)
                .getObjectRequest(
                    GetObjectRequest.builder()
                        .bucket(container)
                        .key(path)
                        .responseContentDisposition(disposition)
                        .build())
                .build());
    return new SignedUrl(signed.url().toString(), signed.expiration());
  }
}
