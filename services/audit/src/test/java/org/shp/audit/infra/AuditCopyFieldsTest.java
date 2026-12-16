package org.shp.audit.infra;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.shp.audit.app.AuditQueryService;
import org.shp.audit.domain.AuditQuery;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Every field of the audit record (05 §1.1) survives the query copy and is returned by A1. */
class AuditCopyFieldsTest {

  private static final JsonMapper JSON = JsonMapper.builder().build();

  private static final String RECORD =
      """
      {"eventId":"00000000-0000-0000-0000-000000000001","occurredAt":"2026-11-18T10:15:00Z",
       "service":"clinical","action":"read","outcome":"success",
       "actor":{"subject":"synthetic-guardian","role":"patient","fhirUser":"Patient/synthetic-guardian"},
       "onBehalfOf":"Patient/synthetic-child","relationship":"guardian",
       "patientId":"0192f8a4-6c1e-7b2a-9f00-1a2b3c4d5e02","resource":"Patient",
       "purposeOfUse":"PATRQT","reason":"synthetic reason","traceId":"synthetic-trace",
       "client":{"ip":"10.1.2.x","userAgent":"synthetic-agent/1.0"}}
      """
          .replace("\n", "");

  private final AtomicReference<String> pushed = new AtomicReference<>();
  private HttpServer loki;
  private String url;

  @BeforeEach
  void start() throws IOException {
    loki = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    loki.createContext(
        "/loki/api/v1/push",
        exchange -> {
          pushed.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
          exchange.sendResponseHeaders(204, -1);
          exchange.close();
        });
    loki.createContext(
        "/loki/api/v1/query_range",
        exchange -> {
          JsonNode streams = JSON.readTree(pushed.get()).path("streams");
          byte[] body =
              ("{\"status\":\"success\",\"data\":{\"resultType\":\"streams\",\"result\":"
                      + streams
                      + "}}")
                  .getBytes(StandardCharsets.UTF_8);
          exchange.sendResponseHeaders(200, body.length);
          exchange.getResponseBody().write(body);
          exchange.close();
        });
    loki.start();
    url = "http://127.0.0.1:" + loki.getAddress().getPort();
  }

  @AfterEach
  void stop() {
    loki.stop(0);
  }

  private Map<String, Object> search(boolean hideReason) {
    new LokiAuditSink(url).ship(List.of(RECORD));

    Map<String, String[]> parameters = new HashMap<>();
    parameters.put("from", new String[] {"2026-11-01T00:00:00Z"});
    parameters.put("to", new String[] {"2026-11-30T00:00:00Z"});

    var page =
        new AuditQueryService(new LokiAuditQueryBackend(url))
            .search(AuditQuery.fromParameters(parameters), !hideReason, hideReason);

    assertThat(page.items()).hasSize(1);
    return page.items().getFirst();
  }

  @Test
  void theQueryCopyHoldsTheDelegationAndUserAgentColumns() {
    assertThat(AuditRows.row(RECORD))
        .containsEntry("OnBehalfOf", "Patient/synthetic-child")
        .containsEntry("Relationship", "guardian")
        .containsEntry("ClientUserAgent", "synthetic-agent/1.0");
  }

  @Test
  void dpoSeesEveryFieldOfTheRecord() {
    JsonNode returned = JSON.valueToTree(search(false));
    JsonNode expected = JSON.readTree(RECORD);

    // Instants are compared as instants: the service returns the stored text.
    assertThat(Instant.parse(returned.path("occurredAt").asString()))
        .isEqualTo(Instant.parse(expected.path("occurredAt").asString()));
    assertThat(returned).isEqualTo(expected);
  }

  @Test
  void adminSeesTheSameFieldsExceptTheReason() {
    assertThat(search(true))
        .doesNotContainKey("reason")
        .containsEntry("onBehalfOf", "Patient/synthetic-child")
        .containsEntry("relationship", "guardian")
        .containsEntry("client", Map.of("ip", "10.1.2.x", "userAgent", "synthetic-agent/1.0"));
  }
}
