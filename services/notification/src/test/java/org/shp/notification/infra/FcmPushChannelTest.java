package org.shp.notification.infra;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpServer;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.ConnectException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.shp.notification.app.NotificationMessage;
import org.shp.notification.app.NotificationResult;
import tools.jackson.databind.json.JsonMapper;

/** HTTP transport level tests of the FCM adapter against a local stub server. */
class FcmPushChannelTest {

  /** The request deadline of the tests in which the stub never completes its answer. */
  private static final Duration STALL_TIMEOUT = Duration.ofSeconds(2);

  private static final NotificationMessage MESSAGE =
      new NotificationMessage("synthetic-token", "Reminder", "Visit \"tomorrow\"");

  private record Received(
      String method, String path, String authorization, String contentType, String body) {}

  private final List<Received> requests = new CopyOnWriteArrayList<>();
  private final CountDownLatch release = new CountDownLatch(1);
  private final ExecutorService executor = Executors.newCachedThreadPool();
  private HttpServer server;
  private volatile int status = 200;
  private volatile String response = "{\"name\":\"projects/synthetic-project/messages/1\"}";
  private volatile boolean stallBeforeHeaders;
  private volatile boolean stallBody;
  private volatile Duration answerDelay = Duration.ZERO;

  @BeforeEach
  void startStub() throws IOException {
    server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    server.setExecutor(executor);
    server.createContext(
        "/",
        exchange -> {
          requests.add(
              new Received(
                  exchange.getRequestMethod(),
                  exchange.getRequestURI().getPath(),
                  exchange.getRequestHeaders().getFirst("Authorization"),
                  exchange.getRequestHeaders().getFirst("Content-Type"),
                  new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)));
          pause(answerDelay);
          if (stallBeforeHeaders) {
            await();
          }
          byte[] bytes = response.getBytes(StandardCharsets.UTF_8);
          exchange.getResponseHeaders().add("Retry-After", "0");
          exchange.getResponseHeaders().add("Location", "/redirected");
          exchange.getResponseHeaders().add("WWW-Authenticate", "Bearer");
          exchange.sendResponseHeaders(status, stallBody ? bytes.length + 1 : bytes.length);
          try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
            out.flush();
            if (stallBody) {
              await();
            }
          }
        });
    server.start();
  }

  @AfterEach
  void stopStub() {
    release.countDown();
    server.stop(0);
    executor.shutdownNow();
  }

  @Test
  void sendsOneAuthorizedMessagesSendRequest() {
    NotificationResult result = channel().send(MESSAGE);

    assertThat(result.successful()).isTrue();
    assertThat(result.providerMessageId()).isEqualTo("projects/synthetic-project/messages/1");
    assertThat(requests).hasSize(1);
    Received sent = requests.get(0);
    assertThat(sent.method()).isEqualTo("POST");
    assertThat(sent.path()).isEqualTo("/v1/projects/synthetic-project/messages:send");
    assertThat(sent.authorization()).isEqualTo("Bearer synthetic-access-token");
    assertThat(sent.contentType()).isEqualTo("application/json; charset=UTF-8");
    JsonMapper json = JsonMapper.builder().build();
    assertThat(json.readTree(sent.body()))
        .isEqualTo(
            json.readTree(
                "{\"message\":{\"token\":\"synthetic-token\",\"notification\":"
                    + "{\"title\":\"Reminder\",\"body\":\"Visit \\\"tomorrow\\\"\"}}}"));
  }

  @Test
  void omitsAMissingTitle() {
    channel().send(new NotificationMessage("synthetic-token", null, "Body"));

    assertThat(requests).hasSize(1);
    assertThat(requests.get(0).body()).doesNotContain("title").contains("\"body\":\"Body\"");
  }

  @ParameterizedTest
  @CsvSource({
    "400, INVALID_ARGUMENT, INVALID_ARGUMENT, invalid-recipient",
    "404, NOT_FOUND, UNREGISTERED, invalid-recipient",
    "400, INVALID_ARGUMENT, '', provider-error",
    "401, UNAUTHENTICATED, '', provider-error",
    "401, UNAUTHENTICATED, THIRD_PARTY_AUTH_ERROR, provider-error",
    "403, PERMISSION_DENIED, SENDER_ID_MISMATCH, provider-error",
    "404, NOT_FOUND, '', provider-error",
    "429, RESOURCE_EXHAUSTED, QUOTA_EXCEEDED, provider-error"
  })
  void anExplicitRejectionIsDefinite(int code, String canonical, String fcmCode, String expected) {
    status = code;
    response = error(canonical, fcmCode);

    NotificationResult result = channel().send(MESSAGE);

    assertThat(result.successful()).isFalse();
    assertThat(result.outcomeUnknown()).isFalse();
    assertThat(result.errorCode()).isEqualTo(expected);
    assertThat(requests).hasSize(1);
  }

  /** A first request on a loaded build machine can take more than half a second. */
  @Test
  void aSlowExplicitRejectionIsStillDefinite() {
    answerDelay = Duration.ofMillis(700);
    status = 400;
    response = error("INVALID_ARGUMENT", "");

    assertDefiniteRetryable(channel().send(MESSAGE));
    assertThat(requests).hasSize(1);
  }

  @ParameterizedTest
  @CsvSource({
    "500, INTERNAL, INTERNAL",
    "502, UNKNOWN, ''",
    "503, UNAVAILABLE, UNAVAILABLE",
    "503, UNAVAILABLE, ''",
    "503, RESOURCE_EXHAUSTED, QUOTA_EXCEEDED",
    "504, DEADLINE_EXCEEDED, ''",
    "408, DEADLINE_EXCEEDED, ''",
    "400, INTERNAL, ''",
    "429, RESOURCE_EXHAUSTED, UNAVAILABLE",
    "409, ABORTED, ''"
  })
  void aServerOrAmbiguousErrorIsUnknownAndSentOnce(int code, String canonical, String fcmCode) {
    status = code;
    response = error(canonical, fcmCode);

    assertUnknown(channel().send(MESSAGE));
    assertThat(requests).hasSize(1);
  }

  @ParameterizedTest
  @ValueSource(ints = {200, 400, 401, 404, 429, 503})
  void anUnreadableResponseIsUnknownAndSentOnce(int code) {
    status = code;
    response = "<html>synthetic proxy page";

    assertUnknown(channel().send(MESSAGE));
    assertThat(requests).hasSize(1);
  }

  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      value = {"200|{}", "200|[]", "404|{}", "400|{\"error\":\"synthetic\"}"})
  void aResponseWithoutTheExpectedFieldsIsUnknown(int code, String body) {
    status = code;
    response = body;

    assertUnknown(channel().send(MESSAGE));
    assertThat(requests).hasSize(1);
  }

  @ParameterizedTest
  @ValueSource(ints = {301, 302, 303, 307, 308})
  void aRedirectIsNotFollowed(int code) {
    status = code;

    assertUnknown(channel().send(MESSAGE));
    assertThat(requests).hasSize(1);
  }

  @Test
  void aTimeoutBeforeTheResponseIsUnknownAndSentOnce() {
    stallBeforeHeaders = true;

    assertUnknown(stallingChannel().send(MESSAGE));
    assertThat(requests).hasSize(1);
  }

  @Test
  void aStalledResponseBodyIsUnknownAndSentOnce() {
    stallBody = true;

    assertUnknown(stallingChannel().send(MESSAGE));
    assertThat(requests).hasSize(1);
  }

  /** A kept-alive connection that dies after the second request must not be replayed. */
  @Test
  void aConnectionLostAfterSendingIsUnknownAndNotReplayed() throws Exception {
    AtomicInteger received = new AtomicInteger();
    try (ServerSocket socket = new ServerSocket(0, 10, InetAddress.getLoopbackAddress())) {
      executor.execute(() -> answerOnceThenDrop(socket, received));
      FcmPushChannel channel = channel(uri(socket.getLocalPort()), () -> "synthetic-access-token");

      assertThat(channel.send(MESSAGE).successful()).isTrue();
      assertUnknown(channel.send(MESSAGE));

      assertThat(received).hasValue(2);
    }
  }

  @Test
  void aRefusedConnectionIsDefinite() throws IOException {
    int port;
    try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
      port = socket.getLocalPort();
    }

    NotificationResult result = channel(uri(port), () -> "synthetic-access-token").send(MESSAGE);

    assertDefiniteRetryable(result);
  }

  @Test
  void onlyAFailureToConnectIsADefiniteTransportFailure() {
    assertDefiniteRetryable(FcmPushChannel.transportFailure(new ConnectException()));
    assertDefiniteRetryable(
        FcmPushChannel.transportFailure(new HttpConnectTimeoutException("synthetic")));
    assertUnknown(FcmPushChannel.transportFailure(new HttpTimeoutException("synthetic")));
    assertUnknown(FcmPushChannel.transportFailure(new IOException("synthetic")));
  }

  @Test
  void aTokenFetchFailureIsDefiniteAndSendsNothing() {
    NotificationResult result =
        channel(
                stubUri(),
                () -> {
                  throw new IOException("synthetic");
                })
            .send(MESSAGE);

    assertDefiniteRetryable(result);
    assertThat(requests).isEmpty();
  }

  private FcmPushChannel channel() {
    return channel(stubUri(), () -> "synthetic-access-token");
  }

  private FcmPushChannel stallingChannel() {
    return new FcmPushChannel(
        stubUri(),
        "synthetic-project",
        () -> "synthetic-access-token",
        STALL_TIMEOUT,
        STALL_TIMEOUT);
  }

  private static FcmPushChannel channel(URI endpoint, FcmPushChannel.AccessTokenSource tokens) {
    // The production deadlines: an answer that is merely slow must not turn into an unknown
    // outcome.
    return new FcmPushChannel(endpoint, "synthetic-project", tokens);
  }

  private URI stubUri() {
    return uri(server.getAddress().getPort());
  }

  private static URI uri(int port) {
    return URI.create("http://" + InetAddress.getLoopbackAddress().getHostAddress() + ":" + port);
  }

  private static void assertUnknown(NotificationResult result) {
    assertThat(result.successful()).isFalse();
    assertThat(result.outcomeUnknown()).isTrue();
    assertThat(result.errorCode()).isEqualTo("provider-error");
  }

  private static void assertDefiniteRetryable(NotificationResult result) {
    assertThat(result.successful()).isFalse();
    assertThat(result.outcomeUnknown()).isFalse();
    assertThat(result.errorCode()).isEqualTo("provider-error");
  }

  private static String error(String canonical, String fcmCode) {
    String details =
        fcmCode.isEmpty()
            ? ""
            : ",\"details\":[{\"@type\":\"type.googleapis.com/google.firebase.fcm.v1.FcmError\","
                + "\"errorCode\":\""
                + fcmCode
                + "\"}]";
    return "{\"error\":{\"status\":\"" + canonical + "\"" + details + "}}";
  }

  /** Waits for the delay, or until the test is over. */
  private void pause(Duration delay) {
    try {
      release.await(delay.toMillis(), TimeUnit.MILLISECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  private void await() {
    try {
      release.await(10, TimeUnit.SECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  /**
   * Answers the first request and closes the connection after reading the second; counts every
   * request on any connection.
   */
  private static void answerOnceThenDrop(ServerSocket socket, AtomicInteger received) {
    while (!socket.isClosed()) {
      try (Socket connection = socket.accept()) {
        BufferedReader in =
            new BufferedReader(
                new InputStreamReader(connection.getInputStream(), StandardCharsets.ISO_8859_1));
        while (readRequest(in)) {
          if (received.incrementAndGet() > 1) {
            break;
          }
          String body = "{\"name\":\"projects/synthetic-project/messages/1\"}";
          connection
              .getOutputStream()
              .write(
                  ("HTTP/1.1 200 OK\r\nContent-Length: " + body.length() + "\r\n\r\n" + body)
                      .getBytes(StandardCharsets.ISO_8859_1));
          connection.getOutputStream().flush();
        }
      } catch (IOException e) {
        return;
      }
    }
  }

  private static boolean readRequest(BufferedReader in) throws IOException {
    int length = 0;
    String line = in.readLine();
    if (line == null) {
      return false;
    }
    while (line != null && !line.isEmpty()) {
      if (line.regionMatches(true, 0, "Content-Length:", 0, 15)) {
        length = Integer.parseInt(line.substring(15).trim());
      }
      line = in.readLine();
    }
    for (int i = 0; i < length; i++) {
      if (in.read() < 0) {
        return false;
      }
    }
    return true;
  }
}
