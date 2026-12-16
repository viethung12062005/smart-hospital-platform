package org.shp.audit.config;

import com.azure.identity.DefaultAzureCredentialBuilder;
import com.azure.storage.blob.BlobContainerClient;
import com.azure.storage.blob.BlobServiceClientBuilder;
import java.time.Clock;
import org.shp.audit.app.AuditExportJob;
import org.shp.audit.infra.AuditCsvWriter;
import org.shp.audit.infra.AuditExportBlobStore;
import org.shp.audit.infra.AuditExportRepository;
import org.shp.audit.infra.AuditExportSource;
import org.shp.audit.infra.WormAuditExportSource;
import org.shp.web.errors.ShpException;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Lazy;
import org.springframework.data.mongodb.core.MongoTemplate;

/** Spring wiring for asynchronous audit CSV exports (AUD-05). */
@Configuration(proxyBeanMethods = false)
public class AuditExportConfig {

  @Bean
  AuditExportRepository auditExportRepository(MongoTemplate mongo, Clock clock) {

    return new AuditExportRepository(mongo, clock);
  }

  @Bean
  AuditCsvWriter auditCsvWriter() {

    return new AuditCsvWriter();
  }

  @Bean
  AuditExportSource auditExportSource(
      @Qualifier("auditContainerClient") ObjectProvider<BlobContainerClient> wormContainer,
      MongoTemplate mongo) {

    return request -> new WormAuditExportSource(wormContainer.getObject(), mongo).read(request);
  }

  @Bean
  @Lazy
  AuditExportBlobStore auditExportBlobStore(AuditBlobProperties props, Clock clock) {

    var builder = new BlobServiceClientBuilder();

    boolean userDelegation;

    if (!props.connectionString().isBlank()) {

      builder.connectionString(props.connectionString());

      userDelegation = false;

    } else if (!props.accountUrl().isBlank()) {

      builder.endpoint(props.accountUrl()).credential(new DefaultAzureCredentialBuilder().build());

      userDelegation = true;

    } else {

      throw new ShpException("dependency-unavailable", "Audit export storage is not configured");
    }

    return new AuditExportBlobStore(
        builder.buildClient(), userDelegation, props.createContainerIfMissing(), clock);
  }

  @Bean(destroyMethod = "close")
  AuditExportJob auditExportJob(
      AuditExportRepository repository,
      AuditExportSource source,
      AuditCsvWriter writer,
      ObjectProvider<AuditExportBlobStore> store,
      Clock clock) {

    return new AuditExportJob(repository, source, writer, store::getObject, clock);
  }

  @Bean
  ApplicationRunner auditExportCollections(AuditExportRepository repository, AuditExportJob job) {

    return args -> {
      repository.ensureCollections();

      job.start();
    };
  }
}
