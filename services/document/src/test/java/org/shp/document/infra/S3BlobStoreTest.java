package org.shp.document.infra;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

import java.net.URI;
import org.junit.jupiter.api.Test;
import org.shp.document.domain.BlobStore.BlobNotFoundException;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectRequest;
import software.amazon.awssdk.services.s3.model.S3Exception;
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
      var upload = store.uploadUrl("documents", "synthetic.txt");
      var download = store.downloadUrl("documents", "synthetic.txt", "file.txt");
      assertTrue(upload.url().contains("X-Amz-Expires=600"));
      assertTrue(download.url().contains("X-Amz-Expires=300"));
      assertTrue(download.url().contains("response-content-disposition=attachment"));
    }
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
}
