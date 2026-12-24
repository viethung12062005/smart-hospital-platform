package org.shp.notification.config;

import static org.assertj.core.api.Assertions.assertThat;

import com.google.auth.oauth2.GoogleCredentials;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.KeyPairGenerator;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.shp.notification.app.NotificationChannel;
import org.shp.notification.app.NotificationMessage;
import org.shp.notification.app.NotificationResult;
import org.shp.notification.infra.FakeNotificationChannel;
import org.shp.notification.infra.FcmPushChannel;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import tools.jackson.databind.json.JsonMapper;

class NotificationChannelConfigTest {

  private final ApplicationContextRunner runner =
      new ApplicationContextRunner().withUserConfiguration(NotificationChannelConfig.class);

  @Test
  void defaultsToFakeAdaptersForEveryChannel() {
    runner
        .withPropertyValues("spring.profiles.active=test")
        .run(context -> {
          List<String> names =
              context.getBeansOfType(NotificationChannel.class).values().stream()
                  .map(NotificationChannel::channelName)
                  .sorted()
                  .toList();
          assertThat(names).containsExactly("email", "push", "sms");
          assertThat(context.getBeansOfType(NotificationChannel.class).values())
              .allMatch(FakeNotificationChannel.class::isInstance);
        });
  }

  @Test
  void omitsFakeAdaptersOutsideLocalAndTestProfiles() {
    runner
        .withPropertyValues("spring.profiles.active=prod")
        .run(context -> assertThat(context.getBeansOfType(NotificationChannel.class)).isEmpty());
  }

  @Test
  void realPushModeWithoutCredentialsFailsStartup() {
    runner
        .withPropertyValues("shp.notification.channel.push.mode=real")
        .run(context -> assertThat(context).hasFailed());
  }

  @Test
  void realPushModeWithASyntheticServiceAccountUsesFcm() throws Exception {
    String json = serviceAccount("https://oauth2.invalid/token", "synthetic-project");

    runner
        .withPropertyValues(
            "shp.notification.channel.push.mode=real",
            "shp.notification.channel.push.credentials-json=" + json)
        .run(context ->
            assertThat(context.getBeansOfType(NotificationChannel.class).values())
                .anyMatch(FcmPushChannel.class::isInstance));
  }

  @Test
  void realPushModeWithoutAProjectIdFailsStartup() throws Exception {
    String json = serviceAccount("https://oauth2.invalid/token", null);

    runner
        .withPropertyValues(
            "shp.notification.channel.push.mode=real",
            "shp.notification.channel.push.credentials-json=" + json)
        .run(context ->
            assertThat(context)
                .getFailure()
                .rootCause()
                .hasMessageContaining("service account JSON with project_id"));
  }

  @ParameterizedTest
  @CsvSource({"200, true, 1", "400, false, 0"})
  void theServiceAccountTokenIsFetchedBeforeTheSend(int tokenStatus, boolean sent, int sends)
      throws Exception {
    AtomicInteger tokenRequests = new AtomicInteger();
    List<String> authorizations = new CopyOnWriteArrayList<>();
    HttpServer stub =
        HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    stub.createContext(
        "/token",
        exchange -> {
          tokenRequests.incrementAndGet();
          respond(
              exchange,
              tokenStatus,
              tokenStatus == 200
                  ? "{\"access_token\":\"synthetic-access-token\",\"expires_in\":3600,"
                      + "\"token_type\":\"Bearer\"}"
                  : "{\"error\":\"invalid_grant\"}");
        });
    stub.createContext(
        "/v1/",
        exchange -> {
          authorizations.add(exchange.getRequestHeaders().getFirst("Authorization"));
          respond(exchange, 200, "{\"name\":\"projects/synthetic-project/messages/1\"}");
        });
    stub.start();
    try {
      URI base =
          URI.create(
              "http://"
                  + InetAddress.getLoopbackAddress().getHostAddress()
                  + ":"
                  + stub.getAddress().getPort());
      GoogleCredentials credentials =
          GoogleCredentials.fromStream(
              new ByteArrayInputStream(
                  serviceAccount(base + "/token", "synthetic-project")
                      .getBytes(StandardCharsets.UTF_8)));
      FcmPushChannel channel =
          new FcmPushChannel(
              base, "synthetic-project", NotificationChannelConfig.accessTokens(credentials));

      NotificationResult result =
          channel.send(new NotificationMessage("synthetic-token", "s", "c"));

      assertThat(result.successful()).isEqualTo(sent);
      assertThat(result.outcomeUnknown()).isFalse();
      assertThat(tokenRequests).hasPositiveValue();
      assertThat(authorizations).hasSize(sends).allMatch("Bearer synthetic-access-token"::equals);
    } finally {
      stub.stop(0);
    }
  }

  private static void respond(HttpExchange exchange, int status, String body) throws IOException {
    exchange.getRequestBody().readAllBytes();
    byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
    exchange.getResponseHeaders().add("Content-Type", "application/json");
    exchange.sendResponseHeaders(status, bytes.length);
    exchange.getResponseBody().write(bytes);
    exchange.close();
  }

  /** Service account JSON with a key generated for this test run only. */
  private static String serviceAccount(String tokenUri, String projectId) throws Exception {
    KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
    generator.initialize(2048);
    String key =
        Base64.getEncoder().encodeToString(generator.generateKeyPair().getPrivate().getEncoded());
    Map<String, String> account = new LinkedHashMap<>();
    account.put("type", "service_account");
    if (projectId != null) {
      account.put("project_id", projectId);
    }
    account.put("private_key_id", "synthetic-key");
    account.put(
        "private_key",
        "-----BEGIN " + "PRIVATE KEY-----\n" + key + "\n-----END " + "PRIVATE KEY-----\n");
    account.put("client_email", "synthetic@synthetic-project.invalid");
    account.put("client_id", "synthetic-client");
    account.put("token_uri", tokenUri);
    return JsonMapper.builder().build().writeValueAsString(account);
  }
}
