package org.shp.document.config;

import java.net.URI;
import org.shp.document.domain.BlobStore;
import org.shp.document.infra.S3BlobStore;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Lazy;
import software.amazon.awssdk.auth.credentials.DefaultCredentialsProvider;
import software.amazon.awssdk.core.checksums.RequestChecksumCalculation;
import software.amazon.awssdk.core.checksums.ResponseChecksumValidation;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;

@Configuration
@ConditionalOnProperty(name = "shp.blob.provider", havingValue = "s3")
public class S3BlobStorageConfig {
  @Bean
  @Lazy
  BlobStore s3BlobStore(
      @Value("${shp.blob.s3.endpoint}") URI endpoint,
      @Value("${shp.blob.s3.region:us-east-1}") String region,
      @Value("${shp.blob.s3.path-style:true}") boolean pathStyle,
      @Value("${shp.blob.s3.request-checksum:WHEN_REQUIRED}")
          RequestChecksumCalculation requestChecksum,
      @Value("${shp.blob.s3.response-checksum:WHEN_REQUIRED}")
          ResponseChecksumValidation responseChecksum) {
    var credentials = DefaultCredentialsProvider.builder().build();
    var configuration = S3Configuration.builder().pathStyleAccessEnabled(pathStyle).build();
    var client =
        S3Client.builder()
            .endpointOverride(endpoint)
            .region(Region.of(region))
            .credentialsProvider(credentials)
            .serviceConfiguration(configuration)
            .httpClientBuilder(UrlConnectionHttpClient.builder())
            .requestChecksumCalculation(requestChecksum)
            .responseChecksumValidation(responseChecksum)
            .build();
    var presigner =
        S3Presigner.builder()
            .endpointOverride(endpoint)
            .region(Region.of(region))
            .credentialsProvider(credentials)
            .serviceConfiguration(configuration)
            .build();
    return new S3BlobStore(client, presigner);
  }
}
