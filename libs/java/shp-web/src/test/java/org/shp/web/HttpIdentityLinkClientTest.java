package org.shp.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.shp.authz.LinkedProfile;
import org.shp.web.auth.HttpIdentityLinkClient;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.client.ClientHttpRequestInterceptor;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

class HttpIdentityLinkClientTest {
  @Test
  void dropsProfilesWithNullOrMissingRelationshipOrScope() {
    var body =
        """
        {"fhirUser":"Patient/p1","disabled":false,"linkedProfiles":[
          {"patientId":"p2","relationship":null,"scope":"full"},
          {"patientId":"p3","scope":"full"},
          {"patientId":"p4","relationship":"proxy","scope":null},
          {"patientId":"p5","relationship":"proxy"},
          {"patientId":"p6","relationship":"guardian","scope":"full"}
        ]}
        """;
    var builder = RestClient.builder().baseUrl("http://clinical");
    MockRestServiceServer.bindTo(builder)
        .build()
        .expect(requestTo("http://clinical/internal/v1/identity/s"))
        .andRespond(withStatus(HttpStatus.OK).contentType(MediaType.APPLICATION_JSON).body(body));

    assertThat(new HttpIdentityLinkClient(builder.build()).find("s").orElseThrow().linkedProfiles())
        .containsExactly(new LinkedProfile("p6", "guardian", "full", null));
  }

  /** A cold identity cache must not queue behind a small connection pool. */
  @Test
  void concurrentLookupsDoNotQueueBehindASmallConnectionPool() throws Exception {
    assertThat(Class.forName("org.apache.hc.client5.http.classic.HttpClient")).isNotNull();
    int callers = 20;
    var arrived = new CountDownLatch(callers);
    var inFlight = new AtomicInteger();
    var peakInFlight = new AtomicInteger();
    var server =
        server(exchange -> {
          int current = inFlight.incrementAndGet();
          peakInFlight.accumulateAndGet(current, Math::max);
          try {
            arrived.countDown();
            boolean allArrived = await(arrived, 2);
            boolean authed =
                "Bearer svc-token".equals(exchange.getRequestHeaders().getFirst("Authorization"));
            respond(
                exchange,
                allArrived && authed ? 200 : 500,
                "{\"fhirUser\":\"Patient/p1\",\"disabled\":false}");
          } finally {
            inFlight.decrementAndGet();
          }
        });
    try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
      ClientHttpRequestInterceptor attachToken =
          (req, body, exec) -> {
            req.getHeaders().setBearerAuth("svc-token");
            return exec.execute(req, body);
          };
      var client = HttpIdentityLinkClient.create(url(server), attachToken);
      var lookups =
          IntStream.range(0, callers)
              .mapToObj(i -> pool.submit(() -> client.find("s" + i)))
              .toList();
      for (var lookup : lookups) {
        assertThat(lookup.get()).isPresent();
      }
      assertThat(peakInFlight.get()).isEqualTo(callers);
    } finally {
      server.stop(0);
    }
  }

  @Test
  void stalledClinicalFailsTheLookupAfterTheReadTimeout() throws Exception {
    var release = new CountDownLatch(1);
    var server =
        server(exchange -> {
          await(release, 10);
          exchange.close();
        });
    try {
      var client = HttpIdentityLinkClient.create(url(server), passThrough());
      long start = System.nanoTime();
      assertThatThrownBy(() -> client.find("s")).isInstanceOf(RuntimeException.class);
      assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(5));
    } finally {
      release.countDown();
      server.stop(0);
    }
  }

  private static HttpServer server(HttpHandler handler) throws IOException {
    var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 50);
    server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
    server.createContext("/", handler);
    server.start();
    return server;
  }

  private static String url(HttpServer server) {
    return "http://127.0.0.1:" + server.getAddress().getPort();
  }

  private static ClientHttpRequestInterceptor passThrough() {
    return (request, body, execution) -> execution.execute(request, body);
  }

  private static boolean await(CountDownLatch latch, int seconds) {
    try {
      return latch.await(seconds, TimeUnit.SECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return false;
    }
  }

  private static void respond(HttpExchange exchange, int status, String body) throws IOException {
    byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
    exchange.getResponseHeaders().add("Content-Type", "application/json");
    exchange.sendResponseHeaders(status, bytes.length);
    exchange.getResponseBody().write(bytes);
    exchange.close();
  }
}
