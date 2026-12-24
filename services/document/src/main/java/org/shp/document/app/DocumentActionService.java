package org.shp.document.app;

import java.io.InputStream;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.Map;
import org.bson.Document;
import org.shp.data.mongo.MongoMessaging;
import org.shp.data.mongo.MongoOutbox;
import org.shp.document.config.BlobStoreProperties;
import org.shp.document.domain.BlobStore;
import org.shp.document.domain.SignedUrl;
import org.shp.events.CloudEvents;
import org.shp.web.errors.ShpException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * D5 download link, D6 release and D7 entered-in-error (10-api-document §3). A document is
 * downloadable and releasable only while it is {@code available} and not entered in error.
 */
@Service
public class DocumentActionService {
  /** Lifetime of a download link (BR-08, AC-05.2). */
  public static final Duration DOWNLOAD_TTL = Duration.ofMinutes(5);

  public static final String ENTERED_IN_ERROR = "entered-in-error";

  private static final String SERVICE = "document";
  private static final String AVAILABLE = "available";
  private static final String KEY_ID = "_id";
  private static final String KEY_STATE = "processing.state";
  private static final String KEY_STATUS = "resource.status";
  private static final String KEY_RELEASED = "releasedToPatient";
  private static final String KEY_CREATED_BY = "createdBy";
  private static final String KEY_LAST_UPDATED = "lastUpdated";
  private static final String KEY_VERSION = "versionId";

  /** The link of D5. */
  public record Download(SignedUrl link, String fileName, String contentType) {}

  /** Streamed document content for same-origin proxy downloads. */
  public record StreamedContent(
      InputStream stream, String fileName, String contentType, long size) {}

  private final MongoTemplate mongo;
  private final TransactionTemplate tx;
  private final BlobStore blobs;
  private final MongoOutbox outbox;
  private final Clock clock;
  private final BlobStoreProperties props;
  private final ContentLinkSigner contentLinkSigner;

  @Autowired
  public DocumentActionService(
      MongoTemplate mongo,
      TransactionTemplate tx,
      BlobStore blobs,
      MongoOutbox outbox,
      Clock clock,
      BlobStoreProperties props,
      ContentLinkSigner contentLinkSigner) {
    this.mongo = mongo;
    this.tx = tx;
    this.blobs = blobs;
    this.outbox = outbox;
    this.clock = clock;
    this.props = props;
    this.contentLinkSigner = contentLinkSigner;
  }

  public DocumentActionService(
      MongoTemplate mongo,
      TransactionTemplate tx,
      BlobStore blobs,
      MongoOutbox outbox,
      Clock clock,
      BlobStoreProperties props) {
    this(mongo, tx, blobs, outbox, clock, props, ContentLinkSigner.ephemeral());
  }

  public DocumentActionService(
      MongoTemplate mongo,
      TransactionTemplate tx,
      BlobStore blobs,
      MongoOutbox outbox,
      Clock clock) {
    this(
        mongo,
        tx,
        blobs,
        outbox,
        clock,
        new BlobStoreProperties(null, null, null, false),
        ContentLinkSigner.ephemeral());
  }

  /** D5: a read-only link for exactly one blob; 409 unless the document is available. */
  public Download downloadLink(String id, String subject) {
    Document stored = require(id);
    if (!downloadable(stored)) {
      throw new ShpException("invalid-state-transition");
    }
    Document blob = stored.get("blob", Document.class);
    String path = blob.getString("path");
    String fileName = path.substring(path.lastIndexOf('/') + 1);
    SignedUrl link;
    if (props.sameOriginProxy()) {
      Instant expiresAt = clock.instant().plus(DOWNLOAD_TTL).truncatedTo(ChronoUnit.MILLIS);
      link = new SignedUrl(contentLinkSigner.signPath(id, subject, expiresAt), expiresAt);
    } else {
      link = blobs.downloadUrl(blob.getString("container"), path, fileName, DOWNLOAD_TTL);
    }
    return new Download(link, fileName, blob.getString("contentType"));
  }

  /** Opens a read stream for an available document (same-origin {@code GET /content}). */
  public StreamedContent openContent(String id, String subject, String exp, String sig) {
    if (!contentLinkSigner.verify(id, subject, exp, sig, clock.instant())) {
      throw new ShpException("forbidden", "Download link expired or invalid.");
    }
    Document stored = require(id);
    if (!downloadable(stored)) {
      throw new ShpException("invalid-state-transition");
    }
    Document blob = stored.get("blob", Document.class);
    String path = blob.getString("path");
    String fileName = path.substring(path.lastIndexOf('/') + 1);
    Number rawSize = blob.get("size", Number.class);
    long size = rawSize == null ? -1L : rawSize.longValue();
    try {
      InputStream stream = blobs.openStream(blob.getString("container"), path);
      return new StreamedContent(stream, fileName, blob.getString("contentType"), size);
    } catch (BlobStore.BlobNotFoundException e) {
      throw new ShpException("not-found");
    }
  }

  /**
   * D6: release to the patient and emit {@code document-released}, in one transaction. 409 when the
   * document is not available, already released or entered in error.
   *
   * @return the release instant
   */
  public Instant release(String id, String subject, String note) {
    return MongoMessaging.inTransaction(
        tx,
        () -> {
          Instant now = clock.instant().truncatedTo(ChronoUnit.MILLIS);
          Update update =
              new Update()
                  .set(KEY_RELEASED, true)
                  .set("releasedAt", Date.from(now))
                  .set("releasedBy", subject)
                  .set(KEY_LAST_UPDATED, Date.from(now))
                  .inc(KEY_VERSION, 1L);
          if (note != null) {
            update.set("releasedNote", note);
          }
          boolean changed =
              mongo
                      .updateFirst(
                          Query.query(
                              Criteria.where(KEY_ID)
                                  .is(id)
                                  .and(KEY_STATE)
                                  .is(AVAILABLE)
                                  .and(KEY_RELEASED)
                                  .ne(true)
                                  .and(KEY_STATUS)
                                  .ne(ENTERED_IN_ERROR)),
                          update,
                          UploadService.DOCUMENTS)
                      .getModifiedCount()
                  == 1;
          if (!changed) {
            require(id); // 404 when the document is unknown
            throw new ShpException("invalid-state-transition");
          }
          Document stored = require(id);
          Map<String, Object> data = new LinkedHashMap<>();
          data.put("documentId", id);
          data.put("patientId", stored.getString("patientId"));
          data.put("releasedAt", now.toString());
          data.put("type", stored.get("search", Document.class).getString("type"));
          outbox.add(
              CloudEvents.create(
                  SERVICE,
                  "shp.document.document-released.v1",
                  "DocumentReference/" + id,
                  data,
                  clock,
                  null));
          return now;
        });
  }

  /**
   * D7: mark the document {@code entered-in-error} and clear {@code releasedToPatient}; 403 when
   * the caller is not the uploader, 412 when {@code expectedVersion} is not the current version,
   * 409 when it already is entered in error.
   */
  public Document enterInError(String id, String subject, String reason, long expectedVersion) {
    Instant now = clock.instant().truncatedTo(ChronoUnit.MILLIS);
    Update update =
        new Update()
            .set(KEY_STATUS, ENTERED_IN_ERROR)
            .set(KEY_RELEASED, false)
            .set("enteredInErrorAt", Date.from(now))
            .set("enteredInErrorBy", subject)
            .set(KEY_LAST_UPDATED, Date.from(now))
            .inc(KEY_VERSION, 1L);
    if (reason != null) {
      update.set("enteredInErrorReason", reason);
    }
    long changed =
        subject == null
            ? 0L
            : mongo
                .updateFirst(
                    Query.query(
                        Criteria.where(KEY_ID)
                            .is(id)
                            .and(KEY_CREATED_BY)
                            .is(subject)
                            .and(KEY_STATUS)
                            .ne(ENTERED_IN_ERROR)
                            .and(KEY_VERSION)
                            .is(expectedVersion)),
                    update,
                    UploadService.DOCUMENTS)
                .getModifiedCount();
    if (changed != 1) {
      Document current = require(id);
      if (subject == null || !subject.equals(current.getString(KEY_CREATED_BY))) {
        throw new ShpException("forbidden");
      }
      if (ENTERED_IN_ERROR.equals(current.get("resource", Document.class).getString("status"))) {
        throw new ShpException("invalid-state-transition");
      }
      throw new ShpException("version-conflict");
    }
    return require(id);
  }

  private static boolean downloadable(Document stored) {
    return AVAILABLE.equals(stored.get("processing", Document.class).getString("state"))
        && !ENTERED_IN_ERROR.equals(stored.get("resource", Document.class).getString("status"));
  }

  private Document require(String id) {
    Document stored = mongo.findById(id, Document.class, UploadService.DOCUMENTS);
    if (stored == null) {
      throw new ShpException("not-found");
    }
    return stored;
  }
}
