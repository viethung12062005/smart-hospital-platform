package org.shp.identity.keycloak.otp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.lang.reflect.Proxy;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.keycloak.Config;
import org.keycloak.common.ClientConnection;
import org.keycloak.models.KeycloakContext;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.SingleUseObjectProvider;

class AbstractOtpProviderFactoryTest {

  private static final class StubFactory extends AbstractOtpProviderFactory {
    final List<OtpRequest> sent = new ArrayList<>();

    @Override
    protected OtpProvider delegate(String clientIp) {
      return new OtpProvider() {
        @Override
        public OtpChallenge send(OtpRequest request) {
          sent.add(request);
          return new OtpChallenge("ch-1", Instant.parse("2026-12-22T00:05:00Z"));
        }

        @Override
        public OtpVerification verify(String challengeId, String code) {
          return OtpVerification.VALID;
        }
      };
    }

    @Override
    public String getId() {
      return "stub";
    }
  }

  private static Config.Scope scope(Map<String, String> values) {
    return (Config.Scope)
        Proxy.newProxyInstance(
            Config.Scope.class.getClassLoader(),
            new Class<?>[] {Config.Scope.class},
            (proxy, method, args) -> {
              String name = method.getName();
              String key = args != null && args.length > 0 ? String.valueOf(args[0]) : null;
              if ("get".equals(name)) {
                String val = values.get(key);
                if (val != null) {
                  return val;
                }
                return args.length > 1 ? args[1] : null;
              }
              if ("getInt".equals(name)) {
                String val = values.get(key);
                return val != null ? Integer.valueOf(val) : args[1];
              }
              if ("getLong".equals(name)) {
                String val = values.get(key);
                return val != null ? Long.valueOf(val) : args[1];
              }
              return null;
            });
  }

  private static KeycloakSession session() {
    Map<String, Boolean> singleUse = new HashMap<>();
    SingleUseObjectProvider singleUseProvider =
        (SingleUseObjectProvider)
            Proxy.newProxyInstance(
                SingleUseObjectProvider.class.getClassLoader(),
                new Class<?>[] {SingleUseObjectProvider.class},
                (proxy, method, args) -> {
                  if ("putIfAbsent".equals(method.getName())) {
                    return singleUse.putIfAbsent((String) args[0], Boolean.TRUE) == null;
                  }
                  return null;
                });
    ClientConnection conn =
        (ClientConnection)
            Proxy.newProxyInstance(
                ClientConnection.class.getClassLoader(),
                new Class<?>[] {ClientConnection.class},
                (proxy, method, args) ->
                    "getRemoteAddr".equals(method.getName()) ? "127.0.0.1" : null);
    KeycloakContext ctx =
        (KeycloakContext)
            Proxy.newProxyInstance(
                KeycloakContext.class.getClassLoader(),
                new Class<?>[] {KeycloakContext.class},
                (proxy, method, args) -> "getConnection".equals(method.getName()) ? conn : null);
    return (KeycloakSession)
        Proxy.newProxyInstance(
            KeycloakSession.class.getClassLoader(),
            new Class<?>[] {KeycloakSession.class},
            (proxy, method, args) -> {
              if ("getContext".equals(method.getName())) {
                return ctx;
              }
              if ("singleUseObjects".equals(method.getName())) {
                return singleUseProvider;
              }
              return null;
            });
  }

  @Test
  void defaultsToEmailOnlyRefusesPhoneAndAllowsEmail() {
    var factory = new StubFactory();
    factory.init(scope(Map.of()));
    OtpProvider provider = factory.create(session());

    assertThat(provider.supports(Channel.EMAIL)).isTrue();
    assertThat(provider.supports(Channel.PHONE)).isFalse();
    assertThat(provider.supports(null)).isFalse();

    assertThatThrownBy(() ->
            provider.send(new OtpRequest(OtpPurpose.REGISTER, Channel.PHONE, "+84901234567", "vi")))
        .isInstanceOf(OtpChannelUnsupportedException.class);
    assertThat(factory.sent).isEmpty();

    var sent =
        provider.send(
            new OtpRequest(OtpPurpose.REGISTER, Channel.EMAIL, "patient@example.test", "en"));
    assertThat(sent.challengeId()).isEqualTo("ch-1");
    assertThat(provider.verify("ch-1", "123456")).isEqualTo(OtpVerification.VALID);
    assertThat(factory.sent).hasSize(1);
    factory.postInit(null);
    factory.close();
  }

  @Test
  void parsesEnabledChannelsConfig() {
    assertThat(AbstractOtpProviderFactory.parseEnabledChannels("email"))
        .containsExactly(Channel.EMAIL);
    assertThat(AbstractOtpProviderFactory.parseEnabledChannels("")).containsExactly(Channel.EMAIL);
    assertThat(AbstractOtpProviderFactory.parseEnabledChannels(null))
        .containsExactly(Channel.EMAIL);
    assertThat(AbstractOtpProviderFactory.parseEnabledChannels("email,sms"))
        .containsExactlyInAnyOrder(Channel.EMAIL, Channel.PHONE);
    assertThat(AbstractOtpProviderFactory.parseEnabledChannels("zalo"))
        .containsExactly(Channel.PHONE);
  }
}
