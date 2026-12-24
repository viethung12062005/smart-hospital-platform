package org.shp.identity.keycloak.otp.notification;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import org.jboss.logging.Logger;
import org.keycloak.util.JsonSerialization;
import org.shp.identity.keycloak.otp.Masking;
import org.shp.identity.keycloak.otp.OtpChallenge;
import org.shp.identity.keycloak.otp.OtpChannelUnsupportedException;
import org.shp.identity.keycloak.otp.OtpRateLimitedException;
import org.shp.identity.keycloak.otp.OtpRequest;
import org.shp.identity.keycloak.otp.OtpUnavailableException;
import org.shp.identity.keycloak.otp.OtpVerification;

/**
 * N8 and N9 of the notification service with a client-credentials token. Request and response
 * bodies hold numbers and codes, so none of them is logged or put into an exception message.
 */
final class NotificationClient {
  private static final Logger LOG = Logger.getLogger(NotificationClient.class);

  record Settings(
      String baseUrl,
      String tokenUrl,
      String clientId,
      String clientSecret,
      Duration connectTimeout,
      Duration sendTimeout,
      Duration verifyTimeout) {
    boolean complete() {
      return baseUrl != null && tokenUrl != null && clientSecret != null;
    }

    @Override
    public String toString() {
      return "Settings[baseUrl=" + baseUrl + ", clientId=" + clientId + "]";
    }
  }

  private record Token(String value, Instant refreshAt) {}

  private final Settings settings;
  private final HttpClient http;
  private volatile Token token;

  NotificationClient(Settings settings) {
    this.settings = settings;
    this.http =
        HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(settings.connectTimeout())
            .build();
  }

  OtpChallenge send(OtpRequest request, String clientIp) {
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("purpose", request.purpose().wire());
    body.put("channelHint", request.channel().wire());
    body.put("destination", request.destination());
    body.put("locale", request.locale());
    if (clientIp != null) {
      body.put("context", Map.of("clientIp", clientIp));
    }
    HttpResponse<String> res = call("/internal/v1/otp/send", body, settings.sendTimeout());
    if (res.statusCode() == 200) {
      JsonNode json = parse(res.body());
      return new OtpChallenge(
          json.path("challengeId").asText(), Instant.parse(json.path("expiresAt").asText()));
    }
    LOG.warnf(
        "notification refused to send a code to %s: status %d",
        Masking.mask(request.destination()), res.statusCode());
    if (res.statusCode() == 400) {
      throw new OtpChannelUnsupportedException("notification refused disabled OTP channel (400)");
    }
    if (res.statusCode() == 429) {
      throw new OtpRateLimitedException("notification limit reached");
    }
    throw new OtpUnavailableException("notification returned " + res.statusCode(), null);
  }

  OtpVerification verify(String challengeId, String code) {
    HttpResponse<String> res =
        call(
            "/internal/v1/otp/verify",
            Map.of("challengeId", challengeId, "code", code),
            settings.verifyTimeout());
    int status = res.statusCode();
    if (status == 200) {
      return parse(res.body()).path("ok").asBoolean()
          ? OtpVerification.VALID
          : OtpVerification.INVALID;
    }
    String error = status == 422 || status == 429 ? parse(res.body()).path("code").asText() : "";
    if (status == 429) {
      if ("otp-locked".equals(error)) {
        return OtpVerification.LOCKED;
      }
      throw new OtpRateLimitedException("notification limit reached");
    }
    if ("otp-invalid".equals(error)) {
      return OtpVerification.INVALID;
    }
    throw new OtpUnavailableException("notification returned " + status, null);
  }

  private HttpResponse<String> call(String path, Object body, Duration timeout) {
    HttpResponse<String> res = post(path, body, timeout);
    if (res.statusCode() == 401) {
      token = null; // expired or rotated early: fetch a new one and try once more
      res = post(path, body, timeout);
    }
    return res;
  }

  private HttpResponse<String> post(String path, Object body, Duration timeout) {
    try {
      return exchange(
          HttpRequest.newBuilder(URI.create(settings.baseUrl() + path))
              .timeout(timeout)
              .header("Authorization", "Bearer " + accessToken())
              .header("Content-Type", "application/json")
              .POST(
                  HttpRequest.BodyPublishers.ofString(JsonSerialization.writeValueAsString(body))));
    } catch (IOException e) {
      throw new OtpUnavailableException("notification is unreachable", e);
    }
  }

  private String accessToken() {
    Token current = token;
    if (current != null && Instant.now().isBefore(current.refreshAt())) {
      return current.value();
    }
    String form =
        "grant_type=client_credentials&scope=call-notification&client_id="
            + encode(settings.clientId())
            + "&client_secret="
            + encode(settings.clientSecret());
    try {
      HttpResponse<String> res =
          exchange(
              HttpRequest.newBuilder(URI.create(settings.tokenUrl()))
                  .timeout(settings.verifyTimeout())
                  .header("Content-Type", "application/x-www-form-urlencoded")
                  .POST(HttpRequest.BodyPublishers.ofString(form)));
      if (res.statusCode() != 200) {
        throw new OtpUnavailableException("token endpoint returned " + res.statusCode(), null);
      }
      JsonNode json = parse(res.body());
      Token fresh =
          new Token(
              json.path("access_token").asText(),
              Instant.now().plusSeconds(Math.max(0, json.path("expires_in").asLong() - 30)));
      token = fresh;
      return fresh.value();
    } catch (IOException e) {
      throw new OtpUnavailableException("token endpoint is unreachable", e);
    }
  }

  private HttpResponse<String> exchange(HttpRequest.Builder request) throws IOException {
    try {
      return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new OtpUnavailableException("interrupted while calling notification", e);
    }
  }

  private static JsonNode parse(String body) {
    try {
      return JsonSerialization.mapper.readTree(body);
    } catch (IOException e) {
      // The parser message can quote the body, so it is not kept as the cause.
      throw new OtpUnavailableException("unreadable response", null);
    }
  }

  private static String encode(String value) {
    return URLEncoder.encode(value, StandardCharsets.UTF_8);
  }
}
