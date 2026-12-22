package org.shp.audit.app;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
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

  /** Called after the audit inbox transaction committed. */
  public boolean onRecorded(CloudEvent event) {
    return onRecorded(event.id(), event.data());
  }

  /**
   * Projects a single audit record into {@code patient_access_log}; idempotent on {@code eventId}.
   */
  public boolean onRecorded(String eventId, JsonNode data) {
    if (eventId == null || eventId.isBlank() || data == null || !data.isObject()) {
      return false;
    }
    if (!"success".equals(data.path("outcome").asString(""))) {
      return false;
    }
    String patientId = nullableText(data, "patientId");
    if (patientId == null || patientId.isBlank()) {
      return false;
    }
    JsonNode actor = data.path("actor");
    String actorRole = actor.path("role").asString("");
    if (!CLINICAL_ROLES.contains(actorRole)) {
      return false;
    }
    String action = data.path("action").asString("");
    if (!ACCESS_ACTIONS.contains(action)) {
      return false;
    }
    String occurredAtRaw = data.path("occurredAt").asString("");
    if (occurredAtRaw.isBlank()) {
      return false;
    }
    Instant occurredAt;
    try {
      occurredAt = OffsetDateTime.parse(occurredAtRaw).toInstant();
    } catch (DateTimeParseException e) {
      return false;
    }
    Instant cutoff = clock.instant().minus(MongoPatientAccessLogStore.RETENTION);
    if (occurredAt.isBefore(cutoff)) {
      return false;
    }
    String rawPurpose = nullableText(data, "purposeOfUse");
    boolean emergencyAccess = "ETREAT".equals(rawPurpose) || "break-glass-start".equals(action);
    String purposeOfUse =
        emergencyAccess
            ? "ETREAT"
            : (rawPurpose != null && !rawPurpose.isBlank() ? rawPurpose : "TREAT");

    String actorFhirUser = nullableText(actor, "fhirUser");
    PatientAccessLogEntry entry =
        new PatientAccessLogEntry(
            eventId,
            patientId,
            occurredAt,
            actorRole,
            actorFhirUser,
            action,
            purposeOfUse,
            emergencyAccess);
    return store.add(entry);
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
