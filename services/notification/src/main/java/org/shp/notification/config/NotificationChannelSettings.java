package org.shp.notification.config;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import org.shp.notification.domain.NotificationPreferences;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Single source of truth for which outbound channels are enabled across reminders, DPO alerts,
 * notification preferences and one-time codes ({@code shp.notification.enabled-channels}, default
 * {@code email}).
 */
@ConfigurationProperties(prefix = "shp.notification")
public class NotificationChannelSettings {

  public static final String EMAIL = "email";
  public static final String PUSH = "push";
  public static final String SMS = "sms";
  public static final String ZALO = "zalo";

  private static final Set<String> KNOWN_CHANNELS = Set.of(EMAIL, PUSH, SMS, ZALO);
  private static final Set<String> REMINDER_CHANNELS = Set.of(PUSH, EMAIL, SMS);
  private static final Set<String> DPO_CHANNELS = Set.of(EMAIL, PUSH);
  private static final Set<String> OTP_CHANNELS = Set.of(ZALO, SMS, EMAIL);

  private List<String> enabledChannels = List.of(EMAIL);

  public NotificationChannelSettings() {}

  public NotificationChannelSettings(List<String> enabledChannels) {
    this.enabledChannels = normalizeChannels(enabledChannels);
  }

  public static NotificationChannelSettings emailOnly() {
    return new NotificationChannelSettings(List.of(EMAIL));
  }

  public List<String> getEnabledChannels() {
    return enabledChannels;
  }

  public void setEnabledChannels(List<String> raw) {
    this.enabledChannels = normalizeChannels(raw);
  }

  private static List<String> normalizeChannels(List<String> raw) {
    if (raw == null || raw.isEmpty()) {
      throw new IllegalArgumentException(
          "shp.notification.enabled-channels must contain at least one channel");
    }
    Set<String> normalized = new LinkedHashSet<>();
    for (String entry : raw) {
      if (entry == null || entry.isBlank()) {
        continue;
      }
      for (String part : entry.split(",")) {
        String name = part.strip().toLowerCase(Locale.ROOT);
        if (name.isEmpty()) {
          continue;
        }
        if (!KNOWN_CHANNELS.contains(name)) {
          throw new IllegalArgumentException(
              "Unknown channel in shp.notification.enabled-channels: " + name);
        }
        normalized.add(name);
      }
    }
    if (normalized.isEmpty()) {
      throw new IllegalArgumentException(
          "shp.notification.enabled-channels must contain at least one channel");
    }
    return List.copyOf(normalized);
  }

  public boolean isEnabled(String channel) {
    return channel != null && enabledChannels.contains(channel.toLowerCase(Locale.ROOT));
  }

  public List<String> enabledReminderChannels() {
    return enabledChannels.stream().filter(REMINDER_CHANNELS::contains).toList();
  }

  public List<String> enabledDpoChannels() {
    return enabledChannels.stream().filter(DPO_CHANNELS::contains).toList();
  }

  public List<String> enabledOtpChannels() {
    return enabledChannels.stream().filter(OTP_CHANNELS::contains).toList();
  }

  public boolean isOtpHintEnabled(String channelHint) {
    if (EMAIL.equals(channelHint)) {
      return isEnabled(EMAIL);
    }
    if ("phone".equals(channelHint)) {
      return isEnabled(ZALO) || isEnabled(SMS);
    }
    return false;
  }

  /**
   * Resolves effective reminder channel priority without mutating stored preferences. Saved
   * preferences naming only disabled channels resolve to an empty list (no unconsented fallback to
   * {@code email}), so the reminder ends as {@code not-deliverable}. Without saved preferences, the
   * enabled reminder channels stay the default.
   */
  public List<String> resolveReminderPriority(Optional<NotificationPreferences> savedPreferences) {
    List<String> enabled = enabledReminderChannels();
    if (enabled.isEmpty()) {
      return List.of();
    }
    if (savedPreferences == null || savedPreferences.isEmpty()) {
      return enabled;
    }
    List<String> filtered = new ArrayList<>();
    for (String ch : savedPreferences.get().channels()) {
      if (enabled.contains(ch)) {
        filtered.add(ch);
      }
    }
    return List.copyOf(filtered);
  }
}
