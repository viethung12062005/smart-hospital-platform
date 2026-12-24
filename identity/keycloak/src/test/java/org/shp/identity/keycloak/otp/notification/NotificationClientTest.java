package org.shp.identity.keycloak.otp.notification;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.shp.identity.keycloak.otp.Channel;
import org.shp.identity.keycloak.otp.Masking;
import org.shp.identity.keycloak.otp.OtpChannelUnsupportedException;
import org.shp.identity.keycloak.otp.OtpPurpose;
import org.shp.identity.keycloak.otp.OtpRateLimitedException;
import org.shp.identity.keycloak.otp.OtpRequest;
import org.shp.identity.keycloak.otp.OtpUnavailableException;
import org.shp.identity.keycloak.otp.OtpVerification;

class NotificationClientTest {
  private static final OtpRequest REQUEST =
      new OtpRequest(OtpPurpose.REGISTER, Channel.PHONE, "+84901234567", "vi");

  private final List<String> requests = new ArrayList<>();
  private HttpServer server;
  private volatile int status = 200;
  private volatile String body = "";
  private volatile long delayMs;

  @BeforeEach
  void start() throws IOException {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.setExecutor(Executors.newCachedThreadPool());
    server.createContext(
        "/",
        ex -> {
          String path = ex.getRequestURI().getPath();
          String in = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
          requests.add(path + " " + ex.getRequestHeaders().getFirst("Authorization") + " " + in);
          boolean token = path.equals("/token");
          if (!token) {
            try {
              Thread.sleep(delayMs);
            } catch (InterruptedException e) {
              Thread.currentThread().interrupt();
            }
          }
          byte[] out =
              (token ? "{\"access_token\":\"t1\",\"expires_in\":300}" : body)
                  .getBytes(StandardCharsets.UTF_8);
          ex.sendResponseHeaders(token ? 200 : status, out.length == 0 ? -1 : out.length);
          ex.getResponseBody().write(out);
          ex.close();
        });
    server.start();
  }

  @AfterEach
  void stop() {
    server.stop(0);
  }

  private NotificationClient client() {
    String base = "http://127.0.0.1:" + server.getAddress().getPort();
    var second = Duration.ofSeconds(1);
    return new NotificationClient(
        new NotificationClient.Settings(
            base, base + "/token", "svc-keycloak", "test-only", second, second, second));
  }

  @Test
  void sendsWithAClientCredentialsTokenThatIsReused() {
    body = "{\"challengeId\":\"c1\",\"expiresAt\":\"2026-01-01T00:05:00Z\"}";
    var client = client();
    assertThat(client.send(REQUEST, "10.0.0.1").challengeId()).isEqualTo("c1");
    client.send(REQUEST, null);
    assertThat(requests).hasSize(3);
    assertThat(requests.get(0)).contains("grant_type=client_credentials", "call-notification");
    assertThat(requests.get(1))
        .contains("Bearer t1", "\"channelHint\":\"phone\"", "\"clientIp\":\"10.0.0.1\"");
  }

  @Test
  void mapsVerifyAnswers() {
    var client = client();
    body = "{\"ok\":true}";
    assertThat(client.verify("c1", "123456")).isEqualTo(OtpVerification.VALID);
    status = 422;
    body = "{\"code\":\"otp-invalid\"}";
    assertThat(client.verify("c1", "123456")).isEqualTo(OtpVerification.INVALID);
    status = 429;
    body = "{\"code\":\"otp-locked\"}";
    assertThat(client.verify("c1", "123456")).isEqualTo(OtpVerification.LOCKED);
    body = "{\"code\":\"otp-rate-limited\"}";
    assertThatThrownBy(() -> client.verify("c1", "123456"))
        .isInstanceOf(OtpRateLimitedException.class);
  }

  @Test
  void mapsLimitsServerErrorsAndTimeoutsWithoutLeakingTheNumber() {
    var client = client();
    status = 400;
    body =
        "{\"code\":\"validation-failed\",\"detail\":\"Phone verification codes are not enabled\"}";
    assertThatThrownBy(() -> client.send(REQUEST, null))
        .isInstanceOf(OtpChannelUnsupportedException.class)
        .hasMessageNotContaining("901234567");
    status = 429;
    assertThatThrownBy(() -> client.send(REQUEST, null))
        .isInstanceOf(OtpRateLimitedException.class)
        .hasMessageNotContaining("901234567");
    status = 503;
    body = "+84901234567 123456";
    assertThatThrownBy(() -> client.send(REQUEST, null))
        .isInstanceOf(OtpUnavailableException.class)
        .hasMessageNotContaining("901234567");
    assertThatThrownBy(() -> client.verify("c1", "123456"))
        .isInstanceOf(OtpUnavailableException.class)
        .hasMessageNotContaining("123456");
    delayMs = 2_000;
    assertThatThrownBy(() -> client.send(REQUEST, null))
        .isInstanceOf(OtpUnavailableException.class);
  }

  @Test
  void masksNumbersAndAddresses() {
    assertThat(Masking.mask("+84901234567")).isEqualTo("***67");
    assertThat(Masking.mask("lan@example.test")).isEqualTo("l***@example.test");
    assertThat(Masking.mask(null)).isEqualTo("***");
  }
}
