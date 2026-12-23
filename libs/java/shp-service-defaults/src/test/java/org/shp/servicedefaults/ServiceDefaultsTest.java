package org.shp.servicedefaults;

import static org.assertj.core.api.Assertions.assertThat;

import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.api.trace.TraceFlags;
import io.opentelemetry.api.trace.TraceState;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.json.JsonParserFactory;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.core.env.Environment;

@ExtendWith(OutputCaptureExtension.class)
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {"spring.application.name=demo", "GIT_SHA=abc123"})
class ServiceDefaultsTest {

  @SpringBootApplication
  static class App {}

  @Autowired Environment env;

  private HttpResponse<String> get(String path) throws Exception {
    var uri = URI.create("http://localhost:" + env.getProperty("local.server.port") + path);
    try (var client = HttpClient.newHttpClient()) {
      return client.send(HttpRequest.newBuilder(uri).build(), HttpResponse.BodyHandlers.ofString());
    }
  }

  @Test
  void logsOneMaskedJsonRecord(CapturedOutput output) {
    SpanContext context =
        SpanContext.create(
            "4bf92f3577b34da6a3ce929d0e0e4736",
            "00f067aa0ba902b7",
            TraceFlags.getSampled(),
            TraceState.getDefault());
    var scope = Span.wrap(context).makeCurrent();
    try {
      LoggerFactory.getLogger("test.json")
          .error(
              "structured probe email synthetic@example.com",
              new IllegalStateException("exception email synthetic@example.com"));
    } finally {
      scope.close();
    }
    String line =
        output
            .getAll()
            .lines()
            .filter(l -> l.contains("structured probe"))
            .findFirst()
            .orElseThrow();
    var json = JsonParserFactory.getJsonParser().parseMap(line);
    assertThat(json)
        .containsKeys(
            "timestamp",
            "level",
            "service",
            "logger",
            "message",
            "traceId",
            "spanId",
            "stackTrace");
    assertThat(json.get("traceId")).isEqualTo(context.getTraceId());
    assertThat(json.get("trace_id")).isEqualTo(context.getTraceId());
    assertThat(json.get("spanId")).isEqualTo(context.getSpanId());
    assertThat(json.get("service")).isEqualTo("demo");
    assertThat(json.get("logger")).isEqualTo("test.json");
    assertThat(line)
        .contains("[REDACTED]", "IllegalStateException")
        .doesNotContain("synthetic@example.com");
    assertThat(output.getAll()).doesNotContain("exception email synthetic@example.com");
  }

  @Test
  void liveAndReadyProbesAreUpAtChartPaths() throws Exception {
    for (String path : new String[] {"/health/live", "/health/ready", "/health"}) {
      var r = get(path);
      assertThat(r.statusCode()).as(path).isEqualTo(200);
      assertThat(r.body()).contains("UP");
    }
  }

  @Test
  void infoReportsNameVersionAndGitSha() throws Exception {
    var r = get("/info");
    assertThat(r.statusCode()).isEqualTo(200);
    assertThat(r.body())
        .contains("\"name\":\"demo\"")
        .contains("\"gitSha\":\"abc123\"")
        .contains("\"version\":\"dev\"");
  }

  @Test
  void prometheusMetricsAreExposed() throws Exception {
    var r = get("/prometheus");
    assertThat(r.statusCode()).isEqualTo(200);
    assertThat(r.body()).contains("jvm_memory_used_bytes");
  }

  @Test
  void httpServerRequestsExportsSloHistogramBuckets() throws Exception {
    assertThat(get("/info").statusCode()).isEqualTo(200);
    var r = get("/prometheus");
    assertThat(r.statusCode()).isEqualTo(200);
    assertThat(r.body())
        .contains("http_server_requests_seconds_bucket{")
        .contains("le=\"0.1\"")
        .contains("le=\"0.3\"")
        .contains("le=\"0.5\"")
        .contains("le=\"0.8\"")
        .contains("le=\"1.0\"")
        .contains("le=\"2.0\"")
        .contains("le=\"5.0\"");

    var lePattern = Pattern.compile("le=\"([^\"]+)\"");
    Map<String, Set<String>> bucketsBySeries = new HashMap<>();
    for (String line : r.body().lines().toList()) {
      if (!line.startsWith("http_server_requests_seconds_bucket{")) {
        continue;
      }
      var matcher = lePattern.matcher(line);
      assertThat(matcher.find()).as("le label in %s", line).isTrue();
      String le = matcher.group(1);
      String series = line.substring(0, line.indexOf('}') + 1).replaceAll("le=\"[^\"]+\"", "");
      bucketsBySeries.computeIfAbsent(series, k -> new HashSet<>()).add(le);
    }
    assertThat(bucketsBySeries).isNotEmpty();
    assertThat(bucketsBySeries.values())
        .allSatisfy(buckets -> assertThat(buckets).hasSizeLessThanOrEqualTo(10));
  }

  @Test
  void healthDoesNotLeakDetails() throws Exception {
    assertThat(get("/health").body()).doesNotContain("diskSpace");
  }

  @Test
  void otlpExportIsOffUnlessClusterEnablesIt() {
    assertThat(env.getProperty("management.tracing.export.otlp.enabled")).isEqualTo("false");
    assertThat(env.getProperty("management.tracing.sampling.probability")).isEqualTo("1.0");
  }
}
