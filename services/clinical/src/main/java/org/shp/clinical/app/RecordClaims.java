package org.shp.clinical.app;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.regex.Pattern;
import org.bson.Document;
import org.shp.clinical.domain.PatientNormalizer;
import org.shp.clinical.infra.IdentityLinkRepository;
import org.shp.clinical.infra.LinkAttempts;
import org.shp.events.audit.AuditActions;
import org.shp.events.audit.AuditRecord;
import org.shp.events.audit.AuditRecordBuilder;
import org.shp.events.audit.AuditSink;
import org.shp.web.auth.IdentityResolver;
import org.shp.web.errors.ErrorCatalog;
import org.shp.web.errors.ErrorInfo;
import org.shp.web.errors.ShpException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.stereotype.Service;

/**
 * Self-claim of an existing record (09 §9 C27, C28; ADR-0018 §2; US-078). C27 answers the same way
 * whether or not a record matches: a code is sent only when exactly one active record matches the
 * name, birth date and phone number, to the number stored in that record. C28 links the account
 * when the code is right and no other account holds the record as "self". The phone number and
 * birth date entered never reach logs or audit.
 */
@Service
public class RecordClaims {
  static final Logger LOG = LoggerFactory.getLogger(RecordClaims.class);
  static final String SERVICE = "clinical";
  static final String KIND = "claim";
  static final String PURPOSE = "claim-record";
  static final Duration WINDOW = Duration.ofHours(24);
  static final Duration CODE_VALID = Duration.ofMinutes(5);
  public static final int MAX_CLAIMS = 5;
  public static final int MAX_CODES_PER_NUMBER = 3;
  public static final int MAX_WRONG_CODES = 5;
  static final Pattern CODE = Pattern.compile("\\d{6}");

  /** 09 §9 codes not yet in the shared catalog (07 §5). */
  public static final ErrorInfo OTP_RATE_LIMITED = ErrorCatalog.get("otp-rate-limited");

  public static final ErrorInfo OTP_INVALID = ErrorCatalog.get("otp-invalid");

  public static final ErrorInfo OTP_LOCKED = ErrorCatalog.get("otp-locked");

  public static final ErrorInfo RECORD_ALREADY_LINKED = ErrorCatalog.get("record-already-linked");

  /** A 09 §9 refusal with its local catalog entry. */
  public static class RuleException extends RuntimeException {
    private static final long serialVersionUID = 1L;
    private final transient ErrorInfo info;

    RuleException(ErrorInfo info, String detail) {
      super(detail);
      this.info = info;
    }

    public ErrorInfo info() {
      return info;
    }
  }

  /** C27 body (supports email, phone, or both; email is required when phone OTP is disabled). */
  public record ClaimRequest(
      String family, List<String> given, String birthDate, String phone, String email) {
    public ClaimRequest(String family, List<String> given, String birthDate, String phone) {
      this(family, given, birthDate, phone, null);
    }
  }

  private final MongoTemplate mongo;
  private final LinkAttempts attempts;
  private final OtpClient otp;
  private final IdentityLinkRepository links;
  private final AuditSink audit;
  private final Clock clock;
  private final IdentityResolver identityResolver;
  private final boolean phoneOtpEnabled;

  public RecordClaims(
      MongoTemplate mongo,
      LinkAttempts attempts,
      OtpClient otp,
      IdentityLinkRepository links,
      AuditSink audit,
      Clock clock) {
    this(mongo, attempts, otp, links, audit, clock, null, "email");
  }

  public RecordClaims(
      MongoTemplate mongo,
      LinkAttempts attempts,
      OtpClient otp,
      IdentityLinkRepository links,
      AuditSink audit,
      Clock clock,
      IdentityResolver identityResolver) {
    this(mongo, attempts, otp, links, audit, clock, identityResolver, "email");
  }

  @Autowired
  public RecordClaims(
      MongoTemplate mongo,
      LinkAttempts attempts,
      OtpClient otp,
      IdentityLinkRepository links,
      AuditSink audit,
      Clock clock,
      IdentityResolver identityResolver,
      @Value("${shp.notification.enabled-channels:email}") String enabledChannels) {
    this.mongo = mongo;
    this.attempts = attempts;
    this.otp = otp;
    this.links = links;
    this.audit = audit;
    this.clock = clock;
    this.identityResolver = identityResolver;
    this.phoneOtpEnabled = isPhoneOtpEnabled(enabledChannels);
  }

  static boolean isPhoneOtpEnabled(String enabledChannels) {
    if (enabledChannels == null || enabledChannels.isBlank()) {
      return false;
    }
    return Arrays.stream(enabledChannels.split(","))
        .map(s -> s.strip().toLowerCase(Locale.ROOT))
        .anyMatch(ch -> "sms".equals(ch) || "zalo".equals(ch));
  }

  /**
   * C27. Returns normally whether or not a record matched; only a malformed request (400), an
   * account that already has a record (409) or the limit per account (429) answer differently, and
   * none of them depends on the records.
   */
  public void claim(String subject, boolean alreadyLinked, ClaimRequest r) {
    if (alreadyLinked) {
      throw new ShpException("already-registered");
    }
    if (r == null) {
      throw new ShpException("validation-failed", "name, birthDate and phone are required.");
    }
    String family = r.family() == null ? "" : r.family().strip();
    List<String> given =
        r.given() == null
            ? List.of()
            : r.given().stream().filter(g -> g != null && !g.isBlank()).map(String::strip).toList();
    if (family.isEmpty() || given.isEmpty()) {
      throw new ShpException("validation-failed", "name.family and name.given are required.");
    }
    String birthDate;
    try {
      birthDate = LocalDate.parse(r.birthDate()).toString();
    } catch (RuntimeException e) {
      throw new ShpException("validation-failed", "birthDate must be a date (yyyy-MM-dd).");
    }
    String rawPhone = r.phone() == null ? "" : r.phone().strip();
    String rawEmail = r.email() == null ? "" : r.email().strip().toLowerCase(Locale.ROOT);
    if (!phoneOtpEnabled && rawEmail.isEmpty()) {
      throw new ShpException(
          "validation-failed",
          "Email is required to receive a verification code; phone verification codes are not"
              + " enabled.");
    }
    if (rawPhone.isEmpty() && rawEmail.isEmpty()) {
      throw new ShpException("validation-failed", "email or phone is required.");
    }
    String phone = null;
    if (!rawPhone.isEmpty()) {
      phone =
          PatientNormalizer.normalizePhone(rawPhone)
              .orElseThrow(() ->
                  new ShpException("validation-failed", "phone is not a valid mobile number."));
    }
    if (!rawEmail.isEmpty()
        && (rawEmail.length() > 254
            || !AdultRelativeLinks.SIMPLE_EMAIL.matcher(rawEmail).matches())) {
      throw new ShpException("validation-failed", "email is not a valid address.");
    }

    if (attempts.byAccount(subject, KIND, WINDOW) >= MAX_CLAIMS) {
      audit.emit(record(subject, AuditActions.DENIED, null, "claim-record: limit per account"));
      throw new RuleException(OTP_RATE_LIMITED, "At most 5 claims per account in 24 hours.");
    }

    List<String> tokens = PatientNormalizer.nameTokens(family + " " + String.join(" ", given));
    Criteria matchCriteria =
        Criteria.where("search.nameTokens")
            .all(tokens)
            .size(tokens.size())
            .and("search.birthDate")
            .is(birthDate)
            .and("search.active")
            .is(true);
    if (phone != null) {
      matchCriteria = matchCriteria.and("search.phone").is(phone);
    }
    if (!rawEmail.isEmpty()) {
      matchCriteria =
          matchCriteria
              .and("resource.telecom")
              .elemMatch(
                  Criteria.where("system")
                      .is("email")
                      .and("value")
                      .regex("^" + Pattern.quote(rawEmail) + "$", "i"));
    }
    List<Document> candidates =
        mongo.find(Query.query(matchCriteria).limit(2), Document.class, "patients");
    String destForHash = !rawEmail.isEmpty() ? rawEmail : phone;
    String phoneHash = attempts.phoneHash(destForHash);
    String patientId = null;
    String challengeId = null;
    // exactly one candidate, and the destination in it has codes left
    if (candidates.size() == 1 && attempts.codesSentTo(phoneHash, WINDOW) < MAX_CODES_PER_NUMBER) {
      Document matchedDoc = candidates.getFirst();
      String storedEmail = AdultRelativeLinks.extractStoredEmail(matchedDoc);
      String otpTarget = storedEmail != null ? storedEmail : (phoneOtpEnabled ? phone : null);
      if (otpTarget != null) {
        try {
          challengeId = otp.send(PURPOSE, otpTarget, "vi");
          patientId = matchedDoc.getString("_id");
        } catch (OtpClient.ChannelUnsupported e) {
          throw new ShpException(
              "validation-failed",
              "Phone verification codes are not enabled; please use an email address.");
        } catch (RuntimeException e) {
          // the answer stays the same; the person can ask again or go to the counter
          LOG.warn("No code sent for a record claim: {}", e.getClass().getSimpleName());
        }
      }
    }
    attempts.record(subject, KIND, phoneHash, patientId, challengeId);
  }

  /** C28: link the account to the claimed record; returns its id. */
  public String verify(String subject, String issuer, boolean alreadyLinked, String code) {
    if (alreadyLinked) {
      throw new ShpException("already-registered");
    }
    if (code == null || !CODE.matcher(code).matches()) {
      throw new ShpException("validation-failed", "otp must be 6 digits.");
    }
    Document claim =
        attempts
            .latestOpen(subject, KIND, CODE_VALID)
            .orElseThrow(() -> new RuleException(OTP_INVALID, "No code is waiting."));
    String id = claim.getString("_id");
    if (claim.getInteger("failures", 0) >= MAX_WRONG_CODES) {
      throw new RuleException(OTP_LOCKED, "Too many wrong codes.");
    }
    String challengeId = claim.getString("challengeId");
    OtpClient.Result result =
        challengeId == null ? OtpClient.Result.INVALID : otp.verify(challengeId, code);
    if (result == OtpClient.Result.LOCKED) {
      throw new RuleException(OTP_LOCKED, "Too many wrong codes.");
    }
    if (result == OtpClient.Result.INVALID) {
      if (attempts.fail(id) >= MAX_WRONG_CODES) {
        audit.emit(record(subject, AuditActions.DENIED, null, "claim-record: code locked"));
      }
      throw new RuleException(OTP_INVALID, "The code is wrong or has expired.");
    }
    if (!attempts.use(id)) {
      throw new RuleException(OTP_INVALID, "The code was used already.");
    }
    String patientId = claim.getString("patientId");
    if (mongo.exists(
        Query.query(Criteria.where("fhirUser").is("Patient/" + patientId)),
        IdentityLinkRepository.COLLECTION)) {
      audit.emit(
          record(subject, AuditActions.DENIED, patientId, "claim-record: linked to another"));
      throw new RuleException(RECORD_ALREADY_LINKED, "Please go to the counter.");
    }
    try {
      links.linkPatient(subject, issuer, patientId, subject);
    } catch (DuplicateKeyException e) {
      audit.emit(
          record(subject, AuditActions.DENIED, patientId, "claim-record: linked to another"));
      throw new RuleException(RECORD_ALREADY_LINKED, "Please go to the counter.");
    }
    if (identityResolver != null) {
      identityResolver.evict(subject);
    }
    audit.emit(record(subject, AuditActions.SUCCESS, patientId, "claim-record: code verified"));
    return patientId;
  }

  private AuditRecord record(String subject, String outcome, String patientId, String reason) {
    UUID uuid = null;
    if (patientId != null) {
      try {
        uuid = UUID.fromString(patientId);
      } catch (IllegalArgumentException e) {
        uuid = null;
      }
    }
    return AuditRecordBuilder.build(
        clock,
        SERVICE,
        AuditActions.CREATE,
        outcome,
        new AuditRecord.Actor(subject, "patient", null),
        patientId == null ? "Patient" : "Patient/" + patientId,
        uuid,
        null,
        reason,
        null,
        null,
        null);
  }
}
