package org.shp.audit.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.shp.audit.domain.BreakGlassReview;
import org.shp.audit.infra.MongoBreakGlassReviewStore;
import org.shp.events.CloudEvents;
import org.shp.web.errors.ShpException;
import tools.jackson.databind.JsonNode;

class BreakGlassReviewServiceTest {

  private static final Instant NOW = Instant.parse("2026-12-12T15:00:00Z");

  private MongoBreakGlassReviewStore store;
  private BreakGlassAlertPublisher alertPublisher;
  private BreakGlassReviewService service;

  @BeforeEach
  void setUp() {
    store = mock(MongoBreakGlassReviewStore.class);
    alertPublisher = mock(BreakGlassAlertPublisher.class);
    service = new BreakGlassReviewService(store, Clock.fixed(NOW, ZoneOffset.UTC), alertPublisher);
  }

  @Test
  void successfulBreakGlassCreatesNewReview() {
    when(store.add(any(BreakGlassReview.class))).thenReturn(true);

    var result = service.onRecorded("event-1", event("break-glass-start", "success"));

    ArgumentCaptor<BreakGlassReview> captor = ArgumentCaptor.forClass(BreakGlassReview.class);

    verify(store).add(captor.capture());

    BreakGlassReview review = captor.getValue();

    assertThat(result).contains(review);

    assertThat(review.id()).isEqualTo("event-1");
    assertThat(review.status()).isEqualTo("new");
    assertThat(review.actorSubject()).isEqualTo("doctor-1");
    assertThat(review.reason()).isEqualTo("Fake emergency reason");
    assertThat(review.occurredAt()).isEqualTo(NOW);
    assertThat(review.decision()).isNull();

    verify(alertPublisher).publish("event-1", NOW);
  }

  @Test
  void deniedBreakGlassDoesNotCreateReview() {
    assertThat(service.onRecorded("event-1", event("break-glass-start", "denied"))).isEmpty();

    verifyNoInteractions(store, alertPublisher);
  }

  @Test
  void failedBreakGlassDoesNotCreateReview() {
    assertThat(service.onRecorded("event-1", event("break-glass-start", "error"))).isEmpty();

    verifyNoInteractions(store, alertPublisher);
  }

  @Test
  void ordinaryAuditEventDoesNotCreateReview() {
    assertThat(service.onRecorded("event-1", event("read", "success"))).isEmpty();

    verifyNoInteractions(store, alertPublisher);
  }

  @Test
  void duplicateBreakGlassReturnsNoNewReview() {
    when(store.add(any(BreakGlassReview.class))).thenReturn(true, false);

    var data = event("break-glass-start", "success");

    assertThat(service.onRecorded("event-1", data)).isPresent();

    assertThat(service.onRecorded("event-1", data)).isEmpty();

    verify(store, times(2)).add(any(BreakGlassReview.class));
    verify(alertPublisher, times(1)).publish("event-1", NOW);
  }

  @Test
  void adminCannotSeeReasonOrNote() {
    when(store.pending(20)).thenReturn(List.of(review()));

    BreakGlassReview result = service.pending(20, false).getFirst();

    assertThat(result.reason()).isNull();
    assertThat(result.note()).isNull();
    assertThat(result.status()).isEqualTo("new");
  }

  @Test
  void dpoCanSeeReason() {
    when(store.pending(20)).thenReturn(List.of(review()));

    assertThat(service.pending(20, true).getFirst().reason()).isEqualTo("Fake emergency reason");
  }

  @Test
  void invalidDecisionIsRejected() {
    assertThatThrownBy(() -> service.acknowledge("event-1", "approved", "note", "dpo-1"))
        .isInstanceOf(ShpException.class);

    verifyNoInteractions(store);
  }

  @Test
  void missingNoteIsRejected() {
    assertThatThrownBy(() -> service.acknowledge("event-1", "justified", " ", "dpo-1"))
        .isInstanceOf(ShpException.class);

    verifyNoInteractions(store);
  }

  @Test
  void validDecisionIsPersisted() {
    var acknowledged =
        new BreakGlassReview(
            "event-1",
            "patient-1",
            "doctor-1",
            "Practitioner/doctor-1",
            "Fake emergency reason",
            NOW,
            "acknowledged",
            "justified",
            "Reviewed",
            "dpo-1",
            NOW);

    when(store.acknowledge("event-1", "justified", "Reviewed", "dpo-1", NOW))
        .thenReturn(Optional.of(acknowledged));

    var result = service.acknowledge("event-1", "justified", "Reviewed", "dpo-1");

    assertThat(result.status()).isEqualTo("acknowledged");
    assertThat(result.decision()).isEqualTo("justified");
    assertThat(result.reviewedBy()).isEqualTo("dpo-1");
  }

  @Test
  void unknownReviewIsRejected() {
    when(store.acknowledge(any(), any(), any(), any(), any())).thenReturn(Optional.empty());

    when(store.find("missing")).thenReturn(Optional.empty());

    assertThatThrownBy(() -> service.acknowledge("missing", "justified", "Reviewed", "dpo-1"))
        .isInstanceOf(ShpException.class);
  }

  @Test
  void repeatedReviewCannotOverwriteDecision() {
    when(store.acknowledge(any(), any(), any(), any(), any())).thenReturn(Optional.empty());

    when(store.find("event-1")).thenReturn(Optional.of(review()));

    assertThatThrownBy(() -> service.acknowledge("event-1", "unjustified", "Reviewed", "dpo-2"))
        .isInstanceOf(ShpException.class);
  }

  @Test
  void invalidLimitIsRejected() {
    assertThatThrownBy(() -> service.pending(201, true)).isInstanceOf(ShpException.class);

    verifyNoInteractions(store);
  }

  private static JsonNode event(String action, String outcome) {

    return CloudEvents.JSON.readTree(
        """
        {
          "service": "clinical",
          "action": "%s",
          "outcome": "%s",
          "occurredAt": "2026-12-12T15:00:00Z",
          "patientId": "patient-1",
          "actor": {
            "subject": "doctor-1",
            "role": "doctor",
            "fhirUser": "Practitioner/doctor-1"
          },
          "reason": "Fake emergency reason"
        }
        """
            .formatted(action, outcome));
  }

  private static BreakGlassReview review() {
    return new BreakGlassReview(
        "event-1",
        "patient-1",
        "doctor-1",
        "Practitioner/doctor-1",
        "Fake emergency reason",
        NOW,
        "new",
        null,
        null,
        null,
        null);
  }
}
