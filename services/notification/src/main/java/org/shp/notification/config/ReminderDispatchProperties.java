package org.shp.notification.config;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Configuration for scheduled appointment reminder dispatch (US-043, NTF-05).
 *
 * <p>Dispatch is enabled by default and polls within NFR-P8's 5-minute SLA. {@code maxLateness}
 * bounds how late a backlog reminder may still be sent (strictly larger than the 81-minute
 * 5-attempt retry schedule).
 */
@ConfigurationProperties(prefix = "shp.notification.reminders")
public class ReminderDispatchProperties {

  private Dispatch dispatch = new Dispatch();
  private long pollIntervalMs = 15_000;
  private long recoveryIntervalMs = 60_000;
  private Duration maxLateness = Duration.ofHours(2);
  private String manageBaseUrl = "https://shp.local/appointments";

  public Dispatch getDispatch() {
    return dispatch;
  }

  public void setDispatch(Dispatch dispatch) {
    this.dispatch = dispatch != null ? dispatch : new Dispatch();
  }

  public long getPollIntervalMs() {
    return pollIntervalMs;
  }

  public void setPollIntervalMs(long pollIntervalMs) {
    this.pollIntervalMs = pollIntervalMs;
  }

  public long getRecoveryIntervalMs() {
    return recoveryIntervalMs;
  }

  public void setRecoveryIntervalMs(long recoveryIntervalMs) {
    this.recoveryIntervalMs = recoveryIntervalMs;
  }

  public Duration getMaxLateness() {
    return maxLateness;
  }

  public void setMaxLateness(Duration maxLateness) {
    this.maxLateness = maxLateness != null ? maxLateness : Duration.ofHours(2);
  }

  public String getManageBaseUrl() {
    return manageBaseUrl;
  }

  public void setManageBaseUrl(String manageBaseUrl) {
    this.manageBaseUrl =
        (manageBaseUrl != null && !manageBaseUrl.isBlank())
            ? manageBaseUrl
            : "https://shp.local/appointments";
  }

  public static class Dispatch {
    private boolean enabled = true;

    public boolean isEnabled() {
      return enabled;
    }

    public void setEnabled(boolean enabled) {
      this.enabled = enabled;
    }
  }
}
