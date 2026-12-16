package org.shp.audit.app;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.shp.audit.domain.AuditExport;
import org.shp.audit.domain.AuditExportRequest;
import org.shp.audit.domain.AuditExportStatus;
import org.shp.audit.infra.AuditCsvWriter;
import org.shp.audit.infra.AuditExportBlobStore;
import org.shp.audit.infra.AuditExportRepository;
import org.shp.audit.infra.AuditExportSource;
import org.shp.web.errors.ShpException;
import tools.jackson.databind.json.JsonMapper;

class AuditExportJobTest {

  private static final Instant NOW = Instant.parse("2026-12-16T08:00:00Z");

  private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);

  private static final JsonMapper JSON = JsonMapper.builder().build();

  private static final AuditExportRequest REQUEST =
      new AuditExportRequest(NOW.minus(Duration.ofDays(366)), NOW, null, "csv", "Synthetic report");

  private AuditExportRepository repository;
  private AuditExportSource source;
  private AuditExportBlobStore store;
  private AuditCsvWriter writer;
  private AuditExportJob worker;

  private String id;
  private String name;

  @BeforeEach
  void setup() {

    repository = mock(AuditExportRepository.class);
    source = mock(AuditExportSource.class);
    store = mock(AuditExportBlobStore.class);

    writer = new AuditCsvWriter();

    worker = new AuditExportJob(repository, source, writer, () -> store, CLOCK);

    id = UUID.randomUUID().toString();
    name = id + ".csv";

    when(repository.claimNext()).thenReturn(Optional.empty());

    when(repository.findExpired()).thenReturn(Optional.empty());

    when(repository.findFailedForCleanup()).thenReturn(Optional.empty());
  }

  @AfterEach
  void close() {
    worker.close();
  }

  private AuditExport job(AuditExportStatus status, boolean hideReason) {

    return new AuditExport(
        id,
        "synthetic-user",
        REQUEST,
        hideReason,
        status,
        NOW.minusSeconds(60),
        NOW.minusSeconds(30),
        status.active() ? null : NOW,
        status == AuditExportStatus.COMPLETED ? NOW : null,
        status == AuditExportStatus.COMPLETED ? name : null,
        null,
        status == AuditExportStatus.FAILED ? "dependency-unavailable" : null);
  }

  @Test
  void processesPendingExportAndCompletesIt() {

    var running = job(AuditExportStatus.RUNNING, false);

    var records =
        List.of(
            JSON.readTree(
                """
                {"eventId":"synthetic","action":"read","reason":"report"}
                """));

    when(repository.claimNext()).thenReturn(Optional.of(running));

    when(source.read(REQUEST)).thenReturn(records);

    when(store.put(eq(id), any(byte[].class))).thenReturn(name);

    when(repository.complete(id, name, 1)).thenReturn(true);

    worker.runOnce();

    verify(store).put(id, writer.write(records, false));

    verify(repository).complete(id, name, 1);

    verify(repository, never()).fail(eq(id), any());
  }

  @Test
  void usesRestrictedViewForAdminExport() {

    var records =
        List.of(
            JSON.readTree(
                """
                {"action":"read","reason":"synthetic emergency"}
                """));

    when(repository.claimNext()).thenReturn(Optional.of(job(AuditExportStatus.RUNNING, true)));

    when(source.read(REQUEST)).thenReturn(records);

    when(store.put(eq(id), any(byte[].class))).thenReturn(name);

    when(repository.complete(id, name, 1)).thenReturn(true);

    worker.runOnce();

    verify(store).put(id, writer.write(records, true));

    verify(repository).complete(id, name, 1);
  }

  @Test
  void emptyExportStillProducesCsv() {

    when(repository.claimNext()).thenReturn(Optional.of(job(AuditExportStatus.RUNNING, false)));

    when(source.read(REQUEST)).thenReturn(List.of());

    when(store.put(eq(id), any(byte[].class))).thenReturn(name);

    when(repository.complete(id, name, 0)).thenReturn(true);

    worker.runOnce();

    verify(store).put(id, writer.write(List.of(), false));

    verify(repository).complete(id, name, 0);
  }

  @Test
  void sourceFailureMarksJobFailed() {

    when(repository.claimNext()).thenReturn(Optional.of(job(AuditExportStatus.RUNNING, false)));

    when(source.read(REQUEST)).thenThrow(new ShpException("dependency-unavailable"));

    worker.runOnce();

    verify(repository).fail(id, "dependency-unavailable");

    verify(store, never()).put(any(), any());
  }

  @Test
  void uploadFailureMarksJobFailed() {

    when(repository.claimNext()).thenReturn(Optional.of(job(AuditExportStatus.RUNNING, false)));

    when(source.read(REQUEST)).thenReturn(List.of());

    when(store.put(eq(id), any(byte[].class)))
        .thenThrow(new ShpException("dependency-unavailable"));

    worker.runOnce();

    verify(repository).fail(id, "dependency-unavailable");

    verify(repository, never()).complete(any(), any(), eq(0L));
  }

  @Test
  void staleWorkerCannotPublishCompletedExport() {

    when(repository.claimNext()).thenReturn(Optional.of(job(AuditExportStatus.RUNNING, false)));

    when(source.read(REQUEST)).thenReturn(List.of());

    when(store.put(eq(id), any(byte[].class))).thenReturn(name);

    when(repository.complete(id, name, 0)).thenReturn(false);

    when(repository.findOwned(id, "synthetic-user"))
        .thenReturn(Optional.of(job(AuditExportStatus.FAILED, false)));

    worker.runOnce();

    verify(store).delete(name);
  }

  @Test
  void recoversAbandonedJobsAfterThirtyMinutes() {

    worker.runOnce();

    verify(repository).recoverAbandoned(NOW.minus(Duration.ofMinutes(30)));
  }

  @Test
  void deletesExpiredBlobBeforeMarkingExpired() {

    when(repository.findExpired()).thenReturn(Optional.of(job(AuditExportStatus.COMPLETED, false)));

    worker.runOnce();

    var order = org.mockito.Mockito.inOrder(store, repository);

    order.verify(store).delete(name);

    order.verify(repository).markExpired(id);
  }

  @Test
  void expiredBlobCleanupFailureKeepsJobForRetry() {

    when(repository.findExpired()).thenReturn(Optional.of(job(AuditExportStatus.COMPLETED, false)));

    when(store.delete(name)).thenThrow(new ShpException("dependency-unavailable"));

    worker.runOnce();

    verify(repository, never()).markExpired(id);
  }

  @Test
  void cleansBlobLeftByFailedJob() {

    when(repository.findFailedForCleanup())
        .thenReturn(Optional.of(job(AuditExportStatus.FAILED, false)));

    worker.runOnce();

    var order = org.mockito.Mockito.inOrder(store, repository);

    order.verify(store).delete(name);

    order.verify(repository).markFailedCleaned(id);
  }

  @Test
  void failedJobCleanupCanRetry() {

    when(repository.findFailedForCleanup())
        .thenReturn(Optional.of(job(AuditExportStatus.FAILED, false)));

    when(store.delete(name)).thenThrow(new ShpException("dependency-unavailable"));

    worker.runOnce();

    verify(repository, never()).markFailedCleaned(id);
  }

  @Test
  void noPendingJobDoesNotReadAuditRecords() {

    worker.runOnce();

    verify(source, never()).read(any());

    verify(store, never()).put(any(), any());
  }
}
