package org.shp.audit.infra;

import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.Optional;
import org.bson.Document;
import org.shp.audit.domain.BreakGlassReview;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.FindAndModifyOptions;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.index.Index;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.stereotype.Repository;

/** Durable review state, separate from the immutable audit log. */
@Repository
public class MongoBreakGlassReviewStore {

  public static final String COLLECTION = "break_glass_reviews";

  private final MongoTemplate mongo;

  public MongoBreakGlassReviewStore(MongoTemplate mongo) {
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
                .on("status", Sort.Direction.ASC)
                .on("occurredAt", Sort.Direction.DESC)
                .on("_id", Sort.Direction.ASC)
                .named("ix_break_glass_review_status_time"));

    mongo
        .indexOps(COLLECTION)
        .createIndex(
            new Index()
                .on("patientId", Sort.Direction.ASC)
                .on("practitionerRef", Sort.Direction.ASC)
                .on("occurredAt", Sort.Direction.DESC)
                .named("ix_break_glass_review_patient_practitioner_time"));
  }

  /** Joins the inbox transaction; repeated events cannot reset a review. */
  public boolean add(BreakGlassReview review) {
    var result =
        mongo.upsert(
            Query.query(Criteria.where("_id").is(review.id())),
            new Update()
                .setOnInsert("patientId", review.patientId())
                .setOnInsert("actorSubject", review.actorSubject())
                .setOnInsert("practitionerRef", review.practitionerRef())
                .setOnInsert("reason", review.reason())
                .setOnInsert("occurredAt", Date.from(review.occurredAt()))
                .setOnInsert("status", BreakGlassReview.NEW),
            COLLECTION);
    return result.getUpsertedId() != null;
  }

  public Optional<BreakGlassReview> find(String id) {
    return Optional.ofNullable(mongo.findById(id, Document.class, COLLECTION))
        .map(MongoBreakGlassReviewStore::toReview);
  }

  /**
   * Finds the break-glass review for an emergency access entry: exact match on {@code eventId}
   * first, then the most recent break-glass review for the same {@code (patientId,
   * practitionerRef)} started at or before {@code occurredAt} (within {@code window}).
   */
  public Optional<BreakGlassReview> findForAccess(
      String eventId,
      String patientId,
      String practitionerRef,
      Instant occurredAt,
      java.time.Duration window) {
    Optional<BreakGlassReview> exact = find(eventId);
    if (exact.isPresent()) {
      return exact;
    }
    if (patientId == null || practitionerRef == null || occurredAt == null) {
      return Optional.empty();
    }
    Instant earliest = occurredAt.minus(window);
    Query query =
        Query.query(
                Criteria.where("patientId")
                    .is(patientId)
                    .and("practitionerRef")
                    .is(practitionerRef)
                    .and("occurredAt")
                    .lte(Date.from(occurredAt))
                    .gte(Date.from(earliest)))
            .with(Sort.by(Sort.Order.desc("occurredAt")))
            .limit(1);
    return Optional.ofNullable(mongo.findOne(query, Document.class, COLLECTION))
        .map(MongoBreakGlassReviewStore::toReview);
  }

  public List<BreakGlassReview> pending(int limit) {
    Query query =
        Query.query(Criteria.where("status").is(BreakGlassReview.NEW))
            .with(Sort.by(Sort.Order.desc("occurredAt"), Sort.Order.asc("_id")))
            .limit(limit);

    return mongo.find(query, Document.class, COLLECTION).stream()
        .map(MongoBreakGlassReviewStore::toReview)
        .toList();
  }

  /** Only one concurrent request can acknowledge a new review. */
  public Optional<BreakGlassReview> acknowledge(
      String id, String decision, String note, String reviewedBy, Instant reviewedAt) {

    Query query = Query.query(Criteria.where("_id").is(id).and("status").is(BreakGlassReview.NEW));

    Update update =
        new Update()
            .set("status", BreakGlassReview.ACKNOWLEDGED)
            .set("decision", decision)
            .set("note", note)
            .set("reviewedBy", reviewedBy)
            .set("reviewedAt", Date.from(reviewedAt));

    Document result =
        mongo.findAndModify(
            query,
            update,
            FindAndModifyOptions.options().returnNew(true),
            Document.class,
            COLLECTION);

    return Optional.ofNullable(result).map(MongoBreakGlassReviewStore::toReview);
  }

  private static BreakGlassReview toReview(Document d) {
    return new BreakGlassReview(
        d.getString("_id"),
        d.getString("patientId"),
        d.getString("actorSubject"),
        d.getString("practitionerRef"),
        d.getString("reason"),
        d.getDate("occurredAt").toInstant(),
        d.getString("status"),
        d.getString("decision"),
        d.getString("note"),
        d.getString("reviewedBy"),
        d.getDate("reviewedAt") == null ? null : d.getDate("reviewedAt").toInstant());
  }
}
