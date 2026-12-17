package org.shp.identity.keycloak.otp;

import org.keycloak.Config;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.KeycloakSessionFactory;

/**
 * Puts the rate limit in front of every provider. Options: {@code max-per-destination}, {@code
 * max-per-ip}, {@code window-seconds}.
 */
public abstract class AbstractOtpProviderFactory implements OtpProviderFactory {
  private OtpRateLimiter.Limits limits = OtpRateLimiter.Limits.DEFAULT;

  @Override
  public void init(Config.Scope config) {
    OtpRateLimiter.Limits d = OtpRateLimiter.Limits.DEFAULT;
    limits =
        new OtpRateLimiter.Limits(
            config.getInt("maxPerDestination", d.perDestination()),
            config.getInt("maxPerIp", d.perIp()),
            config.getLong("windowSeconds", d.windowSeconds()));
  }

  @Override
  public OtpProvider create(KeycloakSession session) {
    var connection = session.getContext().getConnection();
    String clientIp = connection == null ? null : connection.getRemoteAddr();
    OtpRateLimiter limiter =
        new OtpRateLimiter(limits, (key, ttl) -> session.singleUseObjects().putIfAbsent(key, ttl));
    OtpProvider delegate = delegate(clientIp);
    return new OtpProvider() {
      @Override
      public OtpChallenge send(OtpRequest request) {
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
