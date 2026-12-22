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
  private int concurrency = 16;
  private double maxSendsPerSecond = 20.0;
  private Duration shutdownTimeout = Duration.ofSeconds(20);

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

  public int getConcurrency() {
    return concurrency;
  }

  public void setConcurrency(int concurrency) {
    if (concurrency < 1 || concurrency > 64) {
      throw new IllegalArgumentException(
          "shp.notification.reminders.concurrency must be between 1 and 64");
    }
    this.concurrency = concurrency;
  }

  public double getMaxSendsPerSecond() {
    return maxSendsPerSecond;
  }

  public void setMaxSendsPerSecond(double maxSendsPerSecond) {
    if (Double.isNaN(maxSendsPerSecond) || maxSendsPerSecond < 0.0) {
      throw new IllegalArgumentException(
          "shp.notification.reminders.max-sends-per-second must be >= 0");
    }
    this.maxSendsPerSecond = maxSendsPerSecond;
  }

  public Duration getShutdownTimeout() {
    return shutdownTimeout;
  }

  public void setShutdownTimeout(Duration shutdownTimeout) {
    if (shutdownTimeout == null || shutdownTimeout.isNegative() || shutdownTimeout.isZero()) {
      throw new IllegalArgumentException(
          "shp.notification.reminders.shutdown-timeout must be positive");
    }
    this.shutdownTimeout = shutdownTimeout;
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
