package org.shp.audit.app;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.shp.audit.domain.BreakGlassReview;
import org.shp.audit.domain.PatientAccessLogCursor;
import org.shp.audit.domain.PatientAccessLogEntry;
import org.shp.audit.domain.PatientAccessLogItem;
import org.shp.audit.domain.PatientAccessLogPage;
import org.shp.audit.infra.MongoBreakGlassReviewStore;
import org.shp.audit.infra.MongoPatientAccessLogStore;
import org.shp.audit.infra.PractitionerDirectoryClient;
import org.shp.events.CloudEvent;
import org.shp.web.errors.ShpException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.event.Level;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;

/**
 * Projection and query service for {@code patient_access_log} (05 §1.3, 11 A7/A8, AC-AL.1).
 *
 * <p>Only successful clinical staff accesses on a specific patient record are projected. Patient
 * self-views ({@code PATRQT}), administrative/DPO audit queries, system internal lookups, and
 * denied attempts are excluded.
 */
@Service
public class PatientAccessLogService {

  public static final int DEFAULT_LIMIT = 20;
  public static final int MAX_LIMIT = 100;
  public static final String DPO_PENDING = "pending";
  public static final String DPO_REVIEWED = "reviewed";

  /** Break-glass session TTL (15 §5: 60 minutes) plus one minute of clock skew. */
  private static final Duration BREAK_GLASS_WINDOW = Duration.ofMinutes(61);

  /** Entries handled by one {@link #repairDue} pass. */
  static final int REPAIR_LIMIT = 200;

  /** Head start of the direct projection, and the first retry delay (doubled per attempt). */
  static final Duration REPAIR_DELAY = Duration.ofSeconds(10);

  /** Failed repairs of one entry after which each further failure is logged at ERROR. */
  static final int REPAIR_ALERT_ATTEMPTS = 10;

  private static final Duration MAX_REPAIR_DELAY = Duration.ofMinutes(5);
  private static final Logger log = LoggerFactory.getLogger(PatientAccessLogService.class);

  private static final String PRACTITIONER_PREFIX = "Practitioner/";
  private static final Set<String> CLINICAL_ROLES = Set.of("doctor", "nurse");
  private static final Set<String> ACCESS_ACTIONS =
      Set.of(
          "read",
          "search",
          "create",
          "update",
          "reschedule",
          "delete",
          "download-url",
          "ai-query",
          "ai-summary",
          "break-glass-start");

  private final MongoPatientAccessLogStore store;
  private final MongoBreakGlassReviewStore reviews;
  private final PractitionerDirectoryClient practitioners;
  private final Clock clock;

  public PatientAccessLogService(
      MongoPatientAccessLogStore store,
      MongoBreakGlassReviewStore reviews,
      PractitionerDirectoryClient practitioners,
      Clock clock) {
    this.store = store;
    this.reviews = reviews;
    this.practitioners = practitioners;
    this.clock = clock;
  }

  /**
   * Called inside the audit inbox transaction: remembers an event that must be projected, so a
   * projection that fails after the commit is repaired by {@link #repairDue}.
   */
  public void enqueue(CloudEvent event) {
    toEntry(event.id(), event.data())
        .ifPresent(entry -> store.addPending(entry, clock.instant().plus(REPAIR_DELAY)));
  }

  /** Called after the audit inbox transaction committed. */
  public boolean onRecorded(CloudEvent event) {
    Optional<PatientAccessLogEntry> entry = toEntry(event.id(), event.data());
    if (entry.isEmpty()) {
      return false;
    }
    boolean added = store.add(entry.get());
    store.removePending(event.id());
    return added;
  }

  /** {@link #enqueue} for a whole batch, inside the same transaction. */
  public void enqueueAll(List<CloudEvent> events) {
    store.addPendingAll(entries(events), clock.instant().plus(REPAIR_DELAY));
  }

  /**
   * Projects only entries that have a committed row in {@code patient_access_log_pending}, then
   * removes those pending markers. Rejected duplicates never have a pending row for their own
   * payload, so they can never appear in {@code patient_access_log}.
   */
  public void projectPending(Collection<String> eventIds) {
    if (eventIds.isEmpty()) {
      return;
    }
    List<PatientAccessLogEntry> pending = store.findPendingByIds(eventIds);
    if (pending.isEmpty()) {
      return;
    }
    store.addAll(pending);
    store.removePendingAll(pending.stream().map(PatientAccessLogEntry::eventId).toList());
  }

  private List<PatientAccessLogEntry> entries(List<CloudEvent> events) {
    return events.stream().flatMap(e -> toEntry(e.id(), e.data()).stream()).toList();
  }

  /**
   * Projects entries whose direct projection failed; safe from several replicas because an entry is
   * idempotent. Stops at the first failure and postpones that entry, so an outage costs one attempt
   * per pass and a single bad entry never holds up the others.
   *
   * @return the number of entries repaired
   */
  public int repairDue() {
    int repaired = 0;
    for (MongoPatientAccessLogStore.Pending pending :
        store.duePending(clock.instant(), REPAIR_LIMIT)) {
      String eventId = pending.entry().eventId();
      try {
        store.add(pending.entry());
        store.removePending(eventId);
        repaired++;
      } catch (RuntimeException e) {
        logRepairFailure(eventId, pending.attempts() + 1, e);
        store.postponePending(eventId, clock.instant().plus(retryDelay(pending.attempts())));
        break;
      }
    }
    return repaired;
  }

  /** Names the error type only: a MongoDB error message can contain the document. */
  private static void logRepairFailure(String eventId, int attempts, RuntimeException e) {
    log.atLevel(attempts > REPAIR_ALERT_ATTEMPTS ? Level.ERROR : Level.WARN)
        .log(
            "Patient access log repair failed for event {} (attempt {}): {}",
            eventId,
            attempts,
            e.getClass().getSimpleName());
  }

  private static Duration retryDelay(int attempts) {
    Duration delay = REPAIR_DELAY.multipliedBy(1L << Math.min(attempts, 5));
    return delay.compareTo(MAX_REPAIR_DELAY) < 0 ? delay : MAX_REPAIR_DELAY;
  }

  /**
   * Projects a single audit record into {@code patient_access_log}; idempotent on {@code eventId}.
   */
  public boolean onRecorded(String eventId, JsonNode data) {
    return toEntry(eventId, data).map(store::add).orElse(false);
  }

  /**
   * The entry of an audit record, empty when the record is not shown to patients. Never throws for
   * bad data, because {@link #enqueue} calls it inside the intake transaction.
   */
  private Optional<PatientAccessLogEntry> toEntry(String eventId, JsonNode data) {
    if (eventId == null || eventId.isBlank() || data == null || !data.isObject()) {
      return Optional.empty();
    }
    if (!"success".equals(data.path("outcome").asString(""))) {
      return Optional.empty();
    }
    String patientId = nullableText(data, "patientId");
    if (patientId == null || patientId.isBlank()) {
      return Optional.empty();
    }
    JsonNode actor = data.path("actor");
    String actorRole = actor.path("role").asString("");
    if (!CLINICAL_ROLES.contains(actorRole)) {
      return Optional.empty();
    }
    String action = data.path("action").asString("");
    if (!ACCESS_ACTIONS.contains(action)) {
      return Optional.empty();
    }
    String occurredAtRaw = data.path("occurredAt").asString("");
    if (occurredAtRaw.isBlank()) {
      return Optional.empty();
    }
    Instant occurredAt;
    try {
      // Millisecond precision and range, as MongoDB stores it.
      occurredAt =
          Instant.ofEpochMilli(OffsetDateTime.parse(occurredAtRaw).toInstant().toEpochMilli());
    } catch (DateTimeParseException | ArithmeticException e) {
      return Optional.empty();
    }
    Instant cutoff = clock.instant().minus(MongoPatientAccessLogStore.RETENTION);
    if (occurredAt.isBefore(cutoff)) {
      return Optional.empty();
    }
    String rawPurpose = nullableText(data, "purposeOfUse");
    boolean emergencyAccess = "ETREAT".equals(rawPurpose) || "break-glass-start".equals(action);
    String purposeOfUse =
        emergencyAccess
            ? "ETREAT"
            : (rawPurpose != null && !rawPurpose.isBlank() ? rawPurpose : "TREAT");

    String actorFhirUser = nullableText(actor, "fhirUser");
    return Optional.of(
        new PatientAccessLogEntry(
            eventId,
            patientId,
            occurredAt,
            actorRole,
            actorFhirUser,
            action,
            purposeOfUse,
            emergencyAccess));
  }

  public PatientAccessLogPage listForPatient(String patientId, int limit, String rawCursor) {
    if (patientId == null || patientId.isBlank()) {
      throw new ShpException("validation-failed", "patientId is required.");
    }
    if (limit < 1 || limit > MAX_LIMIT) {
      throw new ShpException("validation-failed", "limit must be between 1 and 100.");
    }
    PatientAccessLogCursor cursor = null;
    if (rawCursor != null) {
      try {
        cursor = PatientAccessLogCursor.decode(rawCursor);
      } catch (IllegalArgumentException e) {
        throw new ShpException("validation-failed", e.getMessage());
      }
    }

    Instant since = clock.instant().minus(MongoPatientAccessLogStore.RETENTION);
    List<PatientAccessLogEntry> rows = store.findPage(patientId, since, limit, cursor);

    boolean hasMore = rows.size() > limit;
    List<PatientAccessLogEntry> pageRows = hasMore ? rows.subList(0, limit) : rows;
    String nextCursor = null;
    if (hasMore && !pageRows.isEmpty()) {
      PatientAccessLogEntry last = pageRows.get(pageRows.size() - 1);
      nextCursor = new PatientAccessLogCursor(last.occurredAt(), last.eventId()).encode();
    }

    // One review query and one lookup per distinct practitioner for the whole page.
    List<BreakGlassReview> pageReviews = reviewsFor(patientId, pageRows);
    Map<String, Optional<PractitionerDirectoryClient.Summary>> staff = new HashMap<>();
    for (PatientAccessLogEntry row : pageRows) {
      extractPractitionerId(row.actorFhirUser())
          .ifPresent(id -> staff.computeIfAbsent(id, practitioners::summary));
    }
    List<PatientAccessLogItem> items =
        pageRows.stream().map(row -> toItem(row, staff, pageReviews)).toList();
    return new PatientAccessLogPage(items, nextCursor);
  }

  private List<BreakGlassReview> reviewsFor(String patientId, List<PatientAccessLogEntry> rows) {
    List<PatientAccessLogEntry> emergency =
        rows.stream().filter(PatientAccessLogEntry::emergencyAccess).toList();
    if (emergency.isEmpty()) {
      return List.of();
    }
    // Rows are newest first.
    Instant newest = emergency.get(0).occurredAt();
    Instant oldest = emergency.get(emergency.size() - 1).occurredAt();
    return reviews.findForPatient(patientId, oldest.minus(BREAK_GLASS_WINDOW), newest);
  }

  private PatientAccessLogItem toItem(
      PatientAccessLogEntry entry,
      Map<String, Optional<PractitionerDirectoryClient.Summary>> staff,
      List<BreakGlassReview> pageReviews) {
    Optional<PractitionerDirectoryClient.Summary> summary =
        extractPractitionerId(entry.actorFhirUser()).flatMap(staff::get);
    String actorName = summary.map(PractitionerDirectoryClient.Summary::displayName).orElse(null);
    String department = summary.map(PractitionerDirectoryClient.Summary::department).orElse(null);
    String dpoReviewStatus = resolveDpoReviewStatus(entry, pageReviews);

    return new PatientAccessLogItem(
        entry.occurredAt(),
        entry.actorRole(),
        actorName,
        department,
        entry.action(),
        entry.purposeOfUse(),
        entry.emergencyAccess(),
        dpoReviewStatus);
  }

  /**
   * The review of the session itself (same event id), otherwise of the latest session the same
   * practitioner started for this patient within {@link #BREAK_GLASS_WINDOW} before the access.
   */
  private static String resolveDpoReviewStatus(
      PatientAccessLogEntry entry, List<BreakGlassReview> pageReviews) {
    if (!entry.emergencyAccess()) {
      return null;
    }
    Instant earliest = entry.occurredAt().minus(BREAK_GLASS_WINDOW);
    return pageReviews.stream()
        .filter(r -> r.id().equals(entry.eventId()))
        .findFirst()
        .or(() ->
            pageReviews.stream()
                .filter(r -> r.practitionerRef() != null)
                .filter(r -> r.practitionerRef().equals(entry.actorFhirUser()))
                .filter(r -> !r.occurredAt().isAfter(entry.occurredAt()))
                .filter(r -> !r.occurredAt().isBefore(earliest))
                .max(Comparator.comparing(BreakGlassReview::occurredAt)))
        .filter(r -> BreakGlassReview.ACKNOWLEDGED.equals(r.status()))
        .map(r -> DPO_REVIEWED)
        .orElse(DPO_PENDING);
  }

  static Optional<String> extractPractitionerId(String fhirUser) {
    if (fhirUser == null || !fhirUser.startsWith(PRACTITIONER_PREFIX)) {
      return Optional.empty();
    }
    String id = fhirUser.substring(PRACTITIONER_PREFIX.length()).strip();
    return id.isEmpty() ? Optional.empty() : Optional.of(id);
  }

  private static String nullableText(JsonNode data, String key) {
    JsonNode value = data.get(key);
    return value != null && value.isString() ? value.asString() : null;
  }
}
