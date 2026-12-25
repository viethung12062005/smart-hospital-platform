package org.shp.identity.keycloak.otp;

import java.util.EnumSet;
import java.util.Locale;
import java.util.Set;
import org.keycloak.Config;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.KeycloakSessionFactory;

/**
 * Puts channel enablement and rate limiting in front of every provider. Options: {@code
 * enabled-channels} (default {@code email}), {@code max-per-destination}, {@code max-per-ip},
 * {@code window-seconds}.
 */
public abstract class AbstractOtpProviderFactory implements OtpProviderFactory {
  private OtpRateLimiter.Limits limits = OtpRateLimiter.Limits.DEFAULT;
  private Set<Channel> enabledChannels = EnumSet.of(Channel.EMAIL);

  @Override
  public void init(Config.Scope config) {
    OtpRateLimiter.Limits d = OtpRateLimiter.Limits.DEFAULT;
    limits =
        new OtpRateLimiter.Limits(
            config.getInt("maxPerDestination", d.perDestination()),
            config.getInt("maxPerIp", d.perIp()),
            config.getLong("windowSeconds", d.windowSeconds()));
    enabledChannels = parseEnabledChannels(config.get("enabledChannels", "email"));
  }

  static Set<Channel> parseEnabledChannels(String raw) {
    EnumSet<Channel> out = EnumSet.noneOf(Channel.class);
    if (raw != null && !raw.isBlank()) {
      for (String part : raw.split(",")) {
        String name = part.strip().toLowerCase(Locale.ROOT);
        if ("email".equals(name)) {
          out.add(Channel.EMAIL);
        } else if ("phone".equals(name) || "sms".equals(name) || "zalo".equals(name)) {
          out.add(Channel.PHONE);
        }
      }
    }
    if (out.isEmpty()) {
      out.add(Channel.EMAIL);
    }
    return Set.copyOf(out);
  }

  @Override
  public OtpProvider create(KeycloakSession session) {
    var connection = session.getContext().getConnection();
    String clientIp = connection == null ? null : connection.getRemoteAddr();
    OtpRateLimiter limiter =
        new OtpRateLimiter(limits, (key, ttl) -> session.singleUseObjects().putIfAbsent(key, ttl));
    OtpProvider delegate = delegate(clientIp);
    Set<Channel> allowed = enabledChannels;
    return new OtpProvider() {
      @Override
      public boolean supports(Channel channel) {
        return channel != null && allowed.contains(channel);
      }

      @Override
      public OtpChallenge send(OtpRequest request) {
        if (request == null || !supports(request.channel())) {
          throw new OtpChannelUnsupportedException(
              "OTP channel is not enabled: "
                  + (request == null || request.channel() == null
                      ? "unknown"
                      : request.channel().wire()));
        }
        limiter.acquire(request.destination(), clientIp);
        return delegate.send(request);
      }

      @Override
      public OtpVerification verify(String challengeId, String code) {
        return delegate.verify(challengeId, code);
      }
    };
  }

  protected abstract OtpProvider delegate(String clientIp);

  @Override
  public void postInit(KeycloakSessionFactory factory) {}

  @Override
  public void close() {}
}
