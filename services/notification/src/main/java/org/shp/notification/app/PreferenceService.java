package org.shp.notification.app;

import java.time.Clock;
import java.util.List;
import org.shp.notification.config.NotificationChannelSettings;
import org.shp.notification.domain.NotificationPreferences;
import org.shp.notification.infra.MongoPreferenceStore;
import org.shp.web.errors.ShpException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/** View and change a patient's notification preferences (N3, N4, N10). */
@Service
public class PreferenceService {
  private final MongoPreferenceStore store;
  private final Clock clock;
  private final NotificationChannelSettings channelSettings;

  public PreferenceService(MongoPreferenceStore store, Clock clock) {
    this(store, clock, NotificationChannelSettings.emailOnly());
  }

  @Autowired
  public PreferenceService(
      MongoPreferenceStore store, Clock clock, NotificationChannelSettings channelSettings) {
    this.store = store;
    this.clock = clock;
    this.channelSettings =
        channelSettings == null ? NotificationChannelSettings.emailOnly() : channelSettings;
  }

  public List<String> enabledChannels() {
    return channelSettings.enabledReminderChannels();
  }

  public MongoPreferenceStore.Stored get(String patientId) {
    return store.find(patientId).orElseThrow(() -> new ShpException("not-found"));
  }

  /**
   * Returns the new version; a stale {@code expectedVersion} gives 412 {@code version-conflict}.
   */
  public MongoPreferenceStore.Stored change(
      String patientId,
      long expectedVersion,
      List<String> channels,
      String locale,
      String quietStart,
      String quietEnd) {
    NotificationPreferences preferences;
    try {
      preferences = new NotificationPreferences(channels, locale, quietStart, quietEnd);
    } catch (IllegalArgumentException e) {
      // The domain messages never echo submitted values.
      throw new ShpException("validation-failed", e.getMessage());
    }
    List<String> enabled = channelSettings.enabledReminderChannels();
    if (preferences.channels().stream().anyMatch(ch -> !enabled.contains(ch))) {
      throw new ShpException(
          "validation-failed", "Only currently enabled notification channels are allowed");
    }
    long version =
        store
            .save(patientId, preferences, expectedVersion, clock.instant())
            .orElseThrow(() -> new ShpException("version-conflict"));
    return new MongoPreferenceStore.Stored(preferences, version);
  }
}
