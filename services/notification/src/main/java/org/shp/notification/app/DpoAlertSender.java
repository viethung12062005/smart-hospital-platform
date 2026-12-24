package org.shp.notification.app;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.shp.notification.config.NotificationChannelSettings;
import org.shp.notification.config.NotificationProductionGuardConfig;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Service;

/**
 * Sends a break-glass alert through one explicitly selected channel. Email and push are independent
 * deliveries, never fallback channels of each other.
 */
@Service
public class DpoAlertSender {

  public static final String EMAIL = "email";
  public static final String PUSH = "push";

  private static final Set<String> SUPPORTED = Set.of(EMAIL, PUSH);

  private static final String SUBJECT = "Smart Hospital - Break-glass alert";

  private static final String CONTENT =
      "Emergency access has been activated. "
          + "Please sign in to the audit portal "
          + "to review the event.";

  private final Map<String, NotificationChannel> channels;
  private final NotificationChannelSettings channelSettings;
  private final boolean allowSimulatedChannels;

  public DpoAlertSender(List<NotificationChannel> adapters) {
    this(adapters, new NotificationChannelSettings(List.of(EMAIL, PUSH)), true);
  }

  @Autowired
  public DpoAlertSender(
      ObjectProvider<NotificationChannel> adapters,
      NotificationChannelSettings channelSettings,
      Environment environment) {
    this(
        adapters.orderedStream().toList(),
        channelSettings,
        NotificationProductionGuardConfig.isLocalOrTestProfile(environment));
  }

  public DpoAlertSender(
      List<NotificationChannel> adapters,
      NotificationChannelSettings channelSettings,
      boolean allowSimulatedChannels) {
    this.channelSettings =
        channelSettings == null ? NotificationChannelSettings.emailOnly() : channelSettings;
    this.allowSimulatedChannels = allowSimulatedChannels;
    Map<String, NotificationChannel> registered = new HashMap<>();

    for (NotificationChannel adapter : adapters) {
      String name = adapter.channelName();

      if (!SUPPORTED.contains(name)) {
        continue;
      }

      if (registered.putIfAbsent(name, adapter) != null) {
        throw new IllegalArgumentException("Duplicate DPO alert channel: " + name);
      }
    }

    this.channels = Map.copyOf(registered);
  }

  /**
   * Prepares a single delivery without contacting the notification provider.
   *
   * <p>The caller must obtain the recipient from an authorized DPO contact source.
   */
  public NotificationChannel.Preparation prepare(String channel, String recipient) {

    if (channel == null || !SUPPORTED.contains(channel)) {
      throw new IllegalArgumentException("Unsupported DPO alert channel");
    }

    if (!channelSettings.isEnabled(channel)) {
      return NotificationChannel.Preparation.failed("channel-disabled");
    }

    NotificationChannel adapter = channels.get(channel);

    if (adapter == null) {
      return NotificationChannel.Preparation.failed("channel-unavailable");
    }

    if (adapter.simulated() && !allowSimulatedChannels) {
      return NotificationChannel.Preparation.failed("channel-disabled");
    }

    if (recipient == null || recipient.isBlank()) {
      return NotificationChannel.Preparation.failed("recipient-unavailable");
    }

    try {
      var prepared = adapter.prepare(new NotificationMessage(recipient, SUBJECT, CONTENT));

      return prepared != null ? prepared : NotificationChannel.Preparation.failed("provider-error");

    } catch (RuntimeException e) {
      // Provider exceptions may contain sensitive data.
      return NotificationChannel.Preparation.failed("provider-error");
    }
  }

  /** Executes a prepared transmission. Unknown provider outcomes remain explicitly unknown. */
  public NotificationResult transmit(NotificationChannel.Preparation prepared) {

    try {
      NotificationResult result = prepared.complete();

      return result != null ? result : NotificationResult.failure("provider-error");

    } catch (RuntimeException e) {
      return NotificationResult.failure("provider-error");
    }
  }
}
