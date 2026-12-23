package org.shp.notification.config;

import org.shp.notification.app.ReminderWorkLoop;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Configuration
@EnableScheduling
@EnableConfigurationProperties(ReminderDispatchProperties.class)
class ReminderRecoveryScheduling {}

@Component
class ReminderRecoveryJob {

  private static final Logger log = LoggerFactory.getLogger(ReminderRecoveryJob.class);

  private final ReminderWorkLoop workLoop;

  ReminderRecoveryJob(ReminderWorkLoop workLoop) {
    this.workLoop = workLoop;
  }

  @Scheduled(fixedDelayString = "${shp.notification.reminders.recovery-interval-ms:60000}")
  public void recoverStuckReminders() {
    try {
      workLoop.recoverStuckReminders();
    } catch (RuntimeException e) {
      log.warn("Reminder recovery failed, will retry: {}", e.getClass().getSimpleName());
    }
  }
}
