package org.shp.audit.app;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.shp.audit.domain.BreakGlassReview;
import org.shp.audit.infra.MongoBreakGlassReviewStore;
import org.shp.events.CloudEvent;
import org.shp.web.errors.ShpException;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;

/** Break-glass review workflow (AUD-07, US-051). */
@Service
public class BreakGlassReviewService {

  private static final int MAX_NOTE_LENGTH = 1000;
  private static final int MAX_LIMIT = 200;

  private final MongoBreakGlassReviewStore store;
  private final Clock clock;
  private final BreakGlassAlertPublisher alertPublisher;

  public BreakGlassReviewService(
      MongoBreakGlassReviewStore store, Clock clock, BreakGlassAlertPublisher alertPublisher) {
    this.store = store;
    this.clock = clock;
    this.alertPublisher = alertPublisher;
  }

  /** Called within the audit inbox transaction. */
  public Optional<BreakGlassReview> onRecorded(CloudEvent event) {
    return onRecorded(event.id(), event.data());
  }

  public Optional<BreakGlassReview> onRecorded(String eventId, JsonNode data) {
    if (data == null
        || !"clinical".equals(data.path("service").asString(""))
        || !"break-glass-start".equals(data.path("action").asString(""))
        || !"success".equals(data.path("outcome").asString(""))
        || !"doctor".equals(data.path("actor").path("role").asString(""))) {
      return Optional.empty();
    }

    BreakGlassReview review =
        new BreakGlassReview(
            eventId,
            nullableText(data, "patientId"),
            nullableText(data.path("actor"), "subject"),
            nullableText(data.path("actor"), "fhirUser"),
            nullableText(data, "reason"),
            Instant.parse(data.path("occurredAt").asString("")),
            BreakGlassReview.NEW,
            null,
            null,
            null,
            null);

    if (!store.add(review)) {
      return Optional.empty();
    }

    alertPublisher.publish(review.id(), review.occurredAt());
    return Optional.of(review);
  }

  public List<BreakGlassReview> pending(int limit, boolean canSeeReason) {

    if (limit < 1 || limit > MAX_LIMIT) {
      throw new ShpException("validation-failed", "limit must be between 1 and 200.");
    }

    return store.pending(limit).stream()
        .map(review -> canSeeReason ? review : redact(review))
        .toList();
  }

  /** Authorization must be enforced by the API before calling this method. */
  public BreakGlassReview acknowledge(
      String id, String decision, String note, String reviewerSubject) {

    if (reviewerSubject == null || reviewerSubject.isBlank()) {
      throw new ShpException("forbidden");
    }

    if (!BreakGlassReview.validDecision(decision)) {
      throw new ShpException("validation-failed", "decision must be justified or unjustified.");
    }

    String trimmedNote = note == null ? "" : note.strip();

    if (trimmedNote.isEmpty() || trimmedNote.length() > MAX_NOTE_LENGTH) {
      throw new ShpException("validation-failed", "note must contain 1 to 1000 characters.");
    }

    var result = store.acknowledge(id, decision, trimmedNote, reviewerSubject, clock.instant());

    if (result.isPresent()) {
      return result.get();
    }

    if (store.find(id).isEmpty()) {
      throw new ShpException("not-found");
    }

    throw new ShpException(
        "invalid-state-transition", "The break-glass review is already acknowledged.");
  }

  private static BreakGlassReview redact(BreakGlassReview review) {
    return new BreakGlassReview(
        review.id(),
        review.patientId(),
        review.actorSubject(),
        review.practitionerRef(),
        null,
        review.occurredAt(),
        review.status(),
        review.decision(),
        null,
        review.reviewedBy(),
        review.reviewedAt());
  }

  private static String nullableText(JsonNode data, String key) {
    JsonNode value = data.get(key);
    return value != null && value.isString() ? value.asString() : null;
  }

  /**
   * Acknowledge using the resource version supplied by If-Match. The existing atomic new ->
   * acknowledged transition is the CAS: version 1 corresponds to new, version 2 to acknowledged.
   */
  public BreakGlassReview acknowledgeVersioned(
      String id, String decision, String note, String reviewerSubject, long expectedVersion) {

    BreakGlassReview current = store.find(id).orElseThrow(() -> new ShpException("not-found"));

    if (current.version() != expectedVersion) {
      throw new ShpException("version-conflict");
    }

    if (!BreakGlassReview.NEW.equals(current.status())) {
      throw new ShpException("invalid-state-transition");
    }

    try {
      return acknowledge(id, decision, note, reviewerSubject);

    } catch (ShpException e) {
      // Another reviewer may have completed the CAS
      // after the initial version check.
      if ("invalid-state-transition".equals(e.info().code())) {
        var latest = store.find(id);

        if (latest.isPresent() && latest.get().version() != expectedVersion) {
          throw new ShpException("version-conflict");
        }
      }

      throw e;
    }
  }
}
