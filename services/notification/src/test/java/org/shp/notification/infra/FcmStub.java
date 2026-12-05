package org.shp.notification.infra;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

/** Local FCM {@code messages:send} stub, so that tests run the real adapter over HTTP. */
final class FcmStub implements AutoCloseable {

  private final HttpServer server;
  private final AtomicInteger projects = new AtomicInteger();

  FcmStub() {
    try {
      server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    server.start();
  }

  /**
   * A push channel with its own stub project. Every request calls {@code provider}: a returned
   * message name is an acceptance, an exception is answered with HTTP 503 UNAVAILABLE.
   */
  FcmPushChannel channel(Supplier<String> provider) {
    return channel(() -> "synthetic-access-token", provider);
  }

  /** As {@link #channel(Supplier)}, with the given access token source. */
  FcmPushChannel channel(FcmPushChannel.AccessTokenSource tokens, Supplier<String> provider) {
    String project = "synthetic-project-" + projects.incrementAndGet();
    server.createContext(
        "/v1/projects/" + project + "/",
        exchange -> {
          exchange.getRequestBody().readAllBytes();
          int status = 200;
          String body;
          try {
            body = "{\"name\":\"" + provider.get() + "\"}";
          } catch (RuntimeException e) {
            status = 503;
            body = "{\"error\":{\"status\":\"UNAVAILABLE\"}}";
          }
          byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
          exchange.sendResponseHeaders(status, bytes.length);
          exchange.getResponseBody().write(bytes);
          exchange.close();
        });
    URI endpoint =
        URI.create(
            "http://"
                + InetAddress.getLoopbackAddress().getHostAddress()
                + ":"
                + server.getAddress().getPort());
    return new FcmPushChannel(endpoint, project, tokens);
  }

  @Override
  public void close() {
    server.stop(0);
  }
}
