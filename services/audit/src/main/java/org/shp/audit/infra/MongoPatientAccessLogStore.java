package org.shp.audit.infra;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Date;
import java.util.List;
import org.bson.Document;
import org.shp.audit.domain.PatientAccessLogCursor;
import org.shp.audit.domain.PatientAccessLogEntry;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.BulkOperations;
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

  /** Entries whose projection is not confirmed yet; empty in normal operation. */
  public static final String PENDING_COLLECTION = "patient_access_log_pending";

  public static final Duration RETENTION = Duration.ofDays(365);

  /** An entry waiting for projection and the number of failed repair attempts. */
  public record Pending(PatientAccessLogEntry entry, int attempts) {}

  private final MongoTemplate mongo;

  public MongoPatientAccessLogStore(MongoTemplate mongo) {
    this.mongo = mongo;
  }

  public void ensureCollections() {
    createIfMissing(COLLECTION);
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
    createIfMissing(PENDING_COLLECTION);
    mongo
        .indexOps(PENDING_COLLECTION)
        .createIndex(
            new Index().on("dueAt", Sort.Direction.ASC).named("ix_patient_access_log_pending_due"));
    // An entry that can never be projected must not outlive the log itself.
    mongo
        .indexOps(PENDING_COLLECTION)
        .createIndex(
            new Index()
                .on("occurredAt", Sort.Direction.ASC)
                .expire(RETENTION)
                .named("ix_patient_access_log_pending_ttl"));
  }

  /** Another replica that starts at the same time can create the collection first. */
  private void createIfMissing(String collection) {
    if (mongo.collectionExists(collection)) {
      return;
    }
    try {
      mongo.createCollection(collection);
    } catch (RuntimeException e) {
      if (!mongo.collectionExists(collection)) {
        throw e;
      }
    }
  }

  /**
   * Runs after the audit inbox transaction; redelivered events with the same {@code eventId} are
   * idempotent no-ops.
   */
  public boolean add(PatientAccessLogEntry entry) {
    var result =
        mongo.upsert(
            Query.query(Criteria.where("_id").is(entry.eventId())), insertOnly(entry), COLLECTION);
    return result.getUpsertedId() != null;
  }

  /** Remembers an entry until {@link #removePending}. Joins the caller's transaction. */
  public void addPending(PatientAccessLogEntry entry, Instant dueAt) {
    mongo.upsert(
        Query.query(Criteria.where("_id").is(entry.eventId())),
        insertOnly(entry).setOnInsert("dueAt", Date.from(dueAt)).setOnInsert("attempts", 0),
        PENDING_COLLECTION);
  }

  /** {@link #add} for several entries in one round trip. */
  public void addAll(List<PatientAccessLogEntry> entries) {
    if (entries.isEmpty()) {
      return;
    }
    var bulk = mongo.bulkOps(BulkOperations.BulkMode.UNORDERED, COLLECTION);
    for (PatientAccessLogEntry entry : entries) {
      bulk.upsert(Query.query(Criteria.where("_id").is(entry.eventId())), insertOnly(entry));
    }
    bulk.execute();
  }

  /** {@link #addPending} for several entries in one round trip. */
  public void addPendingAll(List<PatientAccessLogEntry> entries, Instant dueAt) {
    if (entries.isEmpty()) {
      return;
    }
    var bulk = mongo.bulkOps(BulkOperations.BulkMode.ORDERED, PENDING_COLLECTION);
    for (PatientAccessLogEntry entry : entries) {
      bulk.upsert(
          Query.query(Criteria.where("_id").is(entry.eventId())),
          insertOnly(entry).setOnInsert("dueAt", Date.from(dueAt)).setOnInsert("attempts", 0));
    }
    bulk.execute();
  }

  /** Pending entries committed for these event ids, in no particular order. */
  public List<PatientAccessLogEntry> findPendingByIds(Collection<String> eventIds) {
    if (eventIds.isEmpty()) {
      return List.of();
    }
    return mongo
        .find(Query.query(Criteria.where("_id").in(eventIds)), Document.class, PENDING_COLLECTION)
        .stream()
        .map(MongoPatientAccessLogStore::toEntry)
        .toList();
  }

  public void removePendingAll(List<String> eventIds) {
    if (eventIds.isEmpty()) {
      return;
    }
    mongo.remove(Query.query(Criteria.where("_id").in(eventIds)), PENDING_COLLECTION);
  }

  /** At most {@code limit} entries that are due, longest waiting first (index on dueAt). */
  public List<Pending> duePending(Instant now, int limit) {
    return mongo
        .find(
            Query.query(Criteria.where("dueAt").lte(Date.from(now)))
                .with(Sort.by("dueAt"))
                .limit(limit),
            Document.class,
            PENDING_COLLECTION)
        .stream()
        .map(d -> new Pending(toEntry(d), d.getInteger("attempts", 0)))
        .toList();
  }

  /** Counts a failed attempt and moves the entry behind the others. */
  public void postponePending(String eventId, Instant dueAt) {
    mongo.updateFirst(
        Query.query(Criteria.where("_id").is(eventId)),
        new Update().set("dueAt", Date.from(dueAt)).inc("attempts", 1),
        PENDING_COLLECTION);
  }

  public void removePending(String eventId) {
    mongo.remove(Query.query(Criteria.where("_id").is(eventId)), PENDING_COLLECTION);
  }

  private static Update insertOnly(PatientAccessLogEntry entry) {
    return new Update()
        .setOnInsert("patientId", entry.patientId())
        .setOnInsert("occurredAt", Date.from(entry.occurredAt()))
        .setOnInsert("actorRole", entry.actorRole())
        .setOnInsert("actorFhirUser", entry.actorFhirUser())
        .setOnInsert("action", entry.action())
        .setOnInsert("purposeOfUse", entry.purposeOfUse())
        .setOnInsert("emergencyAccess", entry.emergencyAccess());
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
