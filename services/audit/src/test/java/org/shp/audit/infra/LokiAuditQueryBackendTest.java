package org.shp.audit.infra;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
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

class LokiAuditQueryBackendTest {

  private static final String TIME = "2026-11-18T10:15:00Z";

  private static final String PATIENT = "0192f8a4-6c1e-7b2a-9f00-1a2b3c4d5e02";

  private final AtomicReference<List<Map<String, Object>>> dataset = new AtomicReference<>();

  private final AtomicInteger responseDelayMillis = new AtomicInteger();

  private HttpServer server;
  private LokiAuditQueryBackend backend;

  private final AtomicInteger status = new AtomicInteger(200);
  private final AtomicInteger requests = new AtomicInteger();
  private final AtomicReference<String> response = new AtomicReference<>();
  private final AtomicReference<String> requestQuery = new AtomicReference<>();
  private final AtomicReference<String> requestMethod = new AtomicReference<>();

  @BeforeEach
  void start() throws Exception {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);

    server.createContext(
        "/loki/api/v1/query_range",
        exchange -> {
          requests.incrementAndGet();
          requestMethod.set(exchange.getRequestMethod());

          requestQuery.set(
              URLDecoder.decode(exchange.getRequestURI().getRawQuery(), StandardCharsets.UTF_8));

          if (responseDelayMillis.get() > 0) {
            try {
              Thread.sleep(responseDelayMillis.get());
            } catch (InterruptedException e) {
              Thread.currentThread().interrupt();
              exchange.close();
              return;
            }
          }

          var source = dataset.get();

          if (source != null) {
            long start = queryParameter(requestQuery.get(), "start");
            long end = queryParameter(requestQuery.get(), "end");
            long limit = queryParameter(requestQuery.get(), "limit");
            assertThat(end - start).isLessThanOrEqualTo(LokiAuditQueryBackend.MAX_CHUNK_NANOS);

            response.set(
                result(
                    source.stream()
                        .filter(row -> {
                          long time = rowNanos(row);
                          return time >= start && time < end;
                        })
                        .sorted(
                            java.util.Comparator.comparingLong(LokiAuditQueryBackendTest::rowNanos)
                                .reversed())
                        .limit(limit)
                        .toList()));
          }

          byte[] body = response.get().getBytes(StandardCharsets.UTF_8);

          exchange.getResponseHeaders().set("Content-Type", "application/json");

          exchange.sendResponseHeaders(status.get(), body.length);

          try (var out = exchange.getResponseBody()) {
            out.write(body);
          }
        });

    response.set(result(List.of()));
    server.start();

    backend = new LokiAuditQueryBackend("http://127.0.0.1:" + server.getAddress().getPort());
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
    List<List<String>> values = new ArrayList<>();

    for (var row : rows) {
      Instant timestamp = Instant.parse(String.valueOf(row.get("TimeGenerated")));

      long nanos = timestamp.getEpochSecond() * 1_000_000_000L + timestamp.getNano();

      values.add(List.of(Long.toString(nanos), AuditRows.toJson(row)));
    }

    return AuditRows.toJson(
        Map.of(
            "status",
            "success",
            "data",
            Map.of(
                "resultType",
                "streams",
                "result",
                List.of(Map.of("stream", Map.of("job", "shp-audit"), "values", values)))));
  }

  @Test
  void sendsAGetRequestToTheLokiQueryApi() {
    response.set(result(List.of(row(1))));

    var rows = backend.search(query(), null);

    assertThat(rows).hasSize(1);
    assertThat(requestMethod.get()).isEqualTo("GET");

    assertThat(requestQuery.get())
        .contains(
            "query={job=\"shp-audit\"}", "direction=backward", "limit=1000", "start=", "end=");
  }

  @Test
  void parsesAuditRowsFromLokiStreams() {
    response.set(result(List.of(row(1))));

    var rows = backend.search(query(), null);

    assertThat(rows.getFirst())
        .containsEntry("EventId", id(1))
        .containsEntry("TimeGenerated", TIME)
        .containsEntry("Reason", "Synthetic reason")
        .containsEntry("ActorSubject", "synthetic-doctor");
  }

  @Test
  void emptyResultReturnsNoRows() {
    assertThat(backend.search(query(), null)).isEmpty();
  }

  @Test
  void duplicateRowsAreRemovedAndTheResultIsOrdered() {
    response.set(result(List.of(row(1), row(3), row(2), row(3))));

    var rows = backend.search(query(), null);

    assertThat(rows).extracting(r -> r.get("EventId")).containsExactly(id(3), id(2), id(1));
  }

  @Test
  void patientFilterIsAppliedByTheBackendAndLocally() {
    var matching = row(1);
    var other = row(2);

    other.put("PatientId", "00000000-0000-0000-0000-000000000999");

    response.set(result(List.of(matching, other)));

    var rows = backend.search(query("patientId", PATIENT), null);

    assertThat(rows).extracting(r -> r.get("EventId")).containsExactly(id(1));

    assertThat(requestQuery.get()).contains("PatientId = \"" + PATIENT + "\"");
  }

  @Test
  void keysetPaginationHandlesIdenticalTimestamps() {
    response.set(result(List.of(row(1), row(2), row(3), row(4))));

    var position = new AuditQueryCursor.Position(Instant.parse(TIME), UUID.fromString(id(3)));

    var rows = backend.search(query(), position);

    assertThat(rows).extracting(r -> r.get("EventId")).containsExactly(id(2), id(1));
  }

  @Test
  void returnsAtMostLimitPlusOneUniqueRows() {
    response.set(result(List.of(row(1), row(2), row(3), row(4))));

    var rows = backend.search(query("limit", "2"), null);

    assertThat(rows).extracting(r -> r.get("EventId")).containsExactly(id(4), id(3), id(2));
  }

  @Test
  void httpFailureBecomesDependencyUnavailable() {
    status.set(503);
    response.set("Synthetic upstream failure");

    assertUnavailable();
  }

  @Test
  void malformedJsonBecomesDependencyUnavailable() {
    response.set("not-json");

    assertUnavailable();
  }

  @Test
  void anUnsuccessfulLokiResponseIsRejected() {
    response.set("{\"status\":\"error\"}");

    assertUnavailable();
  }

  @Test
  void anUnexpectedResultTypeIsRejected() {
    response.set(
        """
        {
          "status": "success",
          "data": {
            "resultType": "vector",
            "result": []
          }
        }
        """);

    assertUnavailable();
  }

  @Test
  void malformedAuditRowsAreRejected() {
    var invalid = row(1);
    invalid.put("EventId", "invalid-uuid");

    response.set(result(List.of(invalid)));

    assertUnavailable();
  }

  private static long queryParameter(String query, String name) {
    for (String pair : query.split("&")) {
      if (pair.startsWith(name + "=")) {
        return Long.parseLong(pair.substring(name.length() + 1));
      }
    }

    throw new IllegalArgumentException("Missing test query parameter");
  }

  private static long rowNanos(Map<String, Object> row) {
    Instant time = Instant.parse(String.valueOf(row.get("TimeGenerated")));

    return time.getEpochSecond() * 1_000_000_000L + time.getNano();
  }

  private static Map<String, Object> timedRow(int number, String time) {
    var value = row(number);
    value.put("TimeGenerated", time);
    return value;
  }

  @Test
  void saturatedWindowsAreSplitBeforeReturningThePage() {
    List<Map<String, Object>> records = new ArrayList<>();

    for (int i = 1; i <= 998; i++) {
      records.add(timedRow(i, "2026-11-25T00:00:00Z"));
    }

    records.add(timedRow(999, "2026-11-26T00:00:00Z"));
    records.add(timedRow(1000, "2026-11-27T00:00:00Z"));

    dataset.set(records);

    var rows = backend.search(query("limit", "2"), null);

    assertThat(rows).extracting(r -> r.get("EventId")).containsExactly(id(1000), id(999), id(998));

    assertThat(requests.get()).isGreaterThan(1);
  }

  @Test
  void splitWindowsStillDeduplicateEvents() {
    List<Map<String, Object>> records =
        new ArrayList<>(Collections.nCopies(998, timedRow(1, "2026-11-25T00:00:00Z")));

    var newest = timedRow(4, "2026-11-27T00:00:00Z");

    records.add(newest);
    records.add(newest);
    records.add(timedRow(3, "2026-11-26T00:00:00Z"));

    dataset.set(records);

    assertThat(backend.search(query("limit", "2"), null))
        .extracting(r -> r.get("EventId"))
        .containsExactly(id(4), id(3), id(1));

    assertThat(requests.get()).isGreaterThan(1);
  }

  @Test
  void olderWindowsAreQueriedWhenMoreUniqueRecordsAreNeeded() {
    List<Map<String, Object>> records =
        new ArrayList<>(Collections.nCopies(998, timedRow(1, "2026-11-02T00:00:00Z")));

    records.add(timedRow(3, "2026-11-27T00:00:00Z"));
    records.add(timedRow(3, "2026-11-27T00:00:00Z"));
    records.add(timedRow(2, "2026-11-03T00:00:00Z"));

    dataset.set(records);

    assertThat(backend.search(query("limit", "2"), null))
        .extracting(r -> r.get("EventId"))
        .containsExactly(id(3), id(2), id(1));

    assertThat(requests.get()).isGreaterThanOrEqualTo(3);
  }

  @Test
  void ninetyDayQueryChunksIntoSevenDayWindowsAndStopsEarlyOncePageIsFull() {
    List<Map<String, Object>> records = new ArrayList<>();
    for (int i = 1; i <= 3000; i++) {
      records.add(timedRow(i, "2026-09-10T00:00:00Z"));
    }
    records.add(timedRow(3001, "2026-11-25T00:00:00Z"));
    records.add(timedRow(3002, "2026-11-26T00:00:00Z"));
    records.add(timedRow(3003, "2026-11-27T00:00:00Z"));
    dataset.set(records);

    var ninetyDays =
        AuditQuery.fromParameters(
            Map.of(
                "from", new String[] {"2026-09-01T00:00:00Z"},
                "to", new String[] {"2026-11-30T00:00:00Z"},
                "limit", new String[] {"2"}));

    assertThat(backend.search(ninetyDays, null))
        .extracting(r -> r.get("EventId"))
        .containsExactly(id(3003), id(3002), id(3001));
    assertThat(requests.get()).isEqualTo(1);
  }

  @Test
  void ninetyDayQueryWalksBackwardChunksToReachOldestRecordsWithinSevenDayLimit() {
    dataset.set(
        List.of(
            timedRow(1, "2026-09-02T12:00:00Z"),
            timedRow(2, "2026-10-15T12:00:00Z"),
            timedRow(3, "2026-11-29T12:00:00Z")));

    var ninetyDays =
        AuditQuery.fromParameters(
            Map.of(
                "from", new String[] {"2026-09-01T00:00:00Z"},
                "to", new String[] {"2026-11-30T00:00:00Z"},
                "limit", new String[] {"2"}));

    assertThat(backend.search(ninetyDays, null))
        .extracting(r -> r.get("EventId"))
        .containsExactly(id(3), id(2), id(1));
    assertThat(requests.get()).isEqualTo(13);
  }

  @Test
  void saturatedSingleNanosecondFailsClosed() {
    dataset.set(Collections.nCopies(5000, row(1)));

    var criteria =
        AuditQuery.fromParameters(
            Map.of(
                "from", new String[] {TIME},
                "to", new String[] {TIME}));

    assertThatThrownBy(() -> backend.search(criteria, null))
        .isInstanceOfSatisfying(
            ShpException.class,
            e -> assertThat(e.info().code()).isEqualTo("dependency-unavailable"));

    assertThat(requests.get()).isEqualTo(1);
  }

  @Test
  void queryTimeBudgetIsEnforced() {
    responseDelayMillis.set(2000);

    var shortBudgetBackend =
        new LokiAuditQueryBackend(
            "http://127.0.0.1:" + server.getAddress().getPort(), Duration.ofMillis(200));

    assertThatThrownBy(() -> shortBudgetBackend.search(query(), null))
        .isInstanceOfSatisfying(
            ShpException.class,
            e -> assertThat(e.info().code()).isEqualTo("dependency-unavailable"));
  }

  private void assertUnavailable() {
    assertThatThrownBy(() -> backend.search(query(), null))
        .isInstanceOfSatisfying(
            ShpException.class,
            e -> {
              assertThat(e.info().code()).isEqualTo("dependency-unavailable");

              assertThat(e.getMessage()).doesNotContain("Synthetic upstream failure");
            });
  }
}
