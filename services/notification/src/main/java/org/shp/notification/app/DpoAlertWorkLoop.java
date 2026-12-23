package org.shp.notification.app;

import java.util.Optional;
import org.bson.Document;
import org.shp.notification.config.NotificationChannelSettings;
import org.shp.notification.infra.MongoDpoAlertQueue;
import org.shp.notification.infra.ReminderSlaMetrics;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

@Service
public class DpoAlertWorkLoop {

  private static final int MAX_BATCH_SIZE = 100;

  private final MongoDpoAlertQueue queue;
  private final DpoAlertSender sender;
  private final NotificationChannelSettings channelSettings;
  private final ReminderSlaMetrics slaMetrics;

  public DpoAlertWorkLoop(MongoDpoAlertQueue queue, DpoAlertSender sender) {
    this(queue, sender, NotificationChannelSettings.emailOnly(), null);
  }

  @Autowired
  public DpoAlertWorkLoop(
      MongoDpoAlertQueue queue,
      DpoAlertSender sender,
      NotificationChannelSettings channelSettings,
      ReminderSlaMetrics slaMetrics) {
    this.queue = queue;
    this.sender = sender;
    this.channelSettings =
        channelSettings == null ? NotificationChannelSettings.emailOnly() : channelSettings;
    this.slaMetrics = slaMetrics;
  }

  /**
   * Processes due deliveries independently.
   *
   * <p>A successful email delivery never marks the corresponding push delivery as sent.
   */
  public int runBatch(DpoContactResolver resolver) {

    int processed = 0;

    while (processed < MAX_BATCH_SIZE) {

      var next = queue.claimNext();

      if (next.isEmpty()) {
        break;
      }

      process(next.orElseThrow(), resolver);

      processed++;
    }

    return processed;
  }

  public boolean process(Document claimed, DpoContactResolver resolver) {

    String recipientRef = claimed.getString("recipientRef");

    String channel = claimed.getString("channel");

    if (!channelSettings.isEnabled(channel)) {
      boolean marked = queue.markNotDeliverable(claimed, "channel-disabled");
      if (marked && slaMetrics != null) {
        slaMetrics.recordUndeliverable("dpo-alert", "channel-disabled");
      }
      return marked;
    }

    Optional<String> recipient;

    try {
      recipient = resolver.resolve(recipientRef, channel);

    } catch (RuntimeException e) {

      // The contact lookup did not send anything.
      // Exception messages may contain private data.
      return queue.finish(claimed, NotificationResult.definiteFailure("contact-unavailable"));
    }

    if (recipient == null || recipient.isEmpty() || recipient.orElseThrow().isBlank()) {

      return queue.finish(claimed, NotificationResult.definiteFailure("recipient-unavailable"));
    }

    var prepared = sender.prepare(channel, recipient.orElseThrow());

    if (prepared.failure() != null) {

      // No provider transmission has taken place.
      return queue.finish(claimed, prepared.failure());
    }

    if (!queue.beginSend(claimed)) {

      // Claim expired or another worker owns it.
      // Do not contact the provider.
      return false;
    }

    NotificationResult result = sender.transmit(prepared);

    return queue.finish(claimed, result);
  }

  public long recoverStuckDeliveries() {
    return queue.recoverExpiredClaims();
  }
}
