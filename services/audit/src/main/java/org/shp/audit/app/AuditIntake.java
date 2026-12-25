package org.shp.audit.app;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import org.shp.audit.infra.AuditSpool;
import org.shp.events.CloudEvent;
import org.shp.messaging.Inbox;
import org.shp.messaging.PoisonEventException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Takes a validated audit event and puts its record in the spool. The spool and break-glass review
 * join the inbox transaction, together with a pending marker for the patient access log. The
 * projection itself runs after the commit ({@link #handleOnce}), so its failure can never abort or
 * roll back audit intake; the marker lets {@link PatientAccessLogRepairJob} repeat it.
 */
public class AuditIntake {

  public static final String TYPE = "shp.audit.recorded.v1";
  public static final String CONSUMER = "audit";

  private static final Pattern UUID_PATTERN =
      Pattern.compile(
          "^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$");

  private static final Logger log = LoggerFactory.getLogger(AuditIntake.class);

  private final AuditSpool spool;
  private final String instance;
  private final BreakGlassReviewService reviews;
  private final PatientAccessLogService accessLog;

  public AuditIntake(AuditSpool spool, String instance, BreakGlassReviewService reviews) {
    this(spool, instance, reviews, null);
  }

  public AuditIntake(
      AuditSpool spool,
      String instance,
      BreakGlassReviewService reviews,
      PatientAccessLogService accessLog) {

    this.spool = spool;
    this.instance = instance;
    this.reviews = reviews;
    this.accessLog = accessLog;
  }

  /**
   * Wraps the inbox: runs the transactional intake, then projects the event into the patient access
   * log. The projection also runs for a redelivered event (it is idempotent), which repairs a crash
   * between the commit and the projection. When the intake itself fails nothing is projected.
   */
  public boolean handleOnce(Inbox inbox, String consumer, CloudEvent event, Runnable handler) {
    boolean first = inbox.handleOnce(consumer, event, handler);
    if (accessLog != null) {
      try {
        accessLog.onRecorded(event);
      } catch (RuntimeException e) {
        // The audit record is safe and the pending marker is kept: the repair job retries.
        log.warn(
            "Patient access log projection failed for event {}, will retry: {}",
            safeId(event.id()),
            e.getClass().getSimpleName());
      }
    }
    return first;
  }

  /** Returns {@code id} only when it has UUID syntax so unvalidated text never reaches logs. */
  public static String safeId(String id) {
    return id != null && UUID_PATTERN.matcher(id).matches() ? id : "<invalid>";
  }

  private static String safeType(String type) {
    return TYPE.equals(type) ? type : "<invalid>";
  }

  /** Rejects an event whose record does not carry its own eventId. */
  public void verify(CloudEvent event) {
    if (event.data() == null || !event.id().equals(event.data().path("eventId").asString(""))) {
      throw new PoisonEventException(
          safeId(event.id()), safeType(event.type()), List.of("data /eventId"));
    }
  }

  /**
   * {@link #onRecorded} for verified, not yet processed events, with one write per collection. Must
   * run inside the transaction that records their inbox markers.
   */
  public void recordAll(List<CloudEvent> events) {
    Map<String, CloudEvent> unique = new LinkedHashMap<>();
    events.forEach(e -> unique.putIfAbsent(e.id(), e));
    Map<String, String> lines = new LinkedHashMap<>();
    unique.forEach((id, e) -> lines.put(id, e.data().toString()));
    spool.addAll(instance, lines);
    unique.values().forEach(reviews::onRecorded);
    if (accessLog != null) {
      accessLog.enqueueAll(List.copyOf(unique.values()));
    }
  }

  /** Projects committed pending entries for these event ids after the intake transaction. */
  public void projectPending(List<String> eventIds) {
    if (accessLog != null && !eventIds.isEmpty()) {
      try {
        accessLog.projectPending(eventIds);
      } catch (RuntimeException e) {
        // The audit records are safe and the pending markers are kept: the repair job retries.
        log.warn(
            "Patient access log projection failed for {} events, will retry: {}",
            eventIds.size(),
            e.getClass().getSimpleName());
      }
    }
  }

  public void onRecorded(CloudEvent event) {
    verify(event);
    spool.add(event.id(), instance, event.data().toString());

    reviews.onRecorded(event);

    if (accessLog != null) {
      accessLog.enqueue(event);
    }
  }
}
