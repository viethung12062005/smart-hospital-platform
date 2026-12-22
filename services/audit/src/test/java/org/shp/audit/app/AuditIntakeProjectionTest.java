package org.shp.audit.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.shp.audit.domain.PatientAccessLogEntry;
import org.shp.audit.infra.AuditSpool;
import org.shp.audit.infra.MongoBreakGlassReviewStore;
import org.shp.audit.infra.MongoPatientAccessLogStore;
import org.shp.events.CloudEvent;
import org.shp.messaging.Inbox;
import org.springframework.dao.DataAccessResourceFailureException;
import tools.jackson.databind.json.JsonMapper;

/** The patient access log projection never touches the audit inbox transaction. */
class AuditIntakeProjectionTest {

  private final MongoPatientAccessLogStore store = mock(MongoPatientAccessLogStore.class);
  private final PatientAccessLogService accessLog =
      new PatientAccessLogService(
          store,
          mock(MongoBreakGlassReviewStore.class),
          id -> Optional.empty(),
          Clock.fixed(Instant.parse("2026-12-22T09:00:00Z"), ZoneOffset.UTC));
  private final AuditIntake intake =
      new AuditIntake(
          mock(AuditSpool.class), "audit-0", mock(BreakGlassReviewService.class), accessLog);
  private final CloudEvent event = mock(CloudEvent.class);

  @Test
  void projectsAfterTheCommitAndSwallowsAProjectionFailure() {
    event("2026-12-22T09:00:00+07:00");
    List<String> order = new ArrayList<>();
    when(store.add(any()))
        .thenAnswer(call -> {
          order.add("projected");
          throw new DataAccessResourceFailureException("mongo down");
        });
    Inbox inbox =
        (consumer, e, handler) -> {
          handler.run();
          order.add("committed");
          return true;
        };

    assertThat(intake.handleOnce(inbox, "audit", event, () -> {})).isTrue();
    assertThat(order).containsExactly("committed", "projected");
  }

  @Test
  void readsAnOffsetTimestampAndSkipsAnUnreadableOne() {
    event("2026-12-22T09:00:00+07:00");
    intake.handleOnce((c, e, h) -> true, "audit", event, () -> {});
    var entry = ArgumentCaptor.forClass(PatientAccessLogEntry.class);
    verify(store).add(entry.capture());
    assertThat(entry.getValue().occurredAt()).isEqualTo(Instant.parse("2026-12-22T02:00:00Z"));

    event("not-a-time");
    assertThat(intake.handleOnce((c, e, h) -> true, "audit", event, () -> {})).isTrue();
  }

  @Test
  void aRedeliveredEventIsProjectedAgainAndItsPendingMarkerRemoved() {
    event("2026-12-22T08:00:00Z");
    // The process died between the commit and the projection: the inbox reports a duplicate.
    assertThat(intake.handleOnce((c, e, h) -> false, "audit", event, () -> {})).isFalse();
    var order = inOrder(store);
    order.verify(store).add(any());
    order.verify(store).removePending("ev-1");
  }

  @Test
  void aTimestampMongoCannotStoreNeverAbortsTheIntake() {
    event("+300000000-01-01T00:00:00Z");
    intake.onRecorded(event);
    verify(store, never()).addPending(any(), any());
  }

  @Test
  void projectsNothingWhenIntakeFails() {
    event("2026-12-22T08:00:00Z");
    Inbox failing =
        (c, e, h) -> {
          throw new IllegalStateException("rolled back");
        };
    assertThatThrownBy(() -> intake.handleOnce(failing, "audit", event, () -> {}))
        .isInstanceOf(IllegalStateException.class);
    verify(store, never()).add(any());
  }

  private void event(String occurredAt) {
    when(event.id()).thenReturn("ev-1");
    when(event.data())
        .thenReturn(
            JsonMapper.builder()
                .build()
                .readTree(
                    """
                    {"eventId":"ev-1","occurredAt":"%s","action":"read","outcome":"success",
                     "actor":{"role":"doctor","fhirUser":"Practitioner/d1"},"patientId":"p1"}
                    """
                        .formatted(occurredAt)));
  }
}
