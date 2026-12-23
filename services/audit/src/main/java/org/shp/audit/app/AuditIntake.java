package org.shp.audit.app;

import java.util.List;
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
            event.id(),
            e.getClass().getSimpleName());
      }
    }
    return first;
  }

  public void onRecorded(CloudEvent event) {
    if (event.data() == null || !event.id().equals(event.data().path("eventId").asString(""))) {

      throw new PoisonEventException(event.id(), event.type(), List.of("data /eventId"));
    }

    spool.add(event.id(), instance, event.data().toString());

    reviews.onRecorded(event);

    if (accessLog != null) {
      accessLog.enqueue(event);
    }
  }
}
