package org.shp.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpServer;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SpanExporter;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.core.env.Environment;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.ReactiveJwtDecoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import reactor.core.publisher.Mono;

/**
 * NFR-O1: every request keeps its server and client spans in one trace; the Spring Security filter
 * chain adds no spans of its own.
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {
      "shp.auth.authority=https://idp.test/realms/shp",
      "shp.auth.audience=shp-api",
      "shp.gateway.rate-limit.enabled=false",
      "management.tracing.export.enabled=true"
    })
class GatewayTraceSpansTest {

  static final List<SpanData> SPANS = new CopyOnWriteArrayList<>();
  static final List<String> TRACEPARENTS = new CopyOnWriteArrayList<>();
  static final HttpServer UPSTREAM;

  static {
    try {
      UPSTREAM = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
      UPSTREAM.createContext(
          "/",
          ex -> {
            TRACEPARENTS.add(ex.getRequestHeaders().getFirst("traceparent"));
            byte[] b = "{}".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, b.length);
            ex.getResponseBody().write(b);
            ex.close();
          });
      UPSTREAM.start();
    } catch (java.io.IOException e) {
      throw new IllegalStateException(e);
    }
  }

  @BeforeEach
  void clearCaptured() {
    SPANS.clear();
    TRACEPARENTS.clear();
  }

  @AfterAll
  static void stop() {
    UPSTREAM.stop(0);
  }

  @DynamicPropertySource
  static void props(DynamicPropertyRegistry r) {
    r.add("SHP_UPSTREAM_SCHEDULING", () -> "http://127.0.0.1:" + UPSTREAM.getAddress().getPort());
  }

  @TestConfiguration
  static class Beans {
    @Bean
    @Primary
    ReactiveJwtDecoder testDecoder() {
      return token ->
          Mono.just(
              Jwt.withTokenValue(token)
                  .header("alg", "none")
                  .subject("u1")
                  .expiresAt(Instant.now().plusSeconds(60))
                  .build());
    }

    @Bean
    SpanExporter capture() {
      return new SpanExporter() {
        @Override
        public CompletableResultCode export(Collection<SpanData> spans) {
          SPANS.addAll(spans);
          return CompletableResultCode.ofSuccess();
        }

        @Override
        public CompletableResultCode flush() {
          return CompletableResultCode.ofSuccess();
        }

        @Override
        public CompletableResultCode shutdown() {
          return CompletableResultCode.ofSuccess();
        }
      };
    }
  }

  @Autowired Environment env;
  @Autowired SdkTracerProvider tracers;

  @Test
  void proxiedRequestHasOneServerAndOneClientSpan() throws Exception {
    var request =
        HttpRequest.newBuilder(
                URI.create(
                    "http://localhost:" + env.getProperty("local.server.port") + "/fhir/Slot"))
            .header("Authorization", "Bearer t")
            .build();
    var response = HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString());
    assertThat(response.statusCode()).isEqualTo(200);

    // The server observation stops after the response is written.
    for (int i = 0; i < 50 && SPANS.stream().noneMatch(s -> s.getKind() == SpanKind.SERVER); i++) {
      Thread.sleep(100);
      tracers.forceFlush().join(1, TimeUnit.SECONDS);
    }

    assertThat(SPANS)
        .extracting(SpanData::getKind)
        .containsExactlyInAnyOrder(SpanKind.SERVER, SpanKind.CLIENT);
    String traceId = SPANS.get(0).getTraceId();
    assertThat(SPANS).allMatch(s -> s.getTraceId().equals(traceId));
    assertThat(TRACEPARENTS).singleElement().asString().contains(traceId);
  }
}
