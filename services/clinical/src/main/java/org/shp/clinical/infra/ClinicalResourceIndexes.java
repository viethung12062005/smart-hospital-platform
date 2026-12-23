package org.shp.clinical.infra;

import org.bson.Document;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.index.CompoundIndexDefinition;

/**
 * Creates {@code observations}, {@code conditions} and {@code allergy_intolerances} with their 03
 * §2.2 indexes at startup, idempotently (CLN-28, NFR-P3): without them every timeline and every
 * search by patient or visit scans the whole collection. The names are those of {@code
 * contracts/db/mongo-clinical.js} (the server's default name where the script gives none), because
 * MongoDB refuses the same keys under a second name.
 */
@Configuration
class ClinicalResourceIndexes {

  @Bean
  ApplicationRunner clinicalResourceCollections(MongoTemplate mongo) {
    return args -> ensure(mongo);
  }

  static void ensure(MongoTemplate mongo) {
    index(
        mongo,
        MongoObservations.COLLECTION,
        new Document("patientId", 1).append("search.category", 1).append("search.effective", -1),
        "ix_observations_patient_category_effective");
    index(
        mongo,
        MongoObservations.COLLECTION,
        new Document("search.encounterId", 1),
        "ix_observations_encounter_id");
    index(
        mongo,
        MongoConditions.COLLECTION,
        new Document("patientId", 1).append("search.recordedDate", -1),
        "patientId_1_search.recordedDate_-1");
    index(
        mongo,
        MongoConditions.COLLECTION,
        new Document("search.encounterId", 1),
        "search.encounterId_1");
    index(mongo, MongoAllergies.COLLECTION, new Document("patientId", 1), "patientId_1");
    uniqueIndex(
        mongo,
        org.shp.clinical.app.ConsentService.COLLECTION,
        new Document("patientId", 1).append("purpose", 1).append("version", -1),
        "ux_consents_patient_purpose_version");
    index(
        mongo,
        org.shp.clinical.app.ConsentService.COLLECTION,
        new Document("patientId", 1).append("recordedAt", -1),
        "ix_consents_patient_recorded_at");
  }

  private static void index(MongoTemplate mongo, String collection, Document keys, String name) {
    if (!mongo.collectionExists(collection)) {
      mongo.createCollection(collection);
    }
    mongo.indexOps(collection).createIndex(new CompoundIndexDefinition(keys).named(name));
  }

  private static void uniqueIndex(
      MongoTemplate mongo, String collection, Document keys, String name) {
    if (!mongo.collectionExists(collection)) {
      mongo.createCollection(collection);
    }
    mongo.indexOps(collection).createIndex(new CompoundIndexDefinition(keys).named(name).unique());
  }
}
