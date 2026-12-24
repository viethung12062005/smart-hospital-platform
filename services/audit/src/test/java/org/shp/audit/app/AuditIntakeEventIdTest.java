package org.shp.audit.app;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.shp.audit.infra.AuditSpool;
import org.shp.events.CloudEvent;
import org.shp.messaging.PoisonEventException;
import tools.jackson.databind.json.JsonMapper;

/**
 * The Python producers (ai, ml) put the record id in the envelope id as well as in data.eventId: an
 * event with equal ids is accepted, one with different ids is refused (05-storage-audit-blob §1).
 */
class AuditIntakeEventIdTest {

  private final AuditSpool spool = mock(AuditSpool.class);
  private final BreakGlassReviewService reviews = mock(BreakGlassReviewService.class);
  private final AuditIntake intake = new AuditIntake(spool, "audit-0", reviews);

  @Test
  void acceptsAnEventFromPythonWhoseEnvelopeIdIsItsRecordEventId() throws Exception {
    String eventId = UUID.randomUUID().toString();
    String data =
        """
        {"eventId":"%s","occurredAt":"2026-12-24T09:00:00.000Z","service":"ml","action":"read",
         "outcome":"success","actor":{"subject":"dr-cardio","role":"doctor"},"patientId":null,
         "resource":"Prediction","reason":null}
        """
            .formatted(eventId);
    CloudEvent event =
        new CloudEvent(
            "1.0",
            eventId,
            "/services/ml",
            "shp.audit.recorded.v1",
            "Audit/" + eventId,
            Instant.parse("2026-12-24T09:00:00Z"),
            "application/json",
            "https://shp.example.org/schemas/audit/recorded/v1.json",
            null,
            JsonMapper.builder().build().readTree(data));

    intake.onRecorded(event);

    verify(spool).add(eventId, "audit-0", event.data().toString());
  }

  @Test
  void refusesAnEventWhoseEnvelopeIdDiffersFromItsEventId() throws Exception {
    String eventId = UUID.randomUUID().toString();
    CloudEvent event =
        new CloudEvent(
            "1.0",
            UUID.randomUUID().toString(),
            "/services/ml",
            "shp.audit.recorded.v1",
            "Audit/" + eventId,
            Instant.parse("2026-12-24T09:00:00Z"),
            "application/json",
            null,
            null,
            JsonMapper.builder().build().readTree("{\"eventId\":\"" + eventId + "\"}"));

    assertThatThrownBy(() -> intake.onRecorded(event)).isInstanceOf(PoisonEventException.class);
  }
}
