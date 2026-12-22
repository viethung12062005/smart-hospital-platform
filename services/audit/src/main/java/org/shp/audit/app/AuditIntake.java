package org.shp.audit.app;

import java.util.List;
import org.shp.audit.infra.AuditSpool;
import org.shp.events.CloudEvent;
import org.shp.messaging.PoisonEventException;

/**
 * Takes a validated audit event and puts its record in the spool. The spool, break-glass review,
 * and patient access log projection join the inbox transaction.
 */
public class AuditIntake {

  public static final String TYPE = "shp.audit.recorded.v1";
  public static final String CONSUMER = "audit";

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

  public void onRecorded(CloudEvent event) {
    if (event.data() == null || !event.id().equals(event.data().path("eventId").asString(""))) {

      throw new PoisonEventException(event.id(), event.type(), List.of("data /eventId"));
    }

    spool.add(event.id(), instance, event.data().toString());

    reviews.onRecorded(event);

    if (accessLog != null) {
      accessLog.onRecorded(event);
    }
  }
}
