package org.shp.audit.app;

import com.azure.storage.blob.BlobContainerClient;
import com.azure.storage.blob.models.BlobItem;
import com.azure.storage.blob.models.BlobListDetails;
import com.azure.storage.blob.models.ListBlobsOptions;
import java.time.Clock;
import java.time.Instant;
import java.util.Comparator;
import java.util.Date;
import java.util.List;
import org.bson.Document;
import org.shp.audit.domain.AuditBatch;
import org.shp.audit.infra.AuditSpool;
import org.shp.audit.infra.WormAuditLog;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Restartable backfill for {@code patient_access_log} from the existing audit store ({@code
 * audit_spool} and, when readable, WORM NDJSON blobs). Checkpoints progress per blob in {@code
 * patient_access_log_backfill_state} so an interrupted run resumes from the next unprocessed blob
 * and never duplicates entries.
 */
public class PatientAccessLogBackfill {

  public static final String STATE_COLLECTION = "patient_access_log_backfill_state";
  public static final String STATE_ID = "default";

  private static final Logger log = LoggerFactory.getLogger(PatientAccessLogBackfill.class);
  private static final JsonMapper JSON = JsonMapper.builder().build();

  public record Result(
      int processedBlobs, int inserted, String lastProcessedBlob, boolean wormRead) {}

  private final MongoTemplate mongo;
  private final PatientAccessLogService accessLog;
  private final BlobContainerClient container;
  private final Clock clock;

  public PatientAccessLogBackfill(
      MongoTemplate mongo,
      PatientAccessLogService accessLog,
      BlobContainerClient container,
      Clock clock) {
    this.mongo = mongo;
    this.accessLog = accessLog;
    this.container = container;
    this.clock = clock;
  }

  public void ensureCollections() {
    if (!mongo.collectionExists(STATE_COLLECTION)) {
      mongo.createCollection(STATE_COLLECTION);
    }
  }

  /**
   * Runs or resumes the backfill. Idempotent: safe to invoke on every restart or after an
   * interruption.
   */
  public Result run() {
    ensureCollections();
    Document state = mongo.findById(STATE_ID, Document.class, STATE_COLLECTION);
    String lastBlob = state == null ? null : state.getString("lastProcessedBlob");
    int processedBlobs = 0;
    int inserted = 0;

    markRunning(lastBlob);

    // 1. Backfill any records currently waiting in audit_spool.
    inserted += backfillSpool();

    // 2. Backfill from WORM blobs if configured and readable.
    boolean wormRead = false;
    if (container != null) {
      try {
        var options =
            new ListBlobsOptions()
                .setPrefix("v1/")
                .setDetails(new BlobListDetails().setRetrieveMetadata(true));
        List<BlobItem> blobs =
            container.listBlobs(options, null).stream()
                .filter(b -> b.getName() != null && b.getName().endsWith(".ndjson"))
                .sorted(Comparator.comparing(BlobItem::getName))
                .toList();
        wormRead = true;

        for (BlobItem item : blobs) {
          String name = item.getName();
          if (lastBlob != null && name.compareTo(lastBlob) <= 0) {
            continue;
          }
          String content = container.getBlobClient(name).downloadContent().toString();
          String hash =
              item.getMetadata() == null
                  ? null
                  : item.getMetadata().get(WormAuditLog.HASH_METADATA);
          if (!AuditBatch.isComplete(content, hash)) {
            log.warn("Skipping incomplete or unverified audit blob during backfill: {}", name);
            continue;
          }
          String[] lines = content.split("\n", -1);
          for (int i = 1; i < lines.length - 1; i++) {
            inserted += processLine(lines[i]);
          }
          lastBlob = name;
          processedBlobs++;
          checkpoint(lastBlob, processedBlobs, inserted);
        }
      } catch (RuntimeException e) {
        markFailed(lastBlob);
        log.warn(
            "Patient access log WORM backfill interrupted (will resume on next run): {}",
            e.toString());
        return new Result(processedBlobs, inserted, lastBlob, wormRead);
      }
    }

    markCompleted(lastBlob, processedBlobs, inserted);
    return new Result(processedBlobs, inserted, lastBlob, wormRead);
  }

  private int backfillSpool() {
    int inserted = 0;
    Query query = new Query();
    query.fields().include("line");
    try (var docs = mongo.stream(query, Document.class, AuditSpool.SPOOL)) {
      var it = docs.iterator();
      while (it.hasNext()) {
        Document doc = it.next();
        inserted += processLine(doc.getString("line"));
      }
    }
    return inserted;
  }

  private int processLine(String line) {
    if (line == null || line.isBlank()) {
      return 0;
    }
    try {
      JsonNode node = JSON.readTree(line);
      String eventId = node.path("eventId").asString("");
      if (eventId.isBlank()) {
        return 0;
      }
      return accessLog.onRecorded(eventId, node) ? 1 : 0;
    } catch (RuntimeException e) {
      return 0;
    }
  }

  private void markRunning(String lastBlob) {
    Update update =
        new Update().set("status", "running").set("updatedAt", Date.from(clock.instant()));
    if (lastBlob != null) {
      update.set("lastProcessedBlob", lastBlob);
    }
    mongo.upsert(Query.query(Criteria.where("_id").is(STATE_ID)), update, STATE_COLLECTION);
  }

  private void checkpoint(String lastBlob, int processedBlobs, int inserted) {
    Update update =
        new Update()
            .set("status", "running")
            .set("lastProcessedBlob", lastBlob)
            .set("lastRunProcessedBlobs", processedBlobs)
            .set("lastRunInserted", inserted)
            .set("updatedAt", Date.from(clock.instant()));
    mongo.upsert(Query.query(Criteria.where("_id").is(STATE_ID)), update, STATE_COLLECTION);
  }

  private void markCompleted(String lastBlob, int processedBlobs, int inserted) {
    Instant now = clock.instant();
    Update update =
        new Update()
            .set("status", "completed")
            .set("lastRunProcessedBlobs", processedBlobs)
            .set("lastRunInserted", inserted)
            .set("updatedAt", Date.from(now))
            .set("completedAt", Date.from(now));
    if (lastBlob != null) {
      update.set("lastProcessedBlob", lastBlob);
    }
    mongo.upsert(Query.query(Criteria.where("_id").is(STATE_ID)), update, STATE_COLLECTION);
  }

  private void markFailed(String lastBlob) {
    Update update =
        new Update().set("status", "failed").set("updatedAt", Date.from(clock.instant()));
    if (lastBlob != null) {
      update.set("lastProcessedBlob", lastBlob);
    }
    mongo.upsert(Query.query(Criteria.where("_id").is(STATE_ID)), update, STATE_COLLECTION);
  }
}
