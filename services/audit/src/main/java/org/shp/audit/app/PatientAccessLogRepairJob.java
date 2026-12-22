package org.shp.audit.app;

import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Repeats failed patient access log projections on its own thread, so a slow or failing projection
 * never delays the batch writer or the query-sink shipper on the shared scheduler.
 */
public class PatientAccessLogRepairJob implements AutoCloseable {

  private static final Logger log = LoggerFactory.getLogger(PatientAccessLogRepairJob.class);

  private final PatientAccessLogService accessLog;
  private final Duration interval;
  private ScheduledExecutorService executor;

  public PatientAccessLogRepairJob(PatientAccessLogService accessLog, Duration interval) {
    this.accessLog = accessLog;
    this.interval = interval;
  }

  public synchronized void start() {
    if (executor != null) {
      return;
    }
    executor =
        Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().name("patient-access-log-repair").daemon().factory());
    executor.scheduleWithFixedDelay(
        this::runSafely, interval.toMillis(), interval.toMillis(), TimeUnit.MILLISECONDS);
  }

  private void runSafely() {
    try {
      int repaired = accessLog.repairDue();
      if (repaired > 0) {
        log.info("Patient access log repair added {} pending entries", repaired);
      }
    } catch (RuntimeException e) {
      // An escaping exception would cancel the schedule.
      log.warn("Patient access log repair failed, will retry: {}", e.getClass().getSimpleName());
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
