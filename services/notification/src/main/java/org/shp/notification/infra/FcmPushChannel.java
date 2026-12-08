package org.shp.notification.infra;

import java.io.IOException;
import java.net.ConnectException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.shp.notification.app.NotificationChannel;
import org.shp.notification.app.NotificationMessage;
import org.shp.notification.app.NotificationResult;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Push channel backed by the FCM HTTP v1 {@code messages:send} method. One {@link #send} makes at
 * most one request: nothing is retried and no redirect is followed, so the caller's bound on
 * possibly accepted sends also holds for provider requests (ADR-0020). The recipient of the message
 * is the device token. Neither the token nor the content is ever logged.
 *
 * <p>Classification (04-db-notification-ml §1.3): an explicit rejection and a failure before the
 * request is sent are definite; everything else has an unknown outcome.
 */
public class FcmPushChannel implements NotificationChannel {

  /** OAuth scope of the access token used for {@code messages:send}. */
  public static final String SCOPE = "https://www.googleapis.com/auth/firebase.messaging";

  public static final URI ENDPOINT = URI.create("https://fcm.googleapis.com");

  static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(5);
  static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(10);

  /** Statuses with which FCM refuses a request without delivering the message. */
  private static final Set<Integer> REJECTION_STATUSES = Set.of(400, 401, 403, 404, 429);

  private static final Set<String> AMBIGUOUS_CODES =
      Set.of("INTERNAL", "UNAVAILABLE", "UNKNOWN", "DEADLINE_EXCEEDED");

  private static final Set<String> BAD_TOKEN_CODES = Set.of("UNREGISTERED", "INVALID_ARGUMENT");

  private static final String FCM_ERROR_TYPE =
      "type.googleapis.com/google.firebase.fcm.v1.FcmError";

  private static final JsonMapper JSON = JsonMapper.builder().build();

  /** Supplies a valid OAuth access token, refreshing it when needed. */
  @FunctionalInterface
  public interface AccessTokenSource {
    String accessToken() throws IOException;
  }

  private final HttpClient http;
  private final URI sendUri;
  private final AccessTokenSource tokens;
  private final Duration requestTimeout;

  public FcmPushChannel(URI endpoint, String projectId, AccessTokenSource tokens) {
    this(endpoint, projectId, tokens, CONNECT_TIMEOUT, REQUEST_TIMEOUT);
  }

  FcmPushChannel(
      URI endpoint,
      String projectId,
      AccessTokenSource tokens,
      Duration connectTimeout,
      Duration requestTimeout) {
    Objects.requireNonNull(endpoint, "FCM endpoint is required");
    if (projectId == null || projectId.isBlank()) {
      throw new IllegalArgumentException("FCM project id is required");
    }
    this.sendUri = endpoint.resolve("/v1/projects/" + projectId + "/messages:send");
    this.tokens = Objects.requireNonNull(tokens, "FCM access token source is required");
    this.requestTimeout = Objects.requireNonNull(requestTimeout, "FCM request timeout is required");
    // HTTP/1.1 and no authenticator: the JDK client then never replays a POST.
    this.http =
        HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .followRedirects(HttpClient.Redirect.NEVER)
            .connectTimeout(connectTimeout)
            .build();
  }

  @Override
  public String channelName() {
    return "push";
  }

  @Override
  public NotificationResult send(NotificationMessage message) {
    return prepare(message).complete();
  }

  /** Obtains or refreshes the access token and builds the request; FCM is not called. */
  @Override
  public Preparation prepare(NotificationMessage message) {
    Objects.requireNonNull(message, "Notification message is required");
    try {
      HttpRequest request = request(message, tokens.accessToken());
      return Preparation.ready(() -> transmit(request));
    } catch (IOException | RuntimeException e) {
      // Nothing was sent to FCM. The exception is not logged: it may quote credentials.
      return Preparation.failed("provider-error");
    }
  }

  private NotificationResult transmit(HttpRequest request) {
    CompletableFuture<HttpResponse<String>> exchange = null;
    try {
      exchange = http.sendAsync(request, HttpResponse.BodyHandlers.ofString());
      // The request timeout of the client ends at the response headers; this also bounds the body.
      return classify(exchange.get(requestTimeout.toMillis(), TimeUnit.MILLISECONDS));
    } catch (ExecutionException e) {
      return transportFailure(e.getCause());
    } catch (TimeoutException e) {
      exchange.cancel(true);
      return NotificationResult.failure("provider-error");
    } catch (InterruptedException e) {
      exchange.cancel(true);
      Thread.currentThread().interrupt();
      return NotificationResult.failure("provider-error");
    } catch (RuntimeException e) {
      return NotificationResult.failure("provider-error");
    }
  }

  private HttpRequest request(NotificationMessage message, String accessToken) {
    if (accessToken == null || accessToken.isBlank()) {
      throw new IllegalStateException("No FCM access token");
    }
    Map<String, String> notification = new LinkedHashMap<>();
    if (message.subject() != null) {
      notification.put("title", message.subject());
    }
    notification.put("body", message.content());
    Map<String, Object> body =
        Map.of("message", Map.of("token", message.recipient(), "notification", notification));
    return HttpRequest.newBuilder(sendUri)
        .timeout(requestTimeout)
        .header("Authorization", "Bearer " + accessToken)
        .header("Content-Type", "application/json; charset=UTF-8")
        // Asks for the detailed FcmError code in error responses.
        .header("X-GOOG-API-FORMAT-VERSION", "2")
        .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)))
        .build();
  }

  /** Only a failure to connect proves that the request was not sent. */
  static NotificationResult transportFailure(Throwable cause) {
    return cause instanceof ConnectException || cause instanceof HttpConnectTimeoutException
        ? NotificationResult.definiteFailure("provider-error")
        : NotificationResult.failure("provider-error");
  }

  private static NotificationResult classify(HttpResponse<String> response) {
    int status = response.statusCode();
    JsonNode body;
    try {
      body = JSON.readTree(response.body());
    } catch (JacksonException e) {
      return NotificationResult.failure("provider-error");
    }
    if (status == 200) {
      String name = body.path("name").asString("");
      return name.isBlank()
          ? NotificationResult.failure("provider-error")
          : NotificationResult.success(name);
    }
    JsonNode error = body.path("error");
    String canonical = error.path("status").asString("");
    String fcmCode = fcmErrorCode(error);
    if (!REJECTION_STATUSES.contains(status)
        || (canonical.isEmpty() && fcmCode.isEmpty())
        || AMBIGUOUS_CODES.contains(canonical)
        || AMBIGUOUS_CODES.contains(fcmCode)) {
      return NotificationResult.failure("provider-error");
    }
    return NotificationResult.definiteFailure(
        BAD_TOKEN_CODES.contains(fcmCode) ? "invalid-recipient" : "provider-error");
  }

  private static String fcmErrorCode(JsonNode error) {
    for (JsonNode detail : error.path("details")) {
      if (FCM_ERROR_TYPE.equals(detail.path("@type").asString(""))) {
        return detail.path("errorCode").asString("");
      }
    }
    return "";
  }
}
