package org.shp.audit.app;

import com.azure.storage.blob.BlobContainerClient;
import com.azure.storage.blob.models.BlobItem;
import com.azure.storage.blob.models.BlobListDetails;
import com.azure.storage.blob.models.ListBlobsOptions;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Date;
import java.util.UUID;
import java.util.function.Supplier;
import org.bson.Document;
import org.shp.audit.domain.AuditBatch;
import org.shp.audit.infra.AuditSpool;
import org.shp.audit.infra.MongoPatientAccessLogStore;
import org.shp.audit.infra.WormAuditLog;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.mongodb.core.FindAndModifyOptions;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * One-time, restartable backfill of {@code patient_access_log} from the existing audit store
 * ({@code audit_spool}, then the WORM NDJSON blobs of the last 365 days).
 *
 * <p>State lives in {@code patient_access_log_backfill_state}, one document per run id. A lease in
 * that document lets only one replica work at a time. WORM blobs are read one UTC day at a time,
 * oldest first, and a day is checkpointed only when all its blobs are done, so blob names and their
 * order never matter; an interrupted day is read again, which is harmless because entries are
 * idempotent on {@code eventId}. A completed run id never reads the store again: set a new run id
 * to repeat the backfill.
 */
public class PatientAccessLogBackfill {

  public static final String STATE_COLLECTION = "patient_access_log_backfill_state";
  public static final String DEFAULT_RUN_ID = "initial";

  private static final Duration LEASE = Duration.ofMinutes(10);
  private static final DateTimeFormatter DAY_PATH = DateTimeFormatter.ofPattern("yyyy/MM/dd");
  private static final Logger log = LoggerFactory.getLogger(PatientAccessLogBackfill.class);
  private static final JsonMapper JSON = JsonMapper.builder().build();

  public enum Status {
    /** This call finished the run. */
    COMPLETED,
    /** The run was finished earlier; nothing was read. */
    ALREADY_COMPLETED,
    /** Another replica holds the lease. */
    BUSY,
    /** Interrupted; the next call resumes at the first unfinished day. */
    FAILED
  }

  public record Result(Status status, int processedBlobs, int inserted) {
    public boolean finished() {
      return status == Status.COMPLETED || status == Status.ALREADY_COMPLETED;
    }
  }

  private final MongoTemplate mongo;
  private final PatientAccessLogService accessLog;
  private final Supplier<BlobContainerClient> container;
  private final String runId;
  private final Clock clock;
  private final String owner = UUID.randomUUID().toString();

  /**
   * @param container resolved on first use inside {@link #run()}, never at startup; {@code null}
   *     when blob storage is not configured
   */
  public PatientAccessLogBackfill(
      MongoTemplate mongo,
      PatientAccessLogService accessLog,
      Supplier<BlobContainerClient> container,
      String runId,
      Clock clock) {
    this.mongo = mongo;
    this.accessLog = accessLog;
    this.container = container;
    this.runId = runId;
    this.clock = clock;
  }

  /** Runs or resumes the backfill; safe to call at any time and from several replicas. */
  public Result run() {
    Document state = mongo.findById(runId, Document.class, STATE_COLLECTION);
    if (state != null && "completed".equals(state.getString("status"))) {
      return new Result(Status.ALREADY_COMPLETED, 0, 0);
    }
    state = acquireLease();
    if (state == null) {
      return new Result(Status.BUSY, 0, 0);
    }
    int blobs = 0;
    int inserted = 0;
    try {
      // The spool first: a record flushed meanwhile is already in a blob when the blobs are read.
      inserted += backfillSpool();
      if (container != null) {
        BlobContainerClient client = container.get();
        LocalDate today = LocalDate.ofInstant(clock.instant(), ZoneOffset.UTC);
        LocalDate day = today.minusDays(MongoPatientAccessLogStore.RETENTION.toDays());
        String done = state.getString("lastCompletedDay");
        if (done != null && LocalDate.parse(done).plusDays(1).isAfter(day)) {
          day = LocalDate.parse(done).plusDays(1);
        }
        for (; !day.isAfter(today); day = day.plusDays(1)) {
          var options =
              new ListBlobsOptions()
                  .setPrefix("v1/" + DAY_PATH.format(day) + "/")
                  .setDetails(new BlobListDetails().setRetrieveMetadata(true));
          // Iterated page by page; one blob (at most one audit batch) is in memory at a time.
          for (BlobItem item : client.listBlobs(options, null)) {
            if (!item.getName().endsWith(".ndjson")) {
              continue;
            }
            inserted += backfillBlob(client, item);
            blobs++;
            if (!updateOwned(new Update())) {
              return new Result(Status.BUSY, blobs, inserted);
            }
          }
          // Today is still being written: a resumed run must read it again.
          if (day.isBefore(today)
              && !updateOwned(new Update().set("lastCompletedDay", day.toString()))) {
            return new Result(Status.BUSY, blobs, inserted);
          }
        }
      }
      Date now = Date.from(clock.instant());
      boolean owned =
          updateOwned(
              new Update()
                  .set("status", "completed")
                  .set("completedAt", now)
                  .set("wormRead", container != null)
                  .set("lastRunProcessedBlobs", blobs)
                  .set("lastRunInserted", inserted));
      return new Result(owned ? Status.COMPLETED : Status.BUSY, blobs, inserted);
    } catch (RuntimeException e) {
      log.warn(
          "Patient access log backfill interrupted, will resume: {}", e.getClass().getSimpleName());
      release();
      return new Result(Status.FAILED, blobs, inserted);
    }
  }

  /** Returns the state document, or {@code null} when another replica works or has finished. */
  private Document acquireLease() {
    Instant now = clock.instant();
    Query free =
        Query.query(
            Criteria.where("_id")
                .is(runId)
                .and("status")
                .ne("completed")
                .orOperator(
                    Criteria.where("leaseUntil").is(null),
                    Criteria.where("leaseUntil").lt(Date.from(now))));
    Update take =
        new Update()
            .set("status", "running")
            .set("leaseOwner", owner)
            .set("leaseUntil", Date.from(now.plus(LEASE)))
            .set("updatedAt", Date.from(now));
    try {
      return mongo.findAndModify(
          free,
          take,
          FindAndModifyOptions.options().upsert(true).returnNew(true),
          Document.class,
          STATE_COLLECTION);
    } catch (DuplicateKeyException e) {
      return null; // the document exists but is leased or completed
    }
  }

  /** Applies the update and renews the lease; false when the lease was lost. */
  private boolean updateOwned(Update update) {
    Instant now = clock.instant();
    update.set("leaseUntil", Date.from(now.plus(LEASE))).set("updatedAt", Date.from(now));
    return mongo.updateFirst(owned(), update, STATE_COLLECTION).getMatchedCount() == 1;
  }

  private void release() {
    try {
      mongo.updateFirst(
          owned(),
          new Update()
              .set("status", "failed")
              .set("updatedAt", Date.from(clock.instant()))
              .unset("leaseUntil"),
          STATE_COLLECTION);
    } catch (RuntimeException e) {
      log.warn(
          "Backfill lease not released, it expires by itself: {}", e.getClass().getSimpleName());
    }
  }

  private Query owned() {
    return Query.query(Criteria.where("_id").is(runId).and("leaseOwner").is(owner));
  }

  private int backfillBlob(BlobContainerClient client, BlobItem item) {
    String name = item.getName();
    String content = client.getBlobClient(name).downloadContent().toString();
    String hash =
        item.getMetadata() == null ? null : item.getMetadata().get(WormAuditLog.HASH_METADATA);
    if (!AuditBatch.isComplete(content, hash)) {
      // Its records are still in the spool or in a later batch (05 §1.2).
      log.warn("Skipping incomplete or unverified audit blob during backfill: {}", name);
      return 0;
    }
    return content.lines().skip(1).mapToInt(this::processLine).sum();
  }

  private int backfillSpool() {
    int inserted = 0;
    Query query = new Query();
    query.fields().include("line");
    try (var docs = mongo.stream(query, Document.class, AuditSpool.SPOOL)) {
      var it = docs.iterator();
      while (it.hasNext()) {
        inserted += processLine(it.next().getString("line"));
      }
    }
    return inserted;
  }

  /** Skips an unreadable line; a database error propagates so the day is not checkpointed. */
  private int processLine(String line) {
    if (line == null || line.isBlank()) {
      return 0;
    }
    JsonNode node;
    try {
      node = JSON.readTree(line);
    } catch (JacksonException e) {
      return 0;
    }
    return accessLog.onRecorded(node.path("eventId").asString(""), node) ? 1 : 0;
  }
}
