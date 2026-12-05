package org.shp.audit.config;

import com.azure.storage.blob.BlobContainerClient;
import java.time.Clock;
import org.shp.audit.app.AuditIntegrityCheck;
import org.shp.audit.app.AuditIntegrityJob;
import org.shp.audit.infra.AuditIntegrityStore;
import org.shp.audit.infra.WormChainReader;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.mongodb.core.MongoTemplate;

/** Wires the hash chain integrity check and its schedule (A4, 05-storage-audit-blob §1.2). */
@Configuration
@EnableConfigurationProperties(AuditIntegrityProperties.class)
public class AuditIntegrityConfig {

  @Bean
  AuditIntegrityStore auditIntegrityStore(MongoTemplate mongo) {
    return new AuditIntegrityStore(mongo);
  }

  /** The storage client is looked up on first use: the service also starts without storage. */
  @Bean
  AuditIntegrityCheck auditIntegrityCheck(
      ObjectProvider<BlobContainerClient> container,
      AuditIntegrityStore store,
      AuditIntegrityProperties props,
      Clock clock) {
    return new AuditIntegrityCheck(
        () -> new WormChainReader(container.getObject()), store, props.writeGrace(), clock);
  }

  @Bean
  AuditIntegrityJob auditIntegrityJob(AuditIntegrityCheck check, AuditIntegrityProperties props) {
    return new AuditIntegrityJob(check, props.initialDelay(), props.interval());
  }

  @Bean
  ApplicationRunner auditIntegritySchedule(AuditIntegrityJob job, AuditBlobProperties blob) {
    return args -> {
      if (blob.configured()) {
        job.start();
      }
    };
  }
}
