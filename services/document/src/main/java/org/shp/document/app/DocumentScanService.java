package org.shp.document.app;

import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.bson.Document;
import org.shp.data.mongo.MongoMessaging;
import org.shp.data.mongo.MongoOutbox;
import org.shp.document.config.BlobStoreProperties;
import org.shp.document.domain.BlobStore;
import org.shp.document.domain.DocumentFileValidator;
import org.shp.document.domain.MalwareScanner;
import org.shp.document.domain.MalwareScanner.Verdict;
import org.shp.events.CloudEvents;
import org.shp.events.audit.AuditActions;
import org.shp.events.audit.AuditRecord;
import org.shp.events.audit.AuditRecordBuilder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Scan result handling (10-api-document §2, US-036). A clean file becomes {@code available} and
 * emits {@code document-uploaded}; an infected file moves to the quarantine container and emits an
 * audit record only; a scan that still fails after the retries leaves the document {@code
 * scanning}.
 *
 * <p>The upload link stays valid after the verdict, so the uploaded object is never released. The
 * scanned bytes are written to a path that no upload link is signed for (05 §2), and the document
 * points there.
 */
@Service
public class DocumentScanService {

  static final int MAX_RETRIES = 3;

  private static final String SERVICE = "document";
  private static final String SCANNING = "scanning";
  private static final Logger LOG = LoggerFactory.getLogger(DocumentScanService.class);

  private final MongoTemplate mongo;
  private final TransactionTemplate tx;
  private final BlobStore blobs;
  private final MongoOutbox outbox;
  private final BlobStoreProperties props;
  private final MeterRegistry meters;
  private final Clock clock;
  private final Duration retryDelay;

  public DocumentScanService(
      MongoTemplate mongo,
      TransactionTemplate tx,
      BlobStore blobs,
      MongoOutbox outbox,
      BlobStoreProperties props,
      MeterRegistry meters,
      Clock clock,
      @Value("${shp.scan.retry-delay:PT2S}") Duration retryDelay) {
    this.mongo = mongo;
    this.tx = tx;
    this.blobs = blobs;
    this.outbox = outbox;
    this.props = props;
    this.meters = meters;
    this.clock = clock;
    this.retryDelay = retryDelay;
  }

  /** What one call did to the document. */
  public enum Result {
    AVAILABLE,
    QUARANTINED,
    /** No verdict or the object is not the verified one: still {@code scanning}, alert raised. */
    FAILED,
    /** The document is not waiting for a scan (unknown, already handled). */
    SKIPPED
  }

  private record Scanned(Verdict verdict, byte[] content) {}

  /**
   * Scans the uploaded object and applies the verdict. Safe to call again for the same document.
   * Storage or database failures while applying a verdict propagate, so the caller can redeliver.
   */
  public Result scan(String documentId, MalwareScanner scanner) {
    Document document = find(documentId);
    if (document == null) {
      return Result.SKIPPED;
    }
    String state = state(document);
    if ("quarantined".equals(state)) {
      // A previous run may have stopped before removing the original or a released copy.
      String path = document.get("blob", Document.class).getString("path");
      blobs.delete(props.documentsContainer(), path);
      blobs.delete(props.documentsContainer(), releasedPath(path));
      return Result.SKIPPED;
    }
    if ("available".equals(state)) {
      // A previous run may have stopped before removing the upload, or the link recreated it.
      String uploadPath = document.get("blob", Document.class).getString("uploadPath");
      if (uploadPath != null) {
        blobs.delete(props.documentsContainer(), uploadPath);
      }
      return Result.SKIPPED;
    }
    if (!SCANNING.equals(state)) {
      return Result.SKIPPED;
    }
    Scanned scanned = scanWithRetries(document, scanner);
    if (scanned == null) {
      return failed(documentId, "no verdict after " + MAX_RETRIES + " retries");
    }
    // The write link may still be valid: only the bytes D2 verified may be released or moved on.
    if (scanned.verdict() == Verdict.CLEAN
        && !DocumentFileValidator.sha256(scanned.content())
            .equalsIgnoreCase(document.get("blob", Document.class).getString("sha256"))) {
      return failed(documentId, "object changed after the upload check");
    }
    return scanned.verdict() == Verdict.CLEAN
        ? release(document, scanned.content())
        : quarantine(document, scanned.content());
  }

  private Scanned scanWithRetries(Document document, MalwareScanner scanner) {
    Document blob = document.get("blob", Document.class);
    for (int attempt = 0; attempt <= MAX_RETRIES; attempt++) {
      if (attempt > 0 && !pause()) {
        return null;
      }
      try {
        byte[] content = blobs.get(blob.getString("container"), blob.getString("path"));
        return new Scanned(scanner.scan(content), content);
      } catch (RuntimeException e) {
        LOG.warn(
            "Scan attempt {} of document {} failed: {}",
            attempt + 1,
            document.getString("_id"),
            e.getClass().getSimpleName());
      }
    }
    return null;
  }

  private boolean pause() {
    try {
      Thread.sleep(retryDelay);
      return true;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return false;
    }
  }

  private Result failed(String documentId, String reason) {
    // Operational alert (OBS-03): error log plus a counter to alert on.
    LOG.error("Scan of document {} failed, it stays in scanning: {}", documentId, reason);
    count("failed");
    return Result.FAILED;
  }

  /** Where the scanned bytes of an upload are released to. */
  private static String releasedPath(String uploadPath) {
    int name = uploadPath.lastIndexOf('/') + 1;
    return uploadPath.substring(0, name) + "released/" + uploadPath.substring(name);
  }

  private Result release(Document document, byte[] content) {
    String documentId = document.getString("_id");
    Document blob = document.get("blob", Document.class);
    String container = blob.getString("container");
    String uploadPath = blob.getString("path");
    String released = releasedPath(uploadPath);
    // Write the scanned bytes, then record, then delete the upload: a crash never loses the file.
    blobs.put(container, released, content, blob.getString("contentType"));
    Result result =
        MongoMessaging.inTransaction(
            tx,
            () -> {
              Instant now = clock.instant().truncatedTo(ChronoUnit.MILLIS);
              Update update =
                  scanned("available", "clean", now)
                      .set("blob.path", released)
                      .set("blob.uploadPath", uploadPath)
                      .set("resource.docStatus", "final")
                      .inc("versionId", 1L);
              if (!transition(documentId, update)) {
                return Result.SKIPPED;
              }
              outbox.add(
                  CloudEvents.create(
                      SERVICE,
                      "shp.document.document-uploaded.v1",
                      "DocumentReference/" + documentId,
                      uploaded(find(documentId), now),
                      clock,
                      null));
              return Result.AVAILABLE;
            });
    if (result == Result.AVAILABLE) {
      blobs.delete(container, uploadPath);
      count("clean");
    } else if ("quarantined".equals(state(find(documentId)))) {
      // Another run judged the file infected while this one wrote its copy.
      blobs.delete(container, released);
    }
    return result;
  }

  private Result quarantine(Document document, byte[] content) {
    String documentId = document.getString("_id");
    Document blob = document.get("blob", Document.class);
    String source = blob.getString("container");
    String path = blob.getString("path");
    // Copy, then record, then delete: a crash between the steps never loses the file and a
    // redelivery finishes the move.
    blobs.put(props.quarantineContainer(), path, content, blob.getString("contentType"));
    Result result =
        MongoMessaging.inTransaction(
            tx,
            () -> {
              Instant now = clock.instant().truncatedTo(ChronoUnit.MILLIS);
              Update update =
                  scanned("quarantined", "infected", now)
                      .set("blob.container", props.quarantineContainer())
                      .inc("versionId", 1L);
              if (!transition(documentId, update)) {
                return Result.SKIPPED;
              }
              outbox.add(audit(document).toCloudEvent(clock));
              return Result.QUARANTINED;
            });
    if (result == Result.QUARANTINED) {
      blobs.delete(source, path);
      blobs.delete(source, releasedPath(path));
      LOG.error("Document {} is infected and was quarantined", documentId);
      count("infected");
    }
    return result;
  }

  private static Update scanned(String state, String scanResult, Instant now) {
    return new Update()
        .set("processing.state", state)
        .set("processing.scanResult", scanResult)
        .set("processing.scannedAt", Date.from(now))
        .set("lastUpdated", Date.from(now));
  }

  private boolean transition(String documentId, Update update) {
    return mongo
            .updateFirst(
                Query.query(
                    Criteria.where("_id").is(documentId).and("processing.state").is(SCANNING)),
                update,
                UploadService.DOCUMENTS)
            .getModifiedCount()
        == 1;
  }

  private static Map<String, Object> uploaded(Document document, Instant now) {
    Document blob = document.get("blob", Document.class);
    Document search = document.get("search", Document.class);
    Map<String, Object> data = new LinkedHashMap<>();
    data.put("documentId", document.getString("_id"));
    data.put("version", document.get("versionId", Number.class).longValue());
    data.put("patientId", document.getString("patientId"));
    if (search.getString("encounterId") != null) {
      data.put("encounterId", search.getString("encounterId"));
    }
    data.put("type", search.getString("type"));
    data.put("contentType", blob.getString("contentType"));
    data.put("size", blob.get("size", Number.class).longValue());
    data.put("uploadedBy", document.getString("createdBy"));
    data.put("availableAt", now.toString());
    return data;
  }

  private AuditRecord audit(Document document) {
    return AuditRecordBuilder.build(
        clock,
        SERVICE,
        AuditActions.UPDATE,
        AuditActions.SUCCESS,
        new AuditRecord.Actor("service:" + SERVICE, "system", null),
        "DocumentReference/" + document.getString("_id"),
        UUID.fromString(document.getString("patientId")),
        null,
        "malware detected: document quarantined",
        null,
        null,
        null);
  }

  private Document find(String documentId) {
    return mongo.findById(documentId, Document.class, UploadService.DOCUMENTS);
  }

  private static String state(Document document) {
    return document.get("processing", Document.class).getString("state");
  }

  private void count(String outcome) {
    meters.counter("shp.document.scan", "outcome", outcome).increment();
  }
}
