package org.shp.document.config;

import java.time.Duration;
import org.shp.data.mongo.search.SearchIndexes;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.index.Index;

/**
 * Collections and indexes of the upload and read flows (03-db-clinical-document §3), created
 * idempotently.
 */
@Configuration
class DocumentCollections {
  @Bean
  ApplicationRunner uploadCollections(MongoTemplate mongo) {
    return args -> {
      for (String c :
          new String[] {"document_references", "upload_sessions", "upload_quota_guards"}) {
        if (!mongo.collectionExists(c)) {
          mongo.createCollection(c);
        }
      }
      mongo
          .indexOps("upload_sessions")
          .createIndex(
              new Index()
                  .on("expiresAt", Sort.Direction.ASC)
                  .named("ttl_upload_sessions")
                  .expire(Duration.ZERO));
      mongo
          .indexOps("upload_quota_guards")
          .createIndex(
              new Index()
                  .on("updatedAt", Sort.Direction.ASC)
                  .named("ttl_upload_quota_guards_24h")
                  .expire(Duration.ofHours(24)));
      mongo
          .indexOps("document_references")
          .createIndex(
              new Index()
                  .on("createdBy", Sort.Direction.ASC)
                  .on("createdAt", Sort.Direction.DESC)
                  .named("ix_document_created_by"));
      // The D4 search hints these two indexes (SearchCatalog).
      mongo
          .indexOps("document_references")
          .createIndex(
              new Index()
                  .on("patientId", Sort.Direction.ASC)
                  .on("search.date", Sort.Direction.DESC)
                  .named(SearchIndexes.IX_DOCUMENT_REFERENCES_PATIENT_DATE));
      mongo
          .indexOps("document_references")
          .createIndex(
              new Index()
                  .on("search.encounterId", Sort.Direction.ASC)
                  .named(SearchIndexes.IX_DOCUMENT_REFERENCES_ENCOUNTER_ID));
      mongo
          .indexOps("document_references")
          .createIndex(
              new Index()
                  .on("processing.state", Sort.Direction.ASC)
                  .on("createdAt", Sort.Direction.ASC)
                  .named("ix_document_processing_state_created_at"));
    };
  }
}
