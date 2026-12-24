package org.shp.document.app;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.util.Base64;
import java.util.Date;
import java.util.List;
import org.bson.Document;
import org.shp.data.mongo.MongoMessaging;
import org.shp.document.domain.BlobStore;
import org.shp.document.domain.DocumentFileValidator;
import org.shp.web.errors.ShpException;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/** D2: verify the uploaded object before moving the document to scanning. */
@Service
public class UploadCompleteService {

  private final MongoTemplate mongo;
  private final TransactionTemplate tx;
  private final BlobStore blobs;
  private final Clock clock;

  public UploadCompleteService(
      MongoTemplate mongo, TransactionTemplate tx, BlobStore blobs, Clock clock) {
    this.mongo = mongo;
    this.tx = tx;
    this.blobs = blobs;
    this.clock = clock;
  }

  public record Result(String documentId, String state) {}

  /** The patient of an upload session, for the authorization facts. */
  public String patientOf(String uploadId) {
    Document session = mongo.findById(uploadId, Document.class, UploadService.SESSIONS);
    if (session == null) {
      throw new ShpException("not-found");
    }
    return session.getString("patientId");
  }

  /** The patient of a document being uploaded via same-origin proxy, for authorization facts. */
  public String patientOfDocument(String documentId) {
    Document doc = mongo.findById(documentId, Document.class, UploadService.DOCUMENTS);
    if (doc == null) {
      throw new ShpException("not-found");
    }
    return doc.getString("patientId");
  }

  /**
   * Same-origin upload stream ({@code PUT /api/v1/documents/{id}/upload-content}): enforces upload
   * session ownership, open/expiry state, allowed Content-Type, and size bounds before streaming to
   * {@link BlobStore}.
   */
  public void uploadContent(
      String documentId,
      String subject,
      String contentTypeHeader,
      long contentLength,
      InputStream bodyStream) {
    Document document = mongo.findById(documentId, Document.class, UploadService.DOCUMENTS);
    if (document == null) {
      throw new ShpException("not-found");
    }
    Document session =
        mongo.findOne(
            Query.query(Criteria.where("documentId").is(documentId))
                .with(Sort.by(Sort.Direction.DESC, "expiresAt")),
            Document.class,
            UploadService.SESSIONS);
    if (session == null) {
      throw new ShpException("not-found");
    }
    if (!subject.equals(session.getString("createdBy"))) {
      throw new ShpException("forbidden");
    }
    Date expiresAt = session.getDate("expiresAt");
    if (!"open".equals(session.getString("state"))
        || expiresAt == null
        || !expiresAt.toInstant().isAfter(clock.instant())) {
      throw new ShpException("invalid-state-transition");
    }
    requirePendingDocument(document, session);

    Document blob = document.get("blob", Document.class);
    String expectedType = blob.getString("contentType");
    List<String> allowedTypes = session.getList("allowedTypes", String.class);
    String actualType = contentTypeHeader == null ? "" : contentTypeHeader.split(";", 2)[0].trim();
    if (actualType.isEmpty()
        || !expectedType.equalsIgnoreCase(actualType)
        || (allowedTypes != null
            && allowedTypes.stream().noneMatch(t -> t.equalsIgnoreCase(actualType)))) {
      throw new ShpException("invalid-file-type");
    }

    long expectedSize = blob.get("size", Number.class).longValue();
    long maxAllowed = Math.min(expectedSize, DocumentFileValidator.MAX_SIZE);
    if (expectedSize <= 0 || expectedSize > DocumentFileValidator.MAX_SIZE) {
      throw new ShpException("file-too-large");
    }
    if (contentLength > DocumentFileValidator.MAX_SIZE || contentLength > expectedSize) {
      throw new ShpException("file-too-large");
    }
    if (contentLength == 0 || (contentLength > 0 && contentLength != expectedSize)) {
      throw new ShpException("validation-failed");
    }

    String container = blob.getString("container");
    String path = session.getString("blobPath");
    try {
      if (contentLength == expectedSize) {
        blobs.putStream(container, path, bodyStream, expectedSize, expectedType);
      } else {
        byte[] buffered = bodyStream.readNBytes((int) maxAllowed + 1);
        if (buffered.length > expectedSize) {
          throw new ShpException("file-too-large");
        }
        if (buffered.length != expectedSize) {
          throw new ShpException("validation-failed");
        }
        blobs.putStream(
            container, path, new ByteArrayInputStream(buffered), expectedSize, expectedType);
      }
    } catch (IOException e) {
      throw new ShpException("validation-failed");
    }
  }

  public Result complete(String uploadId, String subject) {
    Document session = requireOpenSession(uploadId, subject);
    String documentId = session.getString("documentId");

    Document document = mongo.findById(documentId, Document.class, UploadService.DOCUMENTS);

    requirePendingDocument(document, session);

    Document blob = document.get("blob", Document.class);
    String container = blob.getString("container");
    String path = blob.getString("path");

    long expectedSize = blob.get("size", Number.class).longValue();
    String expectedHash = blob.getString("sha256");
    String expectedType = blob.getString("contentType");

    String sha1 = verifyBlob(container, path, expectedSize, expectedHash, expectedType);

    return MongoMessaging.inTransaction(tx, () -> transition(uploadId, subject, documentId, sha1));
  }

  private Document requireOpenSession(String uploadId, String subject) {

    Document session = mongo.findById(uploadId, Document.class, UploadService.SESSIONS);

    if (session == null) {
      throw new ShpException("not-found");
    }

    if (!subject.equals(session.getString("createdBy"))) {
      throw new ShpException("forbidden");
    }

    Date expiresAt = session.getDate("expiresAt");

    if (!"open".equals(session.getString("state"))
        || expiresAt == null
        || !expiresAt.toInstant().isAfter(clock.instant())) {
      throw new ShpException("invalid-state-transition");
    }

    return session;
  }

  private static void requirePendingDocument(Document document, Document session) {

    if (document == null) {
      throw new ShpException("invalid-state-transition");
    }

    Document processing = document.get("processing", Document.class);

    Document blob = document.get("blob", Document.class);

    if (processing == null
        || blob == null
        || !"pending-upload".equals(processing.getString("state"))
        || !session.getString("blobPath").equals(blob.getString("path"))
        || !session.getString("patientId").equals(document.getString("patientId"))
        || !session.getString("createdBy").equals(document.getString("createdBy"))) {
      throw new ShpException("invalid-state-transition");
    }
  }

  /** Returns the SHA-1 (base64) of the verified bytes, the FHIR {@code Attachment.hash}. */
  private String verifyBlob(
      String container, String path, long expectedSize, String expectedHash, String expectedType) {

    var info = blobs.stat(container, path);

    if (info.isEmpty()) {
      throw new ShpException("upload-incomplete");
    }

    if (expectedSize <= 0
        || expectedSize > DocumentFileValidator.MAX_SIZE
        || info.get().size() != expectedSize) {
      rejectBlob(container, path);
    }

    byte[] content;

    try {
      content = blobs.get(container, path);
    } catch (BlobStore.BlobNotFoundException e) {
      throw new ShpException("upload-incomplete");
    }

    if (!DocumentFileValidator.matches(content, expectedSize, expectedHash, expectedType)) {
      rejectBlob(container, path);
    }
    return sha1(content);
  }

  private static String sha1(byte[] content) {
    try {
      return Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-1").digest(content));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  private void rejectBlob(String container, String path) {
    blobs.delete(container, path);
    throw new ShpException("upload-incomplete");
  }

  private Result transition(String uploadId, String subject, String documentId, String sha1) {

    Document session = requireOpenSession(uploadId, subject);

    if (!documentId.equals(session.getString("documentId"))) {
      throw new ShpException("invalid-state-transition");
    }

    Document document = mongo.findById(documentId, Document.class, UploadService.DOCUMENTS);

    requirePendingDocument(document, session);

    Date now = Date.from(clock.instant());

    var sessionUpdate =
        mongo.updateFirst(
            Query.query(
                Criteria.where("_id")
                    .is(uploadId)
                    .and("createdBy")
                    .is(subject)
                    .and("state")
                    .is("open")
                    .and("expiresAt")
                    .gt(now)),
            new Update().set("state", "completed"),
            UploadService.SESSIONS);

    if (sessionUpdate.getModifiedCount() != 1) {
      throw new ShpException("invalid-state-transition");
    }

    var documentUpdate =
        mongo.updateFirst(
            Query.query(
                Criteria.where("_id").is(documentId).and("processing.state").is("pending-upload")),
            new Update()
                .set("processing.state", "scanning")
                .set("blob.sha1", sha1)
                .set("lastUpdated", now),
            UploadService.DOCUMENTS);

    if (documentUpdate.getModifiedCount() != 1) {
      throw new ShpException("invalid-state-transition");
    }

    return new Result(documentId, "scanning");
  }
}
