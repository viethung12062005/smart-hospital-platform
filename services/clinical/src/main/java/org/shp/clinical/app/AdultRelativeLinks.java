package org.shp.clinical.app;

import com.mongodb.client.result.UpdateResult;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.bson.Document;
import org.shp.authz.Principal;
import org.shp.clinical.domain.PatientNormalizer;
import org.shp.clinical.infra.IdentityLinkRepository;
import org.shp.clinical.infra.LinkAttempts;
import org.shp.clinical.infra.MongoProfileLinks;
import org.shp.events.Uuids;
import org.shp.events.audit.AuditActions;
import org.shp.events.audit.AuditRecord;
import org.shp.events.audit.AuditRecordBuilder;
import org.shp.events.audit.AuditSink;
import org.shp.web.auth.IdentityResolver;
import org.shp.web.errors.ShpException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.mongodb.core.FindAndModifyOptions;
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
  static final Pattern SIMPLE_EMAIL = Pattern.compile("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$");

  /** C25 result. */
  public record Linked(
      String profileId,
      String patientId,
      String displayName,
      String scope,
      String status,
      Instant expiresAt) {
    public Linked(
        String profileId, String patientId, String scope, String status, Instant expiresAt) {
      this(profileId, patientId, null, scope, status, expiresAt);
    }
  }

  /** C24 body (supports phone, email, or both; delivers OTP via email when available). */
  public record LinkRequest(
      String family,
      List<String> given,
      String birthDate,
      String phone,
      String email,
      String scope) {
    public LinkRequest(
        String family, List<String> given, String birthDate, String phone, String scope) {
      this(family, given, birthDate, phone, null, scope);
    }
  }

  /** C29 body. */
  public record CounterGrantRequest(
      String phone, String email, String scope, Boolean consentDeclaration, String consentRef) {}

  /** C29 result. */
  public record CounterGrantResult(
      String profileId, String patientId, String scope, String status, Instant expiresAt) {}

  private final MongoTemplate mongo;
  private final LinkAttempts attempts;
  private final OtpClient otp;
  private final AuditSink audit;
  private final Clock clock;
  private final IdentityResolver identityResolver;
  private final ProfileLinkNotifier profileLinkNotifier;
  private final boolean phoneOtpEnabled;

  public AdultRelativeLinks(
      MongoTemplate mongo,
      LinkAttempts attempts,
      OtpClient otp,
      AuditSink audit,
      Clock clock,
      IdentityResolver identityResolver,
      ProfileLinkNotifier profileLinkNotifier) {
    this(mongo, attempts, otp, audit, clock, identityResolver, profileLinkNotifier, "email");
  }

  @Autowired
  public AdultRelativeLinks(
      MongoTemplate mongo,
      LinkAttempts attempts,
      OtpClient otp,
      AuditSink audit,
      Clock clock,
      IdentityResolver identityResolver,
      ProfileLinkNotifier profileLinkNotifier,
      @Value("${shp.notification.enabled-channels:email}") String enabledChannels) {
    this.mongo = mongo;
    this.attempts = attempts;
    this.otp = otp;
    this.audit = audit;
    this.clock = clock;
    this.identityResolver = identityResolver;
    this.profileLinkNotifier = profileLinkNotifier;
    this.phoneOtpEnabled = RecordClaims.isPhoneOtpEnabled(enabledChannels);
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
    String rawPhone = r.phone() == null ? "" : r.phone().strip();
    String rawEmail = r.email() == null ? "" : r.email().strip().toLowerCase(Locale.ROOT);
    if (!phoneOtpEnabled && rawEmail.isEmpty()) {
      throw new ShpException(
          "validation-failed",
          "Email is required to receive a verification code; phone verification codes are not"
              + " enabled.");
    }
    if (rawPhone.isEmpty() && rawEmail.isEmpty()) {
      throw new ShpException("validation-failed", "phone or email is required.");
    }
    String phone = null;
    if (!rawPhone.isEmpty()) {
      phone =
          PatientNormalizer.normalizePhone(rawPhone)
              .orElseThrow(() ->
                  new ShpException("validation-failed", "phone is not a valid mobile number."));
    }
    if (!rawEmail.isEmpty()
        && (rawEmail.length() > 254 || !SIMPLE_EMAIL.matcher(rawEmail).matches())) {
      throw new ShpException("validation-failed", "email is not a valid address.");
    }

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
        !adult
            ? List.of()
            : mongo.find(Query.query(matchCriteria).limit(2), Document.class, "patients");
    String destForRateHash = !rawEmail.isEmpty() ? rawEmail : phone;
    String phoneHash = attempts.phoneHash(destForRateHash);
    String requestId = Uuids.v7(clock).toString();
    String patientId = null;
    String challengeId = null;
    if (candidates.size() == 1 && attempts.codesSentTo(phoneHash, WINDOW) < 3) {
      Document matchedDoc = candidates.getFirst();
      String candidate = matchedDoc.getString("_id");
      if (!candidate.equals(ownPatientId) && !alreadyLinked(subject, candidate, now)) {
        String storedEmail = extractStoredEmail(matchedDoc);
        String otpTarget =
            !rawEmail.isEmpty()
                ? rawEmail
                : (storedEmail != null ? storedEmail : (phoneOtpEnabled ? phone : null));
        if (otpTarget != null) {
          try {
            challengeId = otp.send(PURPOSE, otpTarget, "vi");
            patientId = candidate;
          } catch (OtpClient.ChannelUnsupported e) {
            throw new ShpException(
                "validation-failed",
                "Phone verification codes are not enabled; please use an email address.");
          } catch (RuntimeException e) {
            LOG.warn("No code sent for a profile link: {}", e.getClass().getSimpleName());
          }
        }
      }
    }
    if (patientId != null) {
      // Remove any previously revoked or expired row for (accountSub, patientId) before inserting
      mongo.remove(
          Query.query(
              Criteria.where("accountSub")
                  .is(subject)
                  .and("patientId")
                  .is(patientId)
                  .orOperator(
                      Criteria.where("status").ne("active"),
                      Criteria.where("expiresAt").lte(Date.from(now)))),
          MongoProfileLinks.COLLECTION);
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
            FindAndModifyOptions.options().returnNew(true),
            Document.class,
            MongoProfileLinks.COLLECTION);
    if (link == null) {
      deny(subject, requestId, "profile-link: no pending link");
      throw new RecordClaims.RuleException(RecordClaims.OTP_INVALID, "No code is waiting.");
    }
    identityResolver.evict(subject);
    audit.emit(
        record(
            subject,
            AuditActions.UPDATE,
            AuditActions.SUCCESS,
            requestId,
            "profile-link: code verified"));
    String patientId = link.getString("patientId");
    String scope = link.getString("scope");
    String displayName =
        extractDisplayName(
            patientId == null ? null : mongo.findById(patientId, Document.class, "patients"));
    activeOwnerSubject(patientId)
        .ifPresent(ownerSub -> profileLinkNotifier.notifyLinked(ownerSub, patientId, scope, "otp"));
    return new Linked(requestId, patientId, displayName, scope, "active", expires);
  }

  /**
   * C26: revoke an active or pending profile link. Allowed for the managing account, the record
   * owner, or a nurse; any other caller or missing/revoked link answers 404. Never deletes the
   * Patient record.
   */
  public void revoke(Principal caller, String linkId) {
    boolean isNurse = caller.roles().contains("nurse");
    String actorRole = isNurse ? "nurse" : caller.roles().stream().findFirst().orElse("patient");
    Document link =
        linkId == null || linkId.isBlank()
            ? null
            : mongo.findOne(
                Query.query(Criteria.where("_id").is(linkId).and("status").in("active", "pending")),
                Document.class,
                MongoProfileLinks.COLLECTION);
    if (link == null) {
      audit.emit(
          record(
              caller.subject(),
              actorRole,
              AuditActions.DELETE,
              AuditActions.DENIED,
              linkId,
              "profile-link: not found or not active"));
      throw new ShpException("not-found");
    }
    String previousStatus = link.getString("status");
    String accountSub = link.getString("accountSub");
    String patientId = link.getString("patientId");
    boolean isManager = caller.subject() != null && caller.subject().equals(accountSub);
    boolean isOwner = caller.fhirUserId() != null && caller.fhirUserId().equals(patientId);
    if (!isManager && !isOwner && !isNurse) {
      audit.emit(
          record(
              caller.subject(),
              actorRole,
              AuditActions.DELETE,
              AuditActions.DENIED,
              linkId,
              "profile-link: not authorized"));
      throw new ShpException("not-found");
    }
    Instant now = clock.instant();
    Document updated =
        mongo.findAndModify(
            Query.query(Criteria.where("_id").is(linkId).and("status").in("active", "pending")),
            new Update().set("status", "revoked").set("revokedAt", Date.from(now)),
            FindAndModifyOptions.options().returnNew(true),
            Document.class,
            MongoProfileLinks.COLLECTION);
    if (updated == null) {
      audit.emit(
          record(
              caller.subject(),
              actorRole,
              AuditActions.DELETE,
              AuditActions.DENIED,
              linkId,
              "profile-link: already revoked"));
      throw new ShpException("not-found");
    }
    identityResolver.evict(accountSub);
    audit.emit(
        record(
            caller.subject(),
            actorRole,
            AuditActions.DELETE,
            AuditActions.SUCCESS,
            linkId,
            "profile-link: revoked"));
    if ("active".equals(previousStatus)) {
      if (isNurse && !isManager && !isOwner) {
        if (accountSub != null) {
          profileLinkNotifier.notifyRevoked(accountSub, patientId, "nurse");
        }
        activeOwnerSubject(patientId)
            .ifPresent(ownerSub -> profileLinkNotifier.notifyRevoked(ownerSub, patientId, "nurse"));
      } else if (isManager) {
        activeOwnerSubject(patientId)
            .ifPresent(
                ownerSub -> profileLinkNotifier.notifyRevoked(ownerSub, patientId, "patient"));
      } else if (isOwner && accountSub != null) {
        profileLinkNotifier.notifyRevoked(accountSub, patientId, "patient");
      }
    }
  }

  /**
   * C29: nurse records a relative's authorization at the counter after verifying documents.
   * Effective immediately for 12 months.
   */
  public CounterGrantResult grantAtCounter(
      Principal nurse, String patientId, CounterGrantRequest req) {
    if (req == null) {
      throw new ShpException(
          "validation-failed", "scope, consentDeclaration and phone or email are required.");
    }
    if (!Boolean.TRUE.equals(req.consentDeclaration())) {
      throw new ShpException("validation-failed", "consentDeclaration must be true.");
    }
    if (req.scope() == null || !SCOPES.contains(req.scope())) {
      throw new ShpException("validation-failed", "scope must be booking or records.");
    }
    String rawPhone = req.phone() == null ? "" : req.phone().strip();
    String rawEmail = req.email() == null ? "" : req.email().strip();
    if (rawPhone.isEmpty() && rawEmail.isEmpty()) {
      throw new ShpException("validation-failed", "phone or email is required.");
    }
    String normalizedPhone = null;
    if (!rawPhone.isEmpty()) {
      normalizedPhone =
          PatientNormalizer.normalizePhone(rawPhone)
              .orElseThrow(() ->
                  new ShpException("validation-failed", "phone is not a valid mobile number."));
    }
    String consentRef =
        req.consentRef() == null || req.consentRef().isBlank() ? null : req.consentRef().strip();

    Document target =
        patientId == null || patientId.isBlank()
            ? null
            : mongo.findOne(
                Query.query(Criteria.where("_id").is(patientId).and("search.active").is(true)),
                Document.class,
                "patients");
    if (target == null || !isAdult(target)) {
      throw new ShpException("not-found");
    }

    Criteria granteeCriteria = Criteria.where("search.active").is(true);
    if (normalizedPhone != null) {
      granteeCriteria = granteeCriteria.and("search.phone").is(normalizedPhone);
    }
    if (!rawEmail.isEmpty()) {
      granteeCriteria =
          granteeCriteria
              .and("resource.telecom")
              .elemMatch(
                  Criteria.where("system")
                      .is("email")
                      .and("value")
                      .regex("^" + Pattern.quote(rawEmail) + "$", "i"));
    }
    List<Document> grantees =
        mongo.find(Query.query(granteeCriteria).limit(2), Document.class, "patients");
    if (grantees.size() != 1) {
      throw new ShpException("not-found");
    }
    String granteePatientId = grantees.getFirst().getString("_id");
    String accountSub =
        activeOwnerSubject(granteePatientId).orElseThrow(() -> new ShpException("not-found"));

    Instant now = clock.instant();
    Document existing =
        mongo.findOne(
            Query.query(Criteria.where("accountSub").is(accountSub).and("patientId").is(patientId)),
            Document.class,
            MongoProfileLinks.COLLECTION);
    if (existing != null && isActiveUnexpired(existing, now)) {
      throw new ShpException(
          "invalid-state-transition",
          "An active link already exists for this account and patient.");
    }

    String excludeId = existing == null ? null : existing.getString("_id");
    if (countedLinks(accountSub, now, excludeId) >= DependentProfiles.MAX_PROFILES) {
      throw new DependentProfiles.RuleException(
          DependentProfiles.PROFILE_LIMIT, "At most 10 profiles per account.");
    }

    Instant expires = now.atZone(DependentProfiles.ZONE).plusMonths(MONTHS_VALID).toInstant();
    String profileId;
    if (existing != null) {
      profileId = existing.getString("_id");
      UpdateResult result =
          mongo.updateFirst(
              Query.query(
                  Criteria.where("_id")
                      .is(profileId)
                      .orOperator(
                          Criteria.where("status").ne("active"),
                          Criteria.where("expiresAt").lte(Date.from(now)))),
              new Update()
                  .set("relationship", "proxy")
                  .set("scope", req.scope())
                  .set("status", "active")
                  .set("establishedBy", "counter")
                  .set("consentRef", consentRef)
                  .set("expiresAt", Date.from(expires))
                  .set("createdAt", Date.from(now))
                  .set("revokedAt", null),
              MongoProfileLinks.COLLECTION);
      if (result.getModifiedCount() == 0) {
        throw new ShpException(
            "invalid-state-transition",
            "An active link already exists for this account and patient.");
      }
    } else {
      profileId = Uuids.v7(clock).toString();
      try {
        mongo.insert(
            new Document("_id", profileId)
                .append("accountSub", accountSub)
                .append("patientId", patientId)
                .append("relationship", "proxy")
                .append("scope", req.scope())
                .append("status", "active")
                .append("establishedBy", "counter")
                .append("consentRef", consentRef)
                .append("expiresAt", Date.from(expires))
                .append("createdAt", Date.from(now))
                .append("revokedAt", null),
            MongoProfileLinks.COLLECTION);
      } catch (DuplicateKeyException e) {
        throw new ShpException(
            "invalid-state-transition",
            "An active link already exists for this account and patient.");
      }
    }

    identityResolver.evict(accountSub);
    audit.emit(
        record(
            nurse.subject(),
            "nurse",
            AuditActions.CREATE,
            AuditActions.SUCCESS,
            profileId,
            "profile-link: granted at counter"));
    activeOwnerSubject(patientId)
        .ifPresent(ownerSub ->
            profileLinkNotifier.notifyLinked(ownerSub, patientId, req.scope(), "counter"));
    return new CounterGrantResult(profileId, patientId, req.scope(), "active", expires);
  }

  private Optional<String> activeOwnerSubject(String patientId) {
    Document link =
        mongo.findOne(
            Query.query(
                Criteria.where("fhirUser").is("Patient/" + patientId).and("disabled").ne(true)),
            Document.class,
            IdentityLinkRepository.COLLECTION);
    return link == null ? Optional.empty() : Optional.ofNullable(link.getString("_id"));
  }

  private boolean isAdult(Document patient) {
    Document search = patient.get("search", Document.class);
    String birthDate = search == null ? null : search.getString("birthDate");
    if (birthDate == null || birthDate.isBlank()) {
      return false;
    }
    try {
      LocalDate today = LocalDate.now(clock.withZone(DependentProfiles.ZONE));
      return !LocalDate.parse(birthDate).isAfter(today.minusYears(ADULT_AGE));
    } catch (RuntimeException e) {
      return false;
    }
  }

  private static boolean isActiveUnexpired(Document link, Instant now) {
    if (!"active".equals(link.getString("status"))) {
      return false;
    }
    Date expiresAt = link.getDate("expiresAt");
    return expiresAt == null || expiresAt.toInstant().isAfter(now);
  }

  private long countedLinks(String accountSub, Instant now, String excludeId) {
    Criteria criteria =
        Criteria.where("accountSub")
            .is(accountSub)
            .and("status")
            .in("pending", "active")
            .andOperator(
                new Criteria()
                    .orOperator(
                        Criteria.where("expiresAt").is(null),
                        Criteria.where("expiresAt").gt(Date.from(now))));
    if (excludeId != null) {
      criteria = criteria.and("_id").ne(excludeId);
    }
    return mongo.count(Query.query(criteria), MongoProfileLinks.COLLECTION);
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

  static String extractDisplayName(Document patientDoc) {
    if (patientDoc == null) {
      return null;
    }
    Document resource = patientDoc.get("resource", Document.class);
    if (resource == null) {
      return null;
    }
    List<?> names = resource.get("name", List.class);
    if (names == null || names.isEmpty() || !(names.getFirst() instanceof Document nameDoc)) {
      return null;
    }
    String text = nameDoc.getString("text");
    if (text != null && !text.isBlank()) {
      return text.strip();
    }
    String family = nameDoc.getString("family");
    List<?> givenList = nameDoc.get("given", List.class);
    StringBuilder sb = new StringBuilder();
    if (family != null && !family.isBlank()) {
      sb.append(family.strip());
    }
    if (givenList != null) {
      for (Object g : givenList) {
        if (g instanceof String s && !s.isBlank()) {
          if (!sb.isEmpty()) {
            sb.append(' ');
          }
          sb.append(s.strip());
        }
      }
    }
    return sb.isEmpty() ? null : sb.toString();
  }

  static String extractStoredEmail(Document patientDoc) {
    if (patientDoc == null) {
      return null;
    }
    Document resource = patientDoc.get("resource", Document.class);
    if (resource == null) {
      return null;
    }
    List<?> telecoms = resource.get("telecom", List.class);
    if (telecoms == null) {
      return null;
    }
    for (Object item : telecoms) {
      if (item instanceof Document t && "email".equalsIgnoreCase(t.getString("system"))) {
        String val = t.getString("value");
        if (val != null && !val.isBlank()) {
          return val.strip().toLowerCase(Locale.ROOT);
        }
      }
    }
    return null;
  }

  private void deny(String subject, String requestId, String reason) {
    audit.emit(record(subject, AuditActions.UPDATE, AuditActions.DENIED, requestId, reason));
  }

  private AuditRecord record(
      String subject, String action, String outcome, String linkId, String reason) {
    return record(subject, "patient", action, outcome, linkId, reason);
  }

  private AuditRecord record(
      String subject, String role, String action, String outcome, String linkId, String reason) {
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
        new AuditRecord.Actor(subject, role, null),
        linkId == null ? RESOURCE : RESOURCE + "/" + linkId,
        uuid,
        null,
        reason,
        null,
        null,
        null);
  }
}
