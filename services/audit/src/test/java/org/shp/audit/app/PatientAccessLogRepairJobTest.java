package org.shp.audit.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.after;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.shp.audit.domain.PatientAccessLogEntry;
import org.shp.audit.infra.MongoBreakGlassReviewStore;
import org.shp.audit.infra.MongoPatientAccessLogStore;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessResourceFailureException;

/** The repair schedule and its failure logs, without MongoDB. */
class PatientAccessLogRepairJobTest {

  private static final Instant NOW = Instant.parse("2026-12-22T09:00:00Z");

  @Test
  void runsAgainAfterAnExceptionAndStopsWhenClosed() throws InterruptedException {
    var service = mock(PatientAccessLogService.class);
    when(service.repairDue()).thenThrow(new IllegalStateException("simulated")).thenReturn(1);
    var job = new PatientAccessLogRepairJob(service, Duration.ofMillis(20));
    try {
      job.start();
      verify(service, timeout(5000).atLeast(3)).repairDue();
    } finally {
      job.close();
    }
    Thread.sleep(100); // a run that was in progress ends
    clearInvocations(service);
    verify(service, after(200).never()).repairDue();
  }

  @Test
  void closeWithoutStartAndASecondCloseAreHarmless() {
    var service = mock(PatientAccessLogService.class);
    var job = new PatientAccessLogRepairJob(service, Duration.ofMinutes(1));
    job.close();
    job.start();
    job.close();
    job.close();
    verify(service, never()).repairDue();
  }

  @Test
  void anEntryThatKeepsFailingIsLoggedAtErrorWithoutPatientData() {
    int limit = PatientAccessLogService.REPAIR_ALERT_ATTEMPTS;
    ILoggingEvent tenth = logOfFailureAfter(limit - 1);
    assertThat(tenth.getLevel()).isEqualTo(Level.WARN);

    ILoggingEvent eleventh = logOfFailureAfter(limit);
    assertThat(eleventh.getLevel()).isEqualTo(Level.ERROR);
    assertThat(eleventh.getFormattedMessage())
        .contains("ev-1", "DataAccessResourceFailureException")
        .doesNotContain("patient-1", "Practitioner/d1");
    assertThat(eleventh.getThrowableProxy()).isNull();
  }

  private static ILoggingEvent logOfFailureAfter(int attempts) {
    var entry =
        new PatientAccessLogEntry(
            "ev-1", "patient-1", NOW, "doctor", "Practitioner/d1", "read", "TREAT", false);
    var store = mock(MongoPatientAccessLogStore.class);
    when(store.duePending(any(), anyInt()))
        .thenReturn(List.of(new MongoPatientAccessLogStore.Pending(entry, attempts)));
    doThrow(new DataAccessResourceFailureException("write failed: {patientId: patient-1}"))
        .when(store)
        .add(entry);
    var service =
        new PatientAccessLogService(
            store,
            mock(MongoBreakGlassReviewStore.class),
            id -> Optional.empty(),
            Clock.fixed(NOW, ZoneOffset.UTC));

    Logger logger = (Logger) LoggerFactory.getLogger(PatientAccessLogService.class);
    var logs = new ListAppender<ILoggingEvent>();
    logs.start();
    logger.addAppender(logs);
    try {
      assertThat(service.repairDue()).isZero();
    } finally {
      logger.detachAppender(logs);
    }
    verify(store).postponePending("ev-1", NOW.plus(Duration.ofMinutes(5)));
    assertThat(logs.list).hasSize(1);
    return logs.list.get(0);
  }
}
