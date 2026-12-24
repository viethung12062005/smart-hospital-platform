package org.shp.notification.infra;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.shp.notification.app.AppointmentStatusClient;
import org.shp.web.errors.ShpException;
import org.springframework.web.client.RestClient;

/** Unit tests for {@link HttpAppointmentStatusClient} against S18 internal appointment route. */
class HttpAppointmentStatusClientTest {

  private static HttpServer server;
  private static final AtomicInteger STATUS_CODE = new AtomicInteger(200);
  private static final AtomicReference<String> BODY = new AtomicReference<>("");
  private static HttpAppointmentStatusClient client;

  @BeforeAll
  static void startServer() throws Exception {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/internal/v1/appointments/",
        exchange -> {
          byte[] bytes = BODY.get().getBytes(StandardCharsets.UTF_8);
          exchange.getResponseHeaders().add("Content-Type", "application/fhir+json");
          exchange.sendResponseHeaders(STATUS_CODE.get(), bytes.length);
          try (var out = exchange.getResponseBody()) {
            out.write(bytes);
          }
        });
    server.start();
    client =
        new HttpAppointmentStatusClient(
            RestClient.builder()
                .baseUrl("http://127.0.0.1:" + server.getAddress().getPort())
                .build());
  }

  @AfterAll
  static void stopServer() {
    if (server != null) {
      server.stop(0);
    }
  }

  @Test
  void parsesBookedAppointmentStatusAndStartInstant() {
    STATUS_CODE.set(200);
    BODY.set(
        """
        {"resourceType":"Appointment","id":"123","status":"booked","start":"2026-12-25T09:00:00+07:00"}
        """);

    Optional<AppointmentStatusClient.AppointmentStatus> result =
        client.findStatus(UUID.randomUUID());

    assertThat(result).isPresent();
    assertThat(result.get().status()).isEqualTo("booked");
    assertThat(result.get().isOpen()).isTrue();
    assertThat(result.get().start()).isEqualTo(Instant.parse("2026-12-25T02:00:00Z"));
  }

  @Test
  void returnsEmptyOn404() {
    STATUS_CODE.set(404);
    BODY.set("{\"code\":\"not-found\"}");

    assertThat(client.findStatus(UUID.randomUUID())).isEmpty();
  }

  @Test
  void throwsDependencyUnavailableOn503() {
    STATUS_CODE.set(503);
    BODY.set("{\"code\":\"service-unavailable\"}");

    assertThatThrownBy(() -> client.findStatus(UUID.randomUUID()))
        .isInstanceOf(ShpException.class)
        .extracting(e -> ((ShpException) e).info().code())
        .isEqualTo("dependency-unavailable");
  }
}
