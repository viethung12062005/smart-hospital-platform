package org.shp.notification.config;

import org.bson.Document;
import org.shp.notification.app.ReminderDispatcher;
import org.shp.notification.app.ReminderWorkLoop;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Scheduled dispatch loop for appointment reminders (US-043, NTF-05). Enabled by default; poll
 * interval defaults to 15s, well within NFR-P8's 5-minute SLA.
 */
@Component
@ConditionalOnProperty(
    name = "shp.notification.reminders.dispatch.enabled",
    havingValue = "true",
    matchIfMissing = true)
public class ReminderDispatchScheduling {

  private static final Logger log = LoggerFactory.getLogger(ReminderDispatchScheduling.class);

  private final ReminderWorkLoop workLoop;
  private final ReminderDispatcher dispatcher;

  public ReminderDispatchScheduling(ReminderWorkLoop workLoop, ReminderDispatcher dispatcher) {
    this.workLoop = workLoop;
    this.dispatcher = dispatcher;
  }

  @Scheduled(fixedDelayString = "${shp.notification.reminders.poll-interval-ms:15000}")
  public void processDueReminders() {
    try {
      workLoop.runBatch(this::dispatchSafely);
    } catch (RuntimeException e) {
      log.warn("Reminder dispatch batch failed, will retry: {}", e.getClass().getSimpleName());
    }
  }

  private void dispatchSafely(Document claimed) {
    try {
      dispatcher.dispatch(claimed);
    } catch (RuntimeException e) {
      log.warn(
          "Reminder dispatch failed for id={}: {}",
          claimed.getString("_id"),
          e.getClass().getSimpleName());
    }
  }
}
