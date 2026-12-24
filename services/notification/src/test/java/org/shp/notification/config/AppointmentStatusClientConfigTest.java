package org.shp.notification.config;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.shp.notification.app.AppointmentStatusClient;
import org.shp.security.ServiceTokenProvider;
import org.shp.web.auth.ServiceTokenInterceptor;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;

/** The wired appointment client must ask for a scheduling token, not the shared clinical one. */
class AppointmentStatusClientConfigTest {

  @Test
  void wiredClientSendsASchedulingTokenEvenWhenTheClinicalInterceptorBeanExists() throws Exception {
    AtomicReference<String> authorization = new AtomicReference<>();
    HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/",
        exchange -> {
          authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
          byte[] body =
              "{\"status\":\"booked\",\"start\":\"2026-12-24T08:00:00Z\"}"
                  .getBytes(StandardCharsets.UTF_8);
          exchange.getResponseHeaders().add("Content-Type", "application/fhir+json");
          exchange.sendResponseHeaders(200, body.length);
          exchange.getResponseBody().write(body);
          exchange.close();
        });
    server.start();
    ServiceTokenProvider tokens =
        new ServiceTokenProvider() {
          @Override
          public String token(String target) {
            return "synthetic-token-for-" + target;
          }

          @Override
          public void invalidate(String target) {}
        };
    try (var context = new AnnotationConfigApplicationContext()) {
      context
          .getEnvironment()
          .getPropertySources()
          .addFirst(
              new MapPropertySource(
                  "test",
                  Map.of(
                      "shp.scheduling.url", "http://127.0.0.1:" + server.getAddress().getPort())));
      context.registerBean(ServiceTokenProvider.class, () -> tokens);
      context.registerBean(
          ServiceTokenInterceptor.class, () -> new ServiceTokenInterceptor(tokens, "clinical"));
      context.register(AppointmentStatusClientConfig.class);
      context.refresh();

      var status = context.getBean(AppointmentStatusClient.class).findStatus(UUID.randomUUID());

      assertThat(status).isPresent();
      assertThat(status.get().isOpen()).isTrue();
      assertThat(authorization.get()).isEqualTo("Bearer synthetic-token-for-scheduling");
    } finally {
      server.stop(0);
    }
  }
}
