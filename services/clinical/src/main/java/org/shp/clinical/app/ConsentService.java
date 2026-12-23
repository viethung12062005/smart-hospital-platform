package org.shp.clinical.app;

import com.mongodb.MongoException;
import java.time.Clock;
import java.time.Instant;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.bson.Document;
import org.shp.clinical.domain.ConsentRecord;
import org.shp.data.mongo.MongoOutbox;
import org.shp.events.CloudEvent;
import org.shp.events.CloudEvents;
import org.shp.events.Uuids;
import org.shp.web.errors.ShpException;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.stereotype.Service;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Append-only, versioned data-processing consent management (09 §10 C32–C34, AC-CS.1).
 *
 * <p>Records are never overwritten or deleted. Absence of a record means consent is NOT granted (AI
 * processing is never granted by default). Each change increments {@code version} per {@code
 * (patientId, purpose)} inside a MongoDB transaction together with the {@code
 * shp.clinical.consent-changed.v1} (E13) outbox event.
 */
@Service
public class ConsentService {
  public static final String COLLECTION = "consents";
  public static final String PURPOSE_AI = "ai-processing";
  public static final String STATUS_GRANTED = "granted";
  public static final String STATUS_WITHDRAWN = "withdrawn";
  public static final String CONSENT_CHANGED_TYPE = "shp.clinical.consent-changed.v1";

  private static final Set<String> VALID_PURPOSES = Set.of(PURPOSE_AI);
  private static final Set<String> VALID_STATUSES = Set.of(STATUS_GRANTED, STATUS_WITHDRAWN);
  private static final int MAX_TERMS_LENGTH = 64;
  private static final String SERVICE = "clinical";

  public record ConsentView(
      String patientId,
      Map<String, ConsentRecord> current,
      List<ConsentRecord> history,
      int latestVersion) {}

  public record ConsentCheck(
      String patientId,
      String purpose,
      boolean granted,
      int version,
      String termsVersion,
      Instant recordedAt) {}

  private final MongoTemplate mongo;
  private final TransactionTemplate tx;
  private final MongoOutbox outbox;
  private final Clock clock;

  public ConsentService(
      MongoTemplate mongo, TransactionTemplate tx, MongoOutbox outbox, Clock clock) {
    this.mongo = mongo;
    this.tx = tx;
    this.outbox = outbox;
    this.clock = clock;
  }

  /** C32: returns the current state per purpose and full versioned history (newest first). */
  public ConsentView list(String patientId, String purposeFilter) {
    if (purposeFilter != null
        && !purposeFilter.isBlank()
        && !VALID_PURPOSES.contains(purposeFilter)) {
      throw new ShpException("validation-failed", "Unsupported consent purpose.");
    }
    Criteria criteria = Criteria.where("patientId").is(patientId);
    if (purposeFilter != null && !purposeFilter.isBlank()) {
      criteria = criteria.and("purpose").is(purposeFilter);
    }
    Query query =
        Query.query(criteria)
            .with(Sort.by(Sort.Order.desc("recordedAt"), Sort.Order.desc("version")));
    List<ConsentRecord> history =
        mongo.find(query, Document.class, COLLECTION).stream()
            .map(ConsentService::fromDoc)
            .toList();

    Map<String, ConsentRecord> current = new LinkedHashMap<>();
    if (purposeFilter == null || purposeFilter.isBlank() || PURPOSE_AI.equals(purposeFilter)) {
      current.put(PURPOSE_AI, null);
    }
    int latestVersion = 0;
    for (ConsentRecord rec : history) {
      ConsentRecord existing = current.get(rec.purpose());
      if (existing == null || rec.version() > existing.version()) {
        current.put(rec.purpose(), rec);
      }
      if (rec.version() > latestVersion) {
        latestVersion = rec.version();
      }
    }
    return new ConsentView(patientId, current, history, latestVersion);
  }

  /**
   * C33: appends a new consent version atomically with E13 {@code consent-changed.v1}. Requires
   * {@code expectedVersion} matching the current max version for {@code (patientId, purpose)} (0
   * when none exists); a mismatch or concurrent insert throws 412 {@code version-conflict}.
   */
  public ConsentRecord record(
      String patientId,
      String purpose,
      String status,
      String termsVersion,
      int expectedVersion,
      String actorSubject,
      String actorRole,
      String actorFhirUser,
      String onBehalfOf,
      String relationship) {
    if (purpose == null || !VALID_PURPOSES.contains(purpose)) {
      throw new ShpException("validation-failed", "purpose must be ai-processing.");
    }
    if (status == null || !VALID_STATUSES.contains(status)) {
      throw new ShpException("validation-failed", "status must be granted or withdrawn.");
    }
    String trimmedTerms = termsVersion == null ? "" : termsVersion.strip();
    if (trimmedTerms.isEmpty() || trimmedTerms.length() > MAX_TERMS_LENGTH) {
      throw new ShpException("validation-failed", "termsVersion must be 1 to 64 characters.");
    }
    if (expectedVersion < 0) {
      throw new ShpException("validation-failed", "If-Match version must be >= 0.");
    }

    try {
      return tx.execute(statusTx -> {
        int currentVersion = currentVersion(patientId, purpose);
        if (currentVersion != expectedVersion) {
          throw new ShpException("version-conflict");
        }
        int nextVersion = currentVersion + 1;
        Instant now = clock.instant();
        String consentId = Uuids.v7(clock).toString();
        Document doc =
            new Document("_id", consentId)
                .append("patientId", patientId)
                .append("purpose", purpose)
                .append("version", nextVersion)
                .append("status", status)
                .append("termsVersion", trimmedTerms)
                .append("actorSubject", actorSubject)
                .append("actorRole", actorRole)
                .append("actorFhirUser", actorFhirUser)
                .append("onBehalfOf", onBehalfOf)
                .append("relationship", relationship)
                .append("recordedAt", Date.from(now));
        mongo.insert(doc, COLLECTION);
        outbox.add(
            consentChangedEvent(
                consentId, patientId, purpose, status, nextVersion, trimmedTerms, now));
        return fromDoc(doc);
      });
    } catch (DataAccessException | TransactionSystemException e) {
      if (isConcurrentChange(e)) {
        throw new ShpException("version-conflict");
      }
      throw e;
    }
  }

  /**
   * Another request wrote the same version: duplicate key or MongoDB WriteConflict (112). Any other
   * failure, for example a primary step-down, is not a conflict and stays a server error, although
   * MongoDB labels it transient too.
   */
  static boolean isConcurrentChange(Throwable e) {
    for (Throwable t = e; t != null; t = t.getCause()) {
      if (t instanceof DuplicateKeyException
          || (t instanceof MongoException m && (m.getCode() == 112 || m.getCode() == 11000))) {
        return true;
      }
    }
    return false;
  }

  /**
   * C34 (internal): real-time consent check (never cached). Absence of any record returns {@code
   * granted=false, version=0}.
   */
  public ConsentCheck check(String patientId, String purpose) {
    if (purpose == null || !VALID_PURPOSES.contains(purpose)) {
      throw new ShpException("validation-failed", "purpose must be ai-processing.");
    }
    Query latest =
        Query.query(Criteria.where("patientId").is(patientId).and("purpose").is(purpose))
            .with(Sort.by(Sort.Order.desc("version")))
            .limit(1);
    Document doc = mongo.findOne(latest, Document.class, COLLECTION);
    if (doc == null) {
      return new ConsentCheck(patientId, purpose, false, 0, null, null);
    }
    ConsentRecord rec = fromDoc(doc);
    return new ConsentCheck(
        patientId, purpose, rec.granted(), rec.version(), rec.termsVersion(), rec.recordedAt());
  }

  private int currentVersion(String patientId, String purpose) {
    Query latest =
        Query.query(Criteria.where("patientId").is(patientId).and("purpose").is(purpose))
            .with(Sort.by(Sort.Order.desc("version")))
            .limit(1);
    Document doc = mongo.findOne(latest, Document.class, COLLECTION);
    return doc == null ? 0 : doc.getInteger("version", 0);
  }

  private CloudEvent consentChangedEvent(
      String consentId,
      String patientId,
      String purpose,
      String status,
      int version,
      String termsVersion,
      Instant now) {
    Map<String, Object> data = new LinkedHashMap<>();
    data.put("consentId", consentId);
    data.put("patientId", patientId);
    data.put("purpose", purpose);
    data.put("status", status);
    data.put("version", version);
    data.put("termsVersion", termsVersion);
    data.put("recordedAt", now.toString());
    return CloudEvents.create(
        SERVICE, CONSENT_CHANGED_TYPE, "Patient/" + patientId, data, clock, Uuids.v7(clock));
  }

  private static ConsentRecord fromDoc(Document doc) {
    Date recorded = doc.getDate("recordedAt");
    return new ConsentRecord(
        doc.getString("_id"),
        doc.getString("patientId"),
        doc.getString("purpose"),
        doc.getInteger("version", 1),
        doc.getString("status"),
        doc.getString("termsVersion"),
        doc.getString("actorSubject"),
        doc.getString("actorRole"),
        doc.getString("actorFhirUser"),
        doc.getString("onBehalfOf"),
        doc.getString("relationship"),
        recorded == null ? Instant.EPOCH : recorded.toInstant());
  }
}
