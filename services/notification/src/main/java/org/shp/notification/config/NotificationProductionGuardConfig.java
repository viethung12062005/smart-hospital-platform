package org.shp.notification.config;

import java.net.URI;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.shp.notification.app.NotificationChannel;
import org.shp.notification.app.OtpChannel;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;

/**
 * Startup validation for production safety:
 *
 * <ul>
 *   <li>Fake notification and OTP channels are refused outside {@code local} and {@code test}
 *       profiles; every enabled channel must have a real adapter.
 *   <li>When reminder dispatch is enabled outside {@code local} and {@code test} profiles, {@code
 *       shp.notification.reminders.manage-base-url} must be a valid non-local HTTPS URL.
 * </ul>
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties({
  NotificationChannelSettings.class,
  ReminderDispatchProperties.class
})
public class NotificationProductionGuardConfig {

  public static boolean isLocalOrTestProfile(Environment env) {
    return env != null && env.acceptsProfiles(Profiles.of("local | test"));
  }

  @Bean
  InitializingBean notificationStartupGuard(
      Environment env,
      NotificationChannelSettings channelSettings,
      ReminderDispatchProperties dispatchProperties,
      ObjectProvider<NotificationChannel> notificationChannels,
      ObjectProvider<OtpChannel> otpChannels) {
    return () -> {
      boolean localOrTest = isLocalOrTestProfile(env);
      validateManageBaseUrl(dispatchProperties, localOrTest);
      if (localOrTest) {
        return;
      }

      Map<String, NotificationChannel> notifByName =
          notificationChannels
              .orderedStream()
              .collect(
                  Collectors.toMap(
                      NotificationChannel::channelName, Function.identity(), (a, b) -> a));

      List<String> enabledDeliveryChannels =
          java.util.stream.Stream.concat(
                  channelSettings.enabledReminderChannels().stream(),
                  channelSettings.enabledDpoChannels().stream())
              .distinct()
              .toList();

      for (String ch : enabledDeliveryChannels) {
        NotificationChannel adapter = notifByName.get(ch);
        if (adapter == null || adapter.simulated()) {
          throw new IllegalStateException(
              "Enabled notification channel '"
                  + ch
                  + "' requires a real adapter outside local/test profiles (set"
                  + " shp.notification.channel."
                  + ch
                  + ".mode=real)");
        }
      }

      Map<String, OtpChannel> otpByName =
          otpChannels
              .orderedStream()
              .collect(Collectors.toMap(OtpChannel::name, Function.identity(), (a, b) -> a));

      for (String ch : channelSettings.enabledOtpChannels()) {
        OtpChannel adapter = otpByName.get(ch);
        if (adapter == null || adapter.simulated()) {
          throw new IllegalStateException(
              "Enabled OTP channel '"
                  + ch
                  + "' requires a real adapter outside local/test profiles (set shp.otp."
                  + ch
                  + ".mode=real)");
        }
      }
    };
  }

  public static void validateManageBaseUrl(
      ReminderDispatchProperties properties, boolean localOrTest) {
    if (properties == null || !properties.getDispatch().isEnabled()) {
      return;
    }
    String raw = properties.getManageBaseUrl();
    if (raw == null || raw.isBlank()) {
      throw new IllegalStateException(
          "shp.notification.reminders.manage-base-url must be configured when dispatch is enabled");
    }
    URI uri;
    try {
      uri = URI.create(raw.strip());
    } catch (IllegalArgumentException e) {
      throw new IllegalStateException(
          "shp.notification.reminders.manage-base-url must be a valid URI", e);
    }
    String scheme = uri.getScheme();
    String host = uri.getHost();
    if (!"https".equalsIgnoreCase(scheme)
        || host == null
        || host.isBlank()
        || uri.getUserInfo() != null
        || uri.getQuery() != null
        || uri.getFragment() != null) {
      throw new IllegalStateException(
          "shp.notification.reminders.manage-base-url must be an absolute HTTPS URL without"
              + " query, fragment or userinfo");
    }
    if (!localOrTest && isLocalPlaceholderHost(host)) {
      throw new IllegalStateException(
          "shp.notification.reminders.manage-base-url must not point to a local placeholder host"
              + " outside local/test profiles");
    }
  }

  private static boolean isLocalPlaceholderHost(String host) {
    String lower = host.toLowerCase(Locale.ROOT);
    return "localhost".equals(lower)
        || "127.0.0.1".equals(lower)
        || "::1".equals(lower)
        || lower.endsWith(".local")
        || lower.endsWith(".localhost")
        || lower.endsWith(".invalid")
        || lower.endsWith(".test");
  }
}
