package org.shp.audit.app;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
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

  private static final Duration BREAK_GLASS_WINDOW = Duration.ofHours(4);
  private static final String PRACTITIONER_PREFIX = "Practitioner/";
  private static final Set<String> CLINICAL_ROLES = Set.of("doctor", "nurse");
  private static final Set<String> ACCESS_ACTIONS =
      Set.of(
          "read",
          "create",
          "update",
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

  /** Called within the audit inbox transaction. */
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
    Instant occurredAt = Instant.parse(occurredAtRaw);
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

    List<PatientAccessLogItem> items = pageRows.stream().map(this::toItem).toList();
    return new PatientAccessLogPage(items, nextCursor);
  }

  private PatientAccessLogItem toItem(PatientAccessLogEntry entry) {
    Optional<PractitionerDirectoryClient.Summary> summary =
        extractPractitionerId(entry.actorFhirUser()).flatMap(practitioners::summary);
    String actorName = summary.map(PractitionerDirectoryClient.Summary::displayName).orElse(null);
    String department = summary.map(PractitionerDirectoryClient.Summary::department).orElse(null);
    String dpoReviewStatus = resolveDpoReviewStatus(entry);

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

  private String resolveDpoReviewStatus(PatientAccessLogEntry entry) {
    if (!entry.emergencyAccess()) {
      return null;
    }
    return reviews
        .findForAccess(
            entry.eventId(),
            entry.patientId(),
            entry.actorFhirUser(),
            entry.occurredAt(),
            BREAK_GLASS_WINDOW)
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
