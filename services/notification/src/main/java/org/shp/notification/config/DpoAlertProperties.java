package org.shp.notification.config;

import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Configuration for break-glass DPO alert delivery (AUD-07, AC-10.1).
 *
 * <p>Recipient contacts are loaded from configuration or mounted secrets and must never be
 * persisted or logged.
 */
@ConfigurationProperties(prefix = "shp.notification.dpo-alerts")
public class DpoAlertProperties {

  private long pollIntervalMs = 15_000;
  private long recoveryIntervalMs = 60_000;
  private Map<String, RecipientContact> recipients = new LinkedHashMap<>();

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

  public Map<String, RecipientContact> getRecipients() {
    return recipients;
  }

  public void setRecipients(Map<String, RecipientContact> recipients) {
    this.recipients = recipients != null ? new LinkedHashMap<>(recipients) : new LinkedHashMap<>();
  }

  public static class RecipientContact {
    private String email;
    private String pushToken;

    public String getEmail() {
      return email;
    }

    public void setEmail(String email) {
      this.email = email;
    }

    public String getPushToken() {
      return pushToken;
    }

    public void setPushToken(String pushToken) {
      this.pushToken = pushToken;
    }
  }
}
