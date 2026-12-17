package org.shp.clinical.app;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Date;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.bson.Document;
import org.shp.clinical.domain.PatientNormalizer;
import org.shp.clinical.infra.LinkAttempts;
import org.shp.clinical.infra.MongoProfileLinks;
import org.shp.events.Uuids;
import org.shp.events.audit.AuditActions;
import org.shp.events.audit.AuditRecord;
import org.shp.events.audit.AuditRecordBuilder;
import org.shp.events.audit.AuditSink;
import org.shp.web.errors.ShpException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.stereotype.Service;

/**
 * Linking an adult relative (09 §9 C24, C25; ADR-0018 §3; US-077). C24 answers the same way whether
 * or not a record matches: a {@code pending} link and a code (to the number stored in the record)
 * exist only when exactly one adult record matches, but a {@code requestId} is always returned. C25
 * activates the link for 12 months when the relative's code is right; a request id of another
 * account answers 404. The phone number and birth date entered never reach logs or audit.
 */
@Service
public class AdultRelativeLinks {
  static final Logger LOG = LoggerFactory.getLogger(AdultRelativeLinks.class);
  static final String SERVICE = "clinical";
  static final String KIND = "profile-link";
  static final String PURPOSE = "link-relative";
  static final String RESOURCE = "ProfileLink";
  static final Duration WINDOW = Duration.ofHours(24);
  static final Duration CODE_VALID = Duration.ofMinutes(5);
  static final int ADULT_AGE = 16;
  static final int MONTHS_VALID = 12;
  static final Set<String> SCOPES = Set.of("booking", "records");
  static final Pattern CODE = Pattern.compile("\\d{6}");

  /** C25 result. */
  public record Linked(
      String profileId, String patientId, String scope, String status, Instant expiresAt) {}

  /** C24 body. */
  public record LinkRequest(
      String family, List<String> given, String birthDate, String phone, String scope) {}

  private final MongoTemplate mongo;
  private final LinkAttempts attempts;
  private final OtpClient otp;
  private final AuditSink audit;
  private final Clock clock;

  public AdultRelativeLinks(
      MongoTemplate mongo, LinkAttempts attempts, OtpClient otp, AuditSink audit, Clock clock) {
    this.mongo = mongo;
    this.attempts = attempts;
    this.otp = otp;
    this.audit = audit;
    this.clock = clock;
  }

  /** C24: returns the {@code requestId}, whether or not a code was sent. */
  public String request(String subject, String ownPatientId, LinkRequest r) {
    if (r == null) {
      throw new ShpException("validation-failed", "name, birthDate, phone and scope are required.");
    }
    String family = r.family() == null ? "" : r.family().strip();
    List<String> given =
        r.given() == null
            ? List.of()
            : r.given().stream().filter(g -> g != null && !g.isBlank()).map(String::strip).toList();
    if (family.isEmpty() || given.isEmpty()) {
      throw new ShpException("validation-failed", "name.family and name.given are required.");
    }
    if (r.scope() == null || !SCOPES.contains(r.scope())) {
      throw new ShpException("validation-failed", "scope must be booking or records.");
    }
    String birthDate;
    try {
      birthDate = LocalDate.parse(r.birthDate()).toString();
    } catch (RuntimeException e) {
      throw new ShpException("validation-failed", "birthDate must be a date (yyyy-MM-dd).");
    }
    String phone =
        PatientNormalizer.normalizePhone(r.phone())
            .orElseThrow(
                () -> new ShpException("validation-failed", "phone is not a valid mobile number."));

    if (attempts.byAccount(subject, KIND, WINDOW) >= RecordClaims.MAX_CLAIMS) {
      audit.emit(
          record(subject, AuditActions.CREATE, AuditActions.DENIED, null, "profile-link: limit"));
      throw new RecordClaims.RuleException(
          RecordClaims.OTP_RATE_LIMITED, "At most 5 link requests per account in 24 hours.");
    }

    Instant now = clock.instant();
    LocalDate today = LocalDate.now(clock.withZone(DependentProfiles.ZONE));
    boolean adult = !LocalDate.parse(birthDate).isAfter(today.minusYears(ADULT_AGE));
    List<String> tokens = PatientNormalizer.nameTokens(family + " " + String.join(" ", given));
    List<Document> candidates =
        !adult
            ? List.of()
            : mongo.find(
                Query.query(
                        Criteria.where("search.nameTokens")
                            .all(tokens)
                            .size(tokens.size())
                            .and("search.birthDate")
                            .is(birthDate)
                            .and("search.phone")
                            .is(phone)
                            .and("search.active")
                            .is(true))
                    .limit(2),
                Document.class,
                "patients");
    String phoneHash = attempts.phoneHash(phone);
    String requestId = Uuids.v7(clock).toString();
    String patientId = null;
    String challengeId = null;
    if (candidates.size() == 1 && attempts.codesSentTo(phoneHash, WINDOW) < 3) {
      String candidate = candidates.getFirst().getString("_id");
      if (!candidate.equals(ownPatientId) && !alreadyLinked(subject, candidate, now)) {
        try {
          challengeId = otp.send(PURPOSE, phone, "vi");
          patientId = candidate;
        } catch (RuntimeException e) {
          LOG.warn("No code sent for a profile link: {}", e.getClass().getSimpleName());
        }
      }
    }
    if (patientId != null) {
      // pending until the code is right; the short expiry keeps abandoned requests out of C22
      mongo.insert(
          new Document("_id", requestId)
              .append("accountSub", subject)
              .append("patientId", patientId)
              .append("relationship", "proxy")
              .append("scope", r.scope())
              .append("status", "pending")
              .append("establishedBy", null)
              .append("expiresAt", Date.from(now.plus(CODE_VALID)))
              .append("createdAt", Date.from(now)),
          MongoProfileLinks.COLLECTION);
    }
    attempts.record(requestId, subject, KIND, phoneHash, patientId, challengeId);
    audit.emit(
        record(
            subject, AuditActions.CREATE, AuditActions.SUCCESS, null, "profile-link: requested"));
    return requestId;
  }

  /** C25: activate the link for 12 months; 404 for an id that is not the caller's request. */
  public Linked confirm(String subject, String requestId, String code) {
    if (code == null || !CODE.matcher(code).matches()) {
      throw new ShpException("validation-failed", "otp must be 6 digits.");
    }
    Document attempt = attempts.find(requestId, subject, KIND).orElse(null);
    if (attempt == null) {
      audit.emit(
          record(
              subject,
              AuditActions.UPDATE,
              AuditActions.DENIED,
              requestId,
              "profile-link: not the caller's request"));
      throw new ShpException("not-found");
    }
    Instant now = clock.instant();
    Date at = attempt.getDate("at");
    if (attempt.getDate("usedAt") != null
        || at == null
        || at.toInstant().plus(CODE_VALID).isBefore(now)) {
      deny(subject, requestId, "profile-link: no code is waiting");
      throw new RecordClaims.RuleException(
          RecordClaims.OTP_INVALID, "The code is wrong or has expired.");
    }
    if (attempt.getInteger("failures", 0) >= RecordClaims.MAX_WRONG_CODES) {
      deny(subject, requestId, "profile-link: code locked");
      throw new RecordClaims.RuleException(RecordClaims.OTP_LOCKED, "Too many wrong codes.");
    }
    String challengeId = attempt.getString("challengeId");
    OtpClient.Result result =
        challengeId == null ? OtpClient.Result.INVALID : otp.verify(challengeId, code);
    if (result == OtpClient.Result.LOCKED) {
      deny(subject, requestId, "profile-link: code locked");
      throw new RecordClaims.RuleException(RecordClaims.OTP_LOCKED, "Too many wrong codes.");
    }
    if (result == OtpClient.Result.INVALID) {
      int failures = attempts.fail(attempt.getString("_id"));
      deny(
          subject,
          requestId,
          failures >= RecordClaims.MAX_WRONG_CODES
              ? "profile-link: code locked"
              : "profile-link: code invalid");
      throw new RecordClaims.RuleException(
          RecordClaims.OTP_INVALID, "The code is wrong or has expired.");
    }
    if (!attempts.use(attempt.getString("_id"))) {
      deny(subject, requestId, "profile-link: code used already");
      throw new RecordClaims.RuleException(RecordClaims.OTP_INVALID, "The code was used already.");
    }
    Instant expires = now.atZone(DependentProfiles.ZONE).plusMonths(MONTHS_VALID).toInstant();
    Document link =
        mongo.findAndModify(
            Query.query(
                Criteria.where("_id")
                    .is(requestId)
                    .and("accountSub")
                    .is(subject)
                    .and("status")
                    .is("pending")),
            new Update()
                .set("status", "active")
                .set("establishedBy", "otp")
                .set("expiresAt", Date.from(expires)),
            org.springframework.data.mongodb.core.FindAndModifyOptions.options().returnNew(true),
            Document.class,
            MongoProfileLinks.COLLECTION);
    if (link == null) {
      deny(subject, requestId, "profile-link: no pending link");
      throw new RecordClaims.RuleException(RecordClaims.OTP_INVALID, "No code is waiting.");
    }
    audit.emit(
        record(
            subject,
            AuditActions.UPDATE,
            AuditActions.SUCCESS,
            requestId,
            "profile-link: code verified"));
    return new Linked(
        requestId, link.getString("patientId"), link.getString("scope"), "active", expires);
  }

  private boolean alreadyLinked(String subject, String patientId, Instant now) {
    return mongo.exists(
        Query.query(
            Criteria.where("accountSub")
                .is(subject)
                .and("patientId")
                .is(patientId)
                .and("status")
                .in("pending", "active")
                .andOperator(
                    new Criteria()
                        .orOperator(
                            Criteria.where("expiresAt").is(null),
                            Criteria.where("expiresAt").gt(Date.from(now))))),
        MongoProfileLinks.COLLECTION);
  }

  private void deny(String subject, String requestId, String reason) {
    audit.emit(record(subject, AuditActions.UPDATE, AuditActions.DENIED, requestId, reason));
  }

  private AuditRecord record(
      String subject, String action, String outcome, String linkId, String reason) {
    UUID uuid = null;
    if (linkId != null) {
      try {
        uuid = UUID.fromString(linkId);
      } catch (IllegalArgumentException e) {
        uuid = null;
      }
    }
    return AuditRecordBuilder.build(
        clock,
        SERVICE,
        action,
        outcome,
        new AuditRecord.Actor(subject, "patient", null),
        linkId == null ? RESOURCE : RESOURCE + "/" + linkId,
        uuid,
        null,
        reason,
        null,
        null,
        null);
  }
}
