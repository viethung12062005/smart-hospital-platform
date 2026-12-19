package org.shp.notification.config;

import org.shp.notification.app.DpoAlertWorkLoop;
import org.shp.notification.app.DpoContactResolver;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Scheduled delivery and stuck-claim recovery for break-glass DPO alerts (AUD-07, AC-10.1). Default
 * poll interval is 15s, well within the 5-minute DPO alert SLA; retries use queue backoff.
 */
@Component
public class DpoAlertScheduling {

  private static final Logger log = LoggerFactory.getLogger(DpoAlertScheduling.class);

  private final DpoAlertWorkLoop workLoop;
  private final DpoContactResolver contactResolver;

  public DpoAlertScheduling(DpoAlertWorkLoop workLoop, DpoContactResolver contactResolver) {
    this.workLoop = workLoop;
    this.contactResolver = contactResolver;
  }

  @Scheduled(fixedDelayString = "${shp.notification.dpo-alerts.poll-interval-ms:15000}")
  public void processDueAlerts() {
    try {
      workLoop.runBatch(contactResolver);
    } catch (RuntimeException e) {
      log.warn("DPO alert delivery batch failed, will retry: {}", e.getClass().getSimpleName());
    }
  }

  @Scheduled(fixedDelayString = "${shp.notification.dpo-alerts.recovery-interval-ms:60000}")
  public void recoverStuckAlerts() {
    try {
      workLoop.recoverStuckDeliveries();
    } catch (RuntimeException e) {
      log.warn("DPO alert recovery failed, will retry: {}", e.getClass().getSimpleName());
    }
  }
}
