package org.shp.audit.app;

import java.time.Clock;
import java.time.Duration;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import org.shp.audit.domain.AuditExport;
import org.shp.audit.domain.AuditExportStatus;
import org.shp.audit.infra.AuditCsvWriter;
import org.shp.audit.infra.AuditExportBlobStore;
import org.shp.audit.infra.AuditExportRepository;
import org.shp.audit.infra.AuditExportSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;

/** Processes durable audit export jobs outside the audit ingestion scheduler. */
public class AuditExportJob implements AutoCloseable {

  private static final Logger log = LoggerFactory.getLogger(AuditExportJob.class);

  public static final Duration MAX_RUNNING_AGE = Duration.ofMinutes(30);

  private final AuditExportRepository repository;
  private final AuditExportSource source;
  private final AuditCsvWriter csvWriter;
  private final Supplier<AuditExportBlobStore> blobStore;
  private final Clock clock;

  private final AtomicBoolean busy = new AtomicBoolean();

  private final ExecutorService executor =
      Executors.newSingleThreadExecutor(Thread.ofPlatform().name("audit-export-worker").factory());

  private volatile boolean ready;

  public AuditExportJob(
      AuditExportRepository repository,
      AuditExportSource source,
      AuditCsvWriter csvWriter,
      Supplier<AuditExportBlobStore> blobStore,
      Clock clock) {

    this.repository = repository;
    this.source = source;
    this.csvWriter = csvWriter;
    this.blobStore = blobStore;
    this.clock = clock;
  }

  /** Called only after the repository indexes have been initialized. */
  public void start() {
    ready = true;
  }

  @Scheduled(fixedDelayString = "${shp.audit-export.poll-interval:1s}")
  public void poll() {

    if (!ready || !busy.compareAndSet(false, true)) {
      return;
    }

    try {
      executor.execute(() -> {
        try {
          runOnce();
        } catch (RuntimeException e) {
          log.warn("Audit export worker iteration failed");
        } finally {
          busy.set(false);
        }
      });

    } catch (RejectedExecutionException e) {
      busy.set(false);
    }
  }

  /** One bounded worker iteration; independently callable in tests. */
  public void runOnce() {

    recoverAbandoned();
    cleanupExpired();
    cleanupFailed();

    repository.claimNext().ifPresent(this::process);
  }

  private void process(AuditExport job) {

    try {
      var records = source.read(job.request());

      byte[] csv = csvWriter.write(records, job.hideReason());

      var store = blobStore.get();

      String name = store.put(job.id(), csv);

      boolean completed = repository.complete(job.id(), name, records.size());

      if (!completed) {

        // Another replica may have timed out this job.
        // Never publish a successful result for an abandoned job.
        var current = repository.findOwned(job.id(), job.owner());

        if (current.isPresent() && current.get().status() == AuditExportStatus.FAILED) {

          store.delete(name);
        }

        log.warn("Audit export no longer owns its running state");
      }

    } catch (RuntimeException e) {

      // A conditional update cannot overwrite an already completed job.
      repository.fail(job.id(), "dependency-unavailable");

      // Never log CSV contents, filter values, purpose or SAS URLs.
      log.warn("Audit export processing failed");
    }
  }

  private void recoverAbandoned() {

    long recovered = repository.recoverAbandoned(clock.instant().minus(MAX_RUNNING_AGE));

    if (recovered > 0) {
      log.warn("Recovered {} abandoned audit exports", recovered);
    }
  }

  private void cleanupExpired() {

    try {
      repository
          .findExpired()
          .ifPresent(job -> {
            blobStore.get().delete(job.blobName());
            repository.markExpired(job.id());
          });

    } catch (RuntimeException e) {

      // Keep the existing state so the next iteration can retry.
      log.warn("Expired audit export cleanup failed");
    }
  }

  private void cleanupFailed() {

    try {
      repository
          .findFailedForCleanup()
          .ifPresent(job -> {
            String name = AuditExportBlobStore.blobName(job.id());

            blobStore.get().delete(name);

            repository.markFailedCleaned(job.id());
          });

    } catch (RuntimeException e) {
      log.warn("Failed audit export cleanup will retry");
    }
  }

  @Override
  public void close() {

    ready = false;

    executor.shutdownNow();
  }
}
