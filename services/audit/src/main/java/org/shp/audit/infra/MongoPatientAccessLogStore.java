package org.shp.audit.infra;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import org.bson.Document;
import org.shp.audit.domain.PatientAccessLogCursor;
import org.shp.audit.domain.PatientAccessLogEntry;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.index.Index;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.stereotype.Repository;

/**
 * MongoDB store for {@code patient_access_log} (05 §1.3, 11 A7/A8): 365-day TTL on {@code
 * occurredAt}, indexed by {@code (patientId, occurredAt desc, _id desc)}, idempotent on {@code _id
 * = eventId}.
 */
@Repository
public class MongoPatientAccessLogStore {

  public static final String COLLECTION = "patient_access_log";
  public static final Duration RETENTION = Duration.ofDays(365);

  private final MongoTemplate mongo;

  public MongoPatientAccessLogStore(MongoTemplate mongo) {
    this.mongo = mongo;
  }

  public void ensureCollections() {
    if (!mongo.collectionExists(COLLECTION)) {
      mongo.createCollection(COLLECTION);
    }
    mongo
        .indexOps(COLLECTION)
        .createIndex(
            new Index()
                .on("patientId", Sort.Direction.ASC)
                .on("occurredAt", Sort.Direction.DESC)
                .on("_id", Sort.Direction.DESC)
                .named("ix_patient_access_log_patient_time"));
    mongo
        .indexOps(COLLECTION)
        .createIndex(
            new Index()
                .on("occurredAt", Sort.Direction.ASC)
                .expire(RETENTION)
                .named("ix_patient_access_log_ttl"));
  }

  /**
   * Runs after the audit inbox transaction; redelivered events with the same {@code eventId} are
   * idempotent no-ops.
   */
  public boolean add(PatientAccessLogEntry entry) {
    var result =
        mongo.upsert(
            Query.query(Criteria.where("_id").is(entry.eventId())),
            new Update()
                .setOnInsert("patientId", entry.patientId())
                .setOnInsert("occurredAt", Date.from(entry.occurredAt()))
                .setOnInsert("actorRole", entry.actorRole())
                .setOnInsert("actorFhirUser", entry.actorFhirUser())
                .setOnInsert("action", entry.action())
                .setOnInsert("purposeOfUse", entry.purposeOfUse())
                .setOnInsert("emergencyAccess", entry.emergencyAccess()),
            COLLECTION);
    return result.getUpsertedId() != null;
  }

  /**
   * Returns up to {@code limit + 1} entries for {@code patientId} with {@code occurredAt >= since},
   * newest first, applying keyset pagination when {@code cursor != null}.
   */
  public List<PatientAccessLogEntry> findPage(
      String patientId, Instant since, int limit, PatientAccessLogCursor cursor) {
    List<Criteria> filters = new ArrayList<>();
    filters.add(Criteria.where("patientId").is(patientId));
    filters.add(Criteria.where("occurredAt").gte(Date.from(since)));
    if (cursor != null) {
      Date cursorTime = Date.from(cursor.occurredAt());
      filters.add(
          new Criteria()
              .orOperator(
                  Criteria.where("occurredAt").lt(cursorTime),
                  Criteria.where("occurredAt").is(cursorTime).and("_id").lt(cursor.eventId())));
    }
    Query query =
        Query.query(new Criteria().andOperator(filters))
            .with(Sort.by(Sort.Order.desc("occurredAt"), Sort.Order.desc("_id")))
            .limit(limit + 1);
    return mongo.find(query, Document.class, COLLECTION).stream()
        .map(MongoPatientAccessLogStore::toEntry)
        .toList();
  }

  private static PatientAccessLogEntry toEntry(Document d) {
    return new PatientAccessLogEntry(
        d.getString("_id"),
        d.getString("patientId"),
        d.getDate("occurredAt").toInstant(),
        d.getString("actorRole"),
        d.getString("actorFhirUser"),
        d.getString("action"),
        d.getString("purposeOfUse"),
        Boolean.TRUE.equals(d.getBoolean("emergencyAccess")));
  }
}
