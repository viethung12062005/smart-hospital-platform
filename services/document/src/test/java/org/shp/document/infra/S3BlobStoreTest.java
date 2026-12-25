package org.shp.document.infra;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

import java.io.ByteArrayInputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.shp.document.domain.BlobStore.BlobEntry;
import org.shp.document.domain.BlobStore.BlobNotFoundException;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.ResponseInputStream;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.HeadObjectRequest;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Request;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Response;
import software.amazon.awssdk.services.s3.model.NoSuchBucketException;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.S3Exception;
import software.amazon.awssdk.services.s3.model.S3Object;
import software.amazon.awssdk.services.s3.paginators.ListObjectsV2Iterable;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;

class S3BlobStoreTest {
  @Test
  void presignedLinksHaveExpectedLifetimesAndAttachment() {
    try (var presigner =
        S3Presigner.builder()
            .region(Region.US_EAST_1)
            .endpointOverride(URI.create("http://localhost:9000"))
            .credentialsProvider(
                StaticCredentialsProvider.create(AwsBasicCredentials.create("test", "test")))
            .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(true).build())
            .build()) {
      var store = new S3BlobStore(mock(S3Client.class), presigner);
      var upload = store.uploadUrl("documents", "synthetic.txt", "text/plain");
      var download = store.downloadUrl("documents", "synthetic.txt", "file.txt");
      assertTrue(upload.url().contains("X-Amz-Expires=600"));
      assertTrue(upload.url().contains("X-Amz-SignedHeaders=content-type%3Bhost"));
      assertEquals(
          Map.of("Content-Type", "application/pdf"), store.uploadHeaders("application/pdf"));
      assertFalse(store.uploadHeaders("application/pdf").containsKey("x-ms-blob-type"));
      assertTrue(download.url().contains("X-Amz-Expires=300"));
      assertTrue(download.url().contains("response-content-disposition=attachment"));
    }
  }

  @Test
  void streamingPutAndOpenFollowPortContract() throws Exception {
    var client = mock(S3Client.class);
    byte[] payload = "%PDF-1.4".getBytes(StandardCharsets.UTF_8);
    when(client.getObject(any(GetObjectRequest.class)))
        .thenReturn(
            new ResponseInputStream<>(
                GetObjectResponse.builder().contentLength((long) payload.length).build(),
                new ByteArrayInputStream(payload)))
        .thenThrow(S3Exception.builder().statusCode(404).build());
    var store = new S3BlobStore(client, mock(S3Presigner.class));

    store.putStream(
        "documents",
        "patients/p1/d1/v1/original.pdf",
        new ByteArrayInputStream(payload),
        payload.length,
        "application/pdf");
    verify(client).putObject(any(PutObjectRequest.class), any(RequestBody.class));

    try (var in = store.openStream("documents", "patients/p1/d1/v1/original.pdf")) {
      assertArrayEquals(payload, in.readAllBytes());
    }
    assertThrows(BlobNotFoundException.class, () -> store.openStream("documents", "missing"));
  }

  @Test
  void missingObjectsFollowPortContract() {
    var client = mock(S3Client.class);
    var missing = S3Exception.builder().statusCode(404).build();
    when(client.headObject(any(HeadObjectRequest.class))).thenThrow(missing);
    when(client.getObjectAsBytes(any(GetObjectRequest.class))).thenThrow(missing);
    var store = new S3BlobStore(client, mock(S3Presigner.class));
    assertTrue(store.stat("documents", "missing").isEmpty());
    assertFalse(store.delete("documents", "missing"));
    assertThrows(BlobNotFoundException.class, () -> store.get("documents", "missing"));
  }

  @Test
  void listReturnsPathsWithTimestampsAndToleratesAMissingBucket() {
    var client = mock(S3Client.class);
    var modified = Instant.parse("2026-12-01T00:00:00Z");
    when(client.listObjectsV2Paginator(any(ListObjectsV2Request.class)))
        .thenAnswer(call -> new ListObjectsV2Iterable(client, call.getArgument(0)));
    when(client.listObjectsV2(any(ListObjectsV2Request.class)))
        .thenReturn(
            ListObjectsV2Response.builder()
                .contents(S3Object.builder().key("patients/a").lastModified(modified).build())
                .isTruncated(false)
                .build())
        .thenThrow(NoSuchBucketException.builder().statusCode(404).build());
    var store = new S3BlobStore(client, mock(S3Presigner.class));

    assertEquals(
        List.of(new BlobEntry("patients/a", modified)), store.list("documents", "patients/"));
    assertTrue(store.list("documents", "patients/").isEmpty());
  }
}
