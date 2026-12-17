package org.shp.document.app;

import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.bson.Document;
import org.shp.document.config.BlobStoreProperties;
import org.shp.document.domain.BlobStore;
import org.shp.document.domain.BlobStore.BlobEntry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * DOC-11: removes uploads that never completed and patient blobs that no document or open upload
 * session refers to. Safe to run again and on several replicas.
 */
@Component
@ConditionalOnProperty(name = "shp.jobs.enabled", havingValue = "true", matchIfMissing = true)
public class DocumentCleanupJob {

  private static final String PREFIX = "patients/";
  private static final int BATCH = 500;
  private static final Logger LOG = LoggerFactory.getLogger(DocumentCleanupJob.class);

  private final MongoTemplate mongo;
  private final BlobStore blobs;
  private final BlobStoreProperties props;
  private final MeterRegistry meters;
  private final Clock clock;
  private final Duration pendingUploadTtl;
  private final Duration orphanMinAge;

  public DocumentCleanupJob(
      MongoTemplate mongo,
      BlobStore blobs,
      BlobStoreProperties props,
      MeterRegistry meters,
      Clock clock,
      @Value("${shp.cleanup.pending-upload-ttl:PT24H}") Duration pendingUploadTtl,
      @Value("${shp.cleanup.orphan-min-age:PT30M}") Duration orphanMinAge) {
    this.mongo = mongo;
    this.blobs = blobs;
    this.props = props;
    this.meters = meters;
    this.clock = clock;
    this.pendingUploadTtl = pendingUploadTtl;
    this.orphanMinAge = orphanMinAge;
  }

  /** How many expired uploads and orphan blobs one run removed. */
  public record CleanupReport(int pendingUploads, int orphanBlobs) {}

  @Scheduled(cron = "${shp.cleanup.cron:0 0 * * * *}")
  void scheduled() {
    runOnce();
  }

  public CleanupReport runOnce() {
    Instant now = clock.instant();
    var report = new CleanupReport(removeExpiredUploads(now), removeOrphanBlobs(now));
    LOG.info(
        "Document cleanup removed {} expired uploads and {} orphan blobs",
        report.pendingUploads(),
        report.orphanBlobs());
    return report;
  }

  private int removeExpiredUploads(Instant now) {
    Criteria expired =
        Criteria.where("processing.state")
            .is("pending-upload")
            .and("createdAt")
            .lt(Date.from(now.minus(pendingUploadTtl)));
    Query ids = Query.query(expired);
    ids.fields().include("_id");
    int removed = 0;
    for (Document candidate : mongo.find(ids, Document.class, UploadService.DOCUMENTS)) {
      String documentId = candidate.getString("_id");
      // The row goes first, guarded by its state: an upload completed in the meantime keeps its
      // file. A blob left behind by a failure here is picked up as an orphan later.
      Document document =
          mongo.findAndRemove(
              Query.query(
                  Criteria.where("_id")
                      .is(documentId)
                      .and("processing.state")
                      .is("pending-upload")),
              Document.class,
              UploadService.DOCUMENTS);
      if (document == null) {
        continue;
      }
      mongo.remove(
          Query.query(Criteria.where("documentId").is(documentId)), UploadService.SESSIONS);
      Document blob = document.get("blob", Document.class);
      if (blob != null) {
        delete(blob.getString("container"), blob.getString("path"));
      }
      count("pending-upload");
      removed++;
    }
    return removed;
  }

  private int removeOrphanBlobs(Instant now) {
    Instant newest = now.minus(orphanMinAge);
    List<String> old =
        blobs.list(props.documentsContainer(), PREFIX).stream()
            .filter(b -> b.lastModified() != null && b.lastModified().isBefore(newest))
            .map(BlobEntry::path)
            .toList();
    int removed = 0;
    for (int from = 0; from < old.size(); from += BATCH) {
      List<String> batch = old.subList(from, Math.min(from + BATCH, old.size()));
      // Read after listing: a row is always written before its upload link is signed.
      Set<String> referenced = referenced(batch, now);
      for (String path : batch) {
        if (!referenced.contains(path) && delete(props.documentsContainer(), path)) {
          count("orphan-blob");
          removed++;
        }
      }
    }
    return removed;
  }

  private Set<String> referenced(List<String> paths, Instant now) {
    Set<String> referenced = new HashSet<>();
    Query documents =
        Query.query(
            new Criteria()
                .orOperator(
                    Criteria.where("blob.path").in(paths),
                    Criteria.where("blob.uploadPath").in(paths)));
    documents.fields().include("blob.path", "blob.uploadPath");
    for (Document document : mongo.find(documents, Document.class, UploadService.DOCUMENTS)) {
      Document blob = document.get("blob", Document.class);
      referenced.add(blob.getString("path"));
      referenced.add(blob.getString("uploadPath"));
    }
    Query sessions =
        Query.query(
            Criteria.where("blobPath")
                .in(paths)
                .and("state")
                .is("open")
                .and("expiresAt")
                .gt(Date.from(now)));
    for (Document session : mongo.find(sessions, Document.class, UploadService.SESSIONS)) {
      referenced.add(session.getString("blobPath"));
    }
    return referenced;
  }

  /** Returns whether the blob was deleted; a storage error is left to the next run. */
  private boolean delete(String container, String path) {
    try {
      return blobs.delete(container, path);
    } catch (RuntimeException e) {
      LOG.warn("Deleting a blob failed: {}", e.getClass().getSimpleName());
      return false;
    }
  }

  private void count(String type) {
    meters.counter("shp.document.cleanup", "type", type).increment();
  }
}
