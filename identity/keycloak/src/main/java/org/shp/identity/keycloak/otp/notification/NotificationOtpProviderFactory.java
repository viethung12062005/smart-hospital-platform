package org.shp.identity.keycloak.otp.notification;

import java.time.Duration;
import org.keycloak.Config;
import org.shp.identity.keycloak.otp.AbstractOtpProviderFactory;
import org.shp.identity.keycloak.otp.OtpChallenge;
import org.shp.identity.keycloak.otp.OtpProvider;
import org.shp.identity.keycloak.otp.OtpRequest;
import org.shp.identity.keycloak.otp.OtpUnavailableException;
import org.shp.identity.keycloak.otp.OtpVerification;

/**
 * The default {@code shp-otp} provider. Options ({@code KC_SPI_SHP_OTP_NOTIFICATION_*}): {@code
 * base-url}, {@code token-url}, {@code client-id} (default {@code svc-keycloak}), {@code
 * client-secret}, {@code connect-timeout-ms}, {@code send-timeout-ms}, {@code verify-timeout-ms}.
 * Without base URL, token URL and secret every call reports the service as unavailable.
 */
public class NotificationOtpProviderFactory extends AbstractOtpProviderFactory {
  public static final String ID = "notification";

  private NotificationClient client;

  @Override
  public void init(Config.Scope config) {
    super.init(config);
    NotificationClient.Settings settings =
        new NotificationClient.Settings(
            config.get("baseUrl"),
            config.get("tokenUrl"),
            config.get("clientId", "svc-keycloak"),
            config.get("clientSecret"),
            Duration.ofMillis(config.getLong("connectTimeoutMs", 2_000L)),
            // Zalo then SMS may take up to 30 s inside notification (AC-RG.3).
            Duration.ofMillis(config.getLong("sendTimeoutMs", 32_000L)),
            Duration.ofMillis(config.getLong("verifyTimeoutMs", 5_000L)));
    client = settings.complete() ? new NotificationClient(settings) : null;
  }

  @Override
  protected OtpProvider delegate(String clientIp) {
    return new OtpProvider() {
      @Override
      public OtpChallenge send(OtpRequest request) {
        return configured().send(request, clientIp);
      }

      @Override
      public OtpVerification verify(String challengeId, String code) {
        return configured().verify(challengeId, code);
      }
    };
  }

  private NotificationClient configured() {
    if (client == null) {
      throw new OtpUnavailableException("the notification OTP provider is not configured", null);
    }
    return client;
  }

  @Override
  public String getId() {
    return ID;
  }

  @Override
  public int order() {
    return 100;
  }
}
