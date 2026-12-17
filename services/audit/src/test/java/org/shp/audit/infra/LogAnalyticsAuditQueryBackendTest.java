package org.shp.audit.infra;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.azure.core.credential.AccessToken;
import com.azure.core.credential.TokenCredential;
import com.azure.core.credential.TokenRequestContext;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.shp.audit.domain.AuditQuery;
import org.shp.audit.domain.AuditQueryCursor;
import org.shp.web.errors.ShpException;
import tools.jackson.databind.json.JsonMapper;

class LogAnalyticsAuditQueryBackendTest {

  private static final JsonMapper JSON = JsonMapper.builder().build();

  private static final String WORKSPACE = "00000000-0000-0000-0000-000000000123";

  private static final String TIME = "2026-11-18T10:15:00Z";

  private static final String PATIENT = "0192f8a4-6c1e-7b2a-9f00-1a2b3c4d5e02";

  private static final String TOKEN = "synthetic-access-token";

  private HttpServer server;
  private TokenCredential credential;
  private LogAnalyticsAuditQueryBackend backend;

  private final AtomicInteger status = new AtomicInteger(200);
  private final AtomicReference<String> response = new AtomicReference<>();
  private final AtomicReference<String> body = new AtomicReference<>();
  private final AtomicReference<String> authorization = new AtomicReference<>();
  private final AtomicReference<String> method = new AtomicReference<>();

  @BeforeEach
  void start() throws Exception {
    credential = mock(TokenCredential.class);

    when(credential.getTokenSync(any(TokenRequestContext.class)))
        .thenReturn(new AccessToken(TOKEN, OffsetDateTime.now().plusMinutes(10)));

    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);

    server.createContext(
        "/v1/workspaces/" + WORKSPACE + "/query",
        exchange -> {
          method.set(exchange.getRequestMethod());

          authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));

          body.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));

          byte[] bytes = response.get().getBytes(StandardCharsets.UTF_8);

          exchange.getResponseHeaders().set("Content-Type", "application/json");

          exchange.sendResponseHeaders(status.get(), bytes.length);

          try (var out = exchange.getResponseBody()) {
            out.write(bytes);
          }
        });

    response.set(result(List.of()));
    server.start();

    backend =
        new LogAnalyticsAuditQueryBackend(
            "http://127.0.0.1:" + server.getAddress().getPort(), WORKSPACE, credential);
  }

  @AfterEach
  void stop() {
    server.stop(0);
  }

  private static Map<String, String[]> parameters() {
    Map<String, String[]> values = new HashMap<>();

    values.put("from", new String[] {"2026-11-01T00:00:00Z"});
    values.put("to", new String[] {"2026-11-30T00:00:00Z"});

    return values;
  }

  private static AuditQuery query() {
    return AuditQuery.fromParameters(parameters());
  }

  private static AuditQuery query(String name, String value) {
    var values = parameters();
    values.put(name, new String[] {value});

    return AuditQuery.fromParameters(values);
  }

  private static String id(int number) {
    return "00000000-0000-0000-0000-%012d".formatted(number);
  }

  private static Map<String, Object> row(int number) {
    Map<String, Object> row = new LinkedHashMap<>();

    row.put("TimeGenerated", TIME);
    row.put("EventId", id(number));
    row.put("Service", "clinical");
    row.put("Action", "read");
    row.put("Outcome", "success");
    row.put("ActorSubject", "synthetic-doctor");
    row.put("ActorRole", "doctor");
    row.put("ActorFhirUser", "Practitioner/synthetic-doctor");
    row.put("PatientId", PATIENT);
    row.put("Resource", "Patient");
    row.put("PurposeOfUse", "TREAT");
    row.put("Reason", "Synthetic reason");
    row.put("TraceId", "synthetic-trace");
    row.put("ClientIp", "10.1.2.x");

    return row;
  }

  private static String result(List<Map<String, Object>> rows) {
    List<String> names = new ArrayList<>(row(1).keySet());

    var columns =
        names.stream()
            .map(name ->
                Map.of("name", name, "type", "TimeGenerated".equals(name) ? "datetime" : "string"))
            .toList();

    var values = rows.stream().map(r -> names.stream().map(r::get).toList()).toList();

    return AuditRows.toJson(
        Map.of(
            "tables",
            List.of(
                Map.of(
                    "name", "PrimaryResult",
                    "columns", columns,
                    "rows", values))));
  }

  private String kql() {
    return JSON.readTree(body.get()).path("query").asString();
  }

  @Test
  void sendsAnAuthenticatedPostRequest() {
    response.set(result(List.of(row(1))));

    assertThat(backend.search(query(), null)).hasSize(1);

    assertThat(method.get()).isEqualTo("POST");
    assertThat(authorization.get()).isEqualTo("Bearer " + TOKEN);

    assertThat(kql())
        .startsWith("SHPAudit_CL")
        .contains("TimeGenerated >= datetime(")
        .endsWith(" | take 51");
  }

  @Test
  void parsesRowsUsingTheResponseColumnNames() {
    response.set(result(List.of(row(1))));

    var rows = backend.search(query(), null);

    assertThat(rows.getFirst())
        .containsEntry("EventId", id(1))
        .containsEntry("TimeGenerated", TIME)
        .containsEntry("ActorSubject", "synthetic-doctor")
        .containsEntry("Reason", "Synthetic reason");
  }

  @Test
  void emptyQueryResultReturnsNoRows() {
    assertThat(backend.search(query(), null)).isEmpty();
  }

  @Test
  void filtersAreIncludedInTheKql() {
    response.set(result(List.of(row(1))));

    backend.search(query("patientId", PATIENT), null);

    assertThat(kql())
        .contains(
            "PatientId == \"" + PATIENT + "\"",
            "summarize arg_max(TimeGenerated, *) by EventId",
            "order by TimeGenerated desc, EventId desc");
  }

  @Test
  void duplicateRowsAreRemovedDefensively() {
    response.set(result(List.of(row(1), row(2), row(2))));

    var rows = backend.search(query(), null);

    assertThat(rows).extracting(r -> r.get("EventId")).containsExactly(id(2), id(1));
  }

  @Test
  void paginationUsesTimestampAndEventId() {
    response.set(result(List.of(row(1), row(2), row(3))));

    var position = new AuditQueryCursor.Position(Instant.parse(TIME), UUID.fromString(id(3)));

    var rows = backend.search(query(), position);

    assertThat(rows).extracting(r -> r.get("EventId")).containsExactly(id(2), id(1));

    assertThat(kql())
        .contains(
            "TimeGenerated < datetime(" + TIME + ")", "strcmp(EventId, \"" + id(3) + "\") < 0");
  }

  @Test
  void aMissingAccessTokenIsRejected() {
    when(credential.getTokenSync(any(TokenRequestContext.class))).thenReturn(null);

    assertUnavailable();
  }

  @Test
  void aCredentialFailureIsRejected() {
    when(credential.getTokenSync(any(TokenRequestContext.class)))
        .thenThrow(new IllegalStateException("Synthetic credential failure"));

    assertUnavailable();
  }

  @Test
  void upstreamHttpFailureBecomesDependencyUnavailable() {
    status.set(403);
    response.set("Synthetic upstream failure");

    assertUnavailable();
  }

  @Test
  void partialResultsAreNotReturnedAsCompletePages() {
    response.set(
        """
        {
          "tables": [],
          "error": {
            "code": "PartialError",
            "message": "Synthetic partial result"
          }
        }
        """);

    assertUnavailable();
  }

  @Test
  void malformedJsonIsRejected() {
    response.set("not-json");

    assertUnavailable();
  }

  @Test
  void aMissingPrimaryResultIsRejected() {
    response.set("{\"tables\":[]}");

    assertUnavailable();
  }

  @Test
  void duplicateColumnNamesAreRejected() {
    response.set(
        """
        {
          "tables": [{
            "columns": [
              {"name": "EventId"},
              {"name": "EventId"}
            ],
            "rows": []
          }]
        }
        """);

    assertUnavailable();
  }

  @Test
  void requiredColumnsMustBePresent() {
    response.set(
        """
        {
          "tables": [{
            "columns": [{"name": "EventId"}],
            "rows": []
          }]
        }
        """);

    assertUnavailable();
  }

  @Test
  void columnAndRowLengthsMustMatch() {
    response.set(
        """
        {
          "tables": [{
            "columns": [
              {"name": "TimeGenerated"},
              {"name": "EventId"}
            ],
            "rows": [["2026-11-18T10:15:00Z"]]
          }]
        }
        """);

    assertUnavailable();
  }

  @Test
  void invalidWorkspaceIdsAreRejectedAtConstruction() {
    assertThatThrownBy(() -> new LogAnalyticsAuditQueryBackend("not-a-uuid", credential))
        .isInstanceOf(IllegalArgumentException.class);
  }

  private void assertUnavailable() {
    assertThatThrownBy(() -> backend.search(query(), null))
        .isInstanceOfSatisfying(
            ShpException.class,
            e -> {
              assertThat(e.info().code()).isEqualTo("dependency-unavailable");

              assertThat(e.getMessage())
                  .doesNotContain(
                      TOKEN, "Synthetic credential failure", "Synthetic upstream failure");
            });
  }
}
