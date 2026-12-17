package org.shp.audit.infra;

import java.time.Clock;
import java.time.Instant;
import java.util.Date;
import java.util.Optional;
import java.util.UUID;
import org.bson.Document;
import org.shp.audit.domain.AuditExport;
import org.shp.audit.domain.AuditExportRequest;
import org.shp.audit.domain.AuditExportStatus;
import org.shp.web.errors.ShpException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.FindAndModifyOptions;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.index.Index;
import org.springframework.data.mongodb.core.index.PartialIndexFilter;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;

/** Durable export jobs and atomic per-user concurrency limits. */
public class AuditExportRepository {

  public static final String COLLECTION = "audit_exports";

  private final MongoTemplate mongo;
  private final Clock clock;

  public AuditExportRepository(MongoTemplate mongo, Clock clock) {
    this.mongo = mongo;
    this.clock = clock;
  }

  /** Creates the indexes required for safe reservation and job claiming. */
  public void ensureCollections() {
    var indexes = mongo.indexOps(COLLECTION);

    indexes.createIndex(
        new Index()
            .on("owner", Sort.Direction.ASC)
            .on("activeSlot", Sort.Direction.ASC)
            .unique()
            .partial(PartialIndexFilter.of(Criteria.where("activeSlot").exists(true)))
            .named("ux_export_owner_active_slot"));

    indexes.createIndex(
        new Index()
            .on("status", Sort.Direction.ASC)
            .on("createdAt", Sort.Direction.ASC)
            .named("ix_export_status_created"));

    indexes.createIndex(
        new Index()
            .on("status", Sort.Direction.ASC)
            .on("expiresAt", Sort.Direction.ASC)
            .named("ix_export_status_expires"));
  }

  /**
   * Reserves one of three slots using the unique MongoDB index.
   *
   * <p>The reservation and the job are the same document, so there is no separate counter that can
   * become inconsistent.
   */
  public AuditExport create(String owner, AuditExportRequest request, boolean hideReason) {

    String id = UUID.randomUUID().toString();

    Instant now = clock.instant();

    for (int slot = 1; slot <= AuditExportRequest.MAX_CONCURRENT_EXPORTS; slot++) {

      Document criteria =
          new Document("from", request.from().toString())
              .append("to", request.to().toString())
              .append(
                  "patientId", request.patientId() == null ? null : request.patientId().toString())
              .append("format", request.format())
              .append("purpose", request.purpose());

      Document job =
          new Document("_id", id)
              .append("owner", owner)
              .append("request", criteria)
              .append("hideReason", hideReason)
              .append("activeSlot", slot)
              .append("status", AuditExportStatus.PENDING.name())
              .append("createdAt", Date.from(now));

      try {
        mongo.insert(job, COLLECTION);

        return toExport(job);

      } catch (DuplicateKeyException e) {
        // Another request already owns this slot.
        // Try the next slot instead.
      }
    }

    throw new ShpException("rate-limited", "At most three concurrent audit exports are allowed");
  }

  /** Finds a job only when it belongs to the caller. */
  public Optional<AuditExport> findOwned(String id, String owner) {

    Document job =
        mongo.findOne(
            Query.query(Criteria.where("_id").is(id).and("owner").is(owner)),
            Document.class,
            COLLECTION);

    return Optional.ofNullable(job).map(AuditExportRepository::toExport);
  }

  /** Atomically claims the oldest pending job. */
  public Optional<AuditExport> claimNext() {

    Query query =
        Query.query(Criteria.where("status").is(AuditExportStatus.PENDING.name()))
            .with(Sort.by("createdAt", "_id"));

    Update update =
        new Update()
            .set("status", AuditExportStatus.RUNNING.name())
            .set("startedAt", Date.from(clock.instant()));

    Document job =
        mongo.findAndModify(
            query,
            update,
            FindAndModifyOptions.options().returnNew(true),
            Document.class,
            COLLECTION);

    return Optional.ofNullable(job).map(AuditExportRepository::toExport);
  }

  /** Completes a running job and releases its active slot atomically. */
  public boolean complete(String id, String blobName, long rowCount) {

    if (blobName == null
        || blobName.isBlank()
        || rowCount < 0
        || rowCount > AuditExportRequest.MAX_ROWS) {
      throw new IllegalArgumentException("Invalid export result");
    }

    Instant now = clock.instant();

    Update update =
        new Update()
            .set("status", AuditExportStatus.COMPLETED.name())
            .set("completedAt", Date.from(now))
            .set("expiresAt", Date.from(now.plus(AuditExportRequest.RETENTION)))
            .set("blobName", blobName)
            .set("rowCount", rowCount)
            .unset("activeSlot")
            .unset("errorCode");

    return mongo.updateFirst(runningJob(id), update, COLLECTION).getModifiedCount() == 1;
  }

  /** Fails a running job and releases its active slot atomically. */
  public boolean fail(String id, String errorCode) {

    if (errorCode == null || !errorCode.matches("[a-z0-9-]{1,64}")) {
      throw new IllegalArgumentException("Invalid export error code");
    }

    Update update =
        new Update()
            .set("status", AuditExportStatus.FAILED.name())
            .set("completedAt", Date.from(clock.instant()))
            .set("errorCode", errorCode)
            .set("cleanupPending", true)
            .unset("activeSlot");

    return mongo.updateFirst(runningJob(id), update, COLLECTION).getModifiedCount() == 1;
  }

  /** Returns one completed export whose file must be deleted. */
  public Optional<AuditExport> findExpired() {

    Query query =
        Query.query(
                Criteria.where("status")
                    .is(AuditExportStatus.COMPLETED.name())
                    .and("expiresAt")
                    .lte(Date.from(clock.instant())))
            .with(Sort.by("expiresAt", "_id"));

    Document job = mongo.findOne(query, Document.class, COLLECTION);

    return Optional.ofNullable(job).map(AuditExportRepository::toExport);
  }

  /** Marks an export expired after its blob has been deleted. */
  public boolean markExpired(String id) {

    Query query =
        Query.query(
            Criteria.where("_id")
                .is(id)
                .and("status")
                .is(AuditExportStatus.COMPLETED.name())
                .and("expiresAt")
                .lte(Date.from(clock.instant())));

    Update update = new Update().set("status", AuditExportStatus.EXPIRED.name()).unset("blobName");

    return mongo.updateFirst(query, update, COLLECTION).getModifiedCount() == 1;
  }

  /** Fails abandoned jobs without allowing a second worker to claim them. */
  public long recoverAbandoned(Instant cutoff) {

    Query query =
        Query.query(
            Criteria.where("status")
                .is(AuditExportStatus.RUNNING.name())
                .and("startedAt")
                .lte(Date.from(cutoff)));

    Update update =
        new Update()
            .set("status", AuditExportStatus.FAILED.name())
            .set("completedAt", Date.from(clock.instant()))
            .set("errorCode", "dependency-unavailable")
            .set("cleanupPending", true)
            .unset("activeSlot");

    return mongo.updateMulti(query, update, COLLECTION).getModifiedCount();
  }

  /** Finds a failed export that may have left a partially written blob. */
  public Optional<AuditExport> findFailedForCleanup() {

    Query query =
        Query.query(
                Criteria.where("status")
                    .is(AuditExportStatus.FAILED.name())
                    .and("cleanupPending")
                    .is(true))
            .with(Sort.by("completedAt", "_id"));

    Document job = mongo.findOne(query, Document.class, COLLECTION);

    return Optional.ofNullable(job).map(AuditExportRepository::toExport);
  }

  /** Records successful cleanup without changing the FAILED status. */
  public boolean markFailedCleaned(String id) {

    Query query =
        Query.query(
            Criteria.where("_id")
                .is(id)
                .and("status")
                .is(AuditExportStatus.FAILED.name())
                .and("cleanupPending")
                .is(true));

    return mongo
            .updateFirst(query, new Update().unset("cleanupPending").unset("blobName"), COLLECTION)
            .getModifiedCount()
        == 1;
  }

  private static Query runningJob(String id) {

    return Query.query(
        Criteria.where("_id").is(id).and("status").is(AuditExportStatus.RUNNING.name()));
  }

  private static AuditExport toExport(Document job) {

    Document criteria = job.get("request", Document.class);

    String patient = criteria.getString("patientId");

    AuditExportRequest request =
        new AuditExportRequest(
            Instant.parse(criteria.getString("from")),
            Instant.parse(criteria.getString("to")),
            patient == null ? null : UUID.fromString(patient),
            criteria.getString("format"),
            criteria.getString("purpose"));

    Number rows = (Number) job.get("rowCount");

    return new AuditExport(
        job.getString("_id"),
        job.getString("owner"),
        request,
        job.getBoolean("hideReason", true),
        AuditExportStatus.valueOf(job.getString("status")),
        instant(job, "createdAt"),
        instant(job, "startedAt"),
        instant(job, "completedAt"),
        instant(job, "expiresAt"),
        job.getString("blobName"),
        rows == null ? null : rows.longValue(),
        job.getString("errorCode"));
  }

  private static Instant instant(Document doc, String field) {

    Date value = doc.getDate(field);

    return value == null ? null : value.toInstant();
  }
}
