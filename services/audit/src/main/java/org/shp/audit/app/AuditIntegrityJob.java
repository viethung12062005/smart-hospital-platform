package org.shp.audit.app;

import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Repeats the integrity check on its own thread: walking the whole chain takes long and must not
 * delay the batch writer or the query-sink shipper on the shared scheduler (NFR-SEC5).
 */
public class AuditIntegrityJob implements AutoCloseable {

  private static final Logger log = LoggerFactory.getLogger(AuditIntegrityJob.class);

  private final AuditIntegrityCheck check;
  private final Duration initialDelay;
  private final Duration interval;
  private ScheduledExecutorService executor;

  public AuditIntegrityJob(AuditIntegrityCheck check, Duration initialDelay, Duration interval) {
    this.check = check;
    this.initialDelay = initialDelay;
    this.interval = interval;
  }

  public synchronized void start() {
    if (executor != null) {
      return;
    }
    executor =
        Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().name("audit-integrity").daemon().factory());
    executor.scheduleWithFixedDelay(
        this::runSafely, initialDelay.toMillis(), interval.toMillis(), TimeUnit.MILLISECONDS);
  }

  private void runSafely() {
    try {
      check.run();
    } catch (RuntimeException e) {
      // An escaping exception would cancel the schedule.
      log.error("Audit integrity check failed, will retry: {}", e.toString());
    }
  }

  @Override
  public synchronized void close() {
    if (executor != null) {
      executor.shutdownNow();
      executor = null;
    }
  }
}
