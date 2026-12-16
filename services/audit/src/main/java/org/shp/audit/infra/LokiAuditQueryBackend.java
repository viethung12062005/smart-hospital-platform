package org.shp.audit.infra;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.shp.audit.domain.AuditQuery;
import org.shp.audit.domain.AuditQueryCursor;
import org.shp.web.errors.ShpException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Reads the local interactive audit copy through the Loki HTTP API. */
public final class LokiAuditQueryBackend implements AuditQueryBackend {

  private static final JsonMapper JSON = JsonMapper.builder().build();

  private static final int FETCH_LIMIT = 5000;
  private static final int MAX_REQUESTS = 64;
  private static final Duration QUERY_TIMEOUT = Duration.ofSeconds(15);
  private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(10);

  private final HttpClient http;
  private final String endpoint;
  private final Duration queryTimeout;

  public LokiAuditQueryBackend(String baseUrl) {
    this(baseUrl, QUERY_TIMEOUT);
  }

  LokiAuditQueryBackend(String baseUrl, Duration queryTimeout) {
    this.queryTimeout = queryTimeout;
    this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    this.endpoint = baseUrl.replaceAll("/+$", "") + "/loki/api/v1/query_range";
  }

  @Override
  public List<Map<String, Object>> search(AuditQuery query, AuditQueryCursor.Position position) {

    try {
      long deadline = System.nanoTime() + queryTimeout.toNanos();
      long start = nanos(query.from());

      Instant upper = position == null ? query.to() : position.occurredAt();

      long end = Math.addExact(nanos(upper), 1);

      List<Map<String, Object>> rows = new ArrayList<>();

      collect(
          AuditQueryExpressions.logql(query),
          start,
          end,
          query,
          position,
          rows,
          new int[] {0},
          deadline);

      remainingTimeout(deadline);
      return AuditQueryRows.page(rows, query, position);

    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw unavailable();

    } catch (IOException | RuntimeException e) {
      throw unavailable();
    }
  }

  private void collect(
      String expression,
      long start,
      long end,
      AuditQuery query,
      AuditQueryCursor.Position position,
      List<Map<String, Object>> rows,
      int[] requests,
      long deadline)
      throws IOException, InterruptedException {

    if (start >= end) {
      return;
    }

    remainingTimeout(deadline);

    if (++requests[0] > MAX_REQUESTS) {
      throw unavailable();
    }

    List<Map<String, Object>> fetched = fetch(expression, start, end, deadline);

    if (fetched.size() >= FETCH_LIMIT) {
      long span = end - start;

      // The backend cannot prove completeness at this timestamp.
      if (span <= 1) {
        throw unavailable();
      }

      long middle = start + span / 2;

      // Process newer records before older records.
      collect(expression, middle, end, query, position, rows, requests, deadline);

      if (AuditQueryRows.page(rows, query, position).size() < query.limit() + 1) {

        collect(expression, start, middle, query, position, rows, requests, deadline);
      }

      return;
    }

    rows.addAll(
        fetched.stream().filter(row -> AuditQueryRows.matches(row, query, position)).toList());
  }

  private List<Map<String, Object>> fetch(String expression, long start, long end, long deadline)
      throws IOException, InterruptedException {

    URI uri =
        URI.create(
            endpoint
                + "?query="
                + URLEncoder.encode(expression, StandardCharsets.UTF_8)
                + "&start="
                + start
                + "&end="
                + end
                + "&limit="
                + FETCH_LIMIT
                + "&direction=backward");

    HttpRequest request =
        HttpRequest.newBuilder(uri).timeout(remainingTimeout(deadline)).GET().build();

    HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());

    if (response.statusCode() != 200) {
      throw unavailable();
    }

    JsonNode root = JSON.readTree(response.body());

    if (!"success".equals(root.path("status").asString(""))
        || !"streams".equals(root.path("data").path("resultType").asString(""))) {
      throw unavailable();
    }

    JsonNode streams = root.path("data").path("result");

    if (!streams.isArray()) {
      throw unavailable();
    }

    List<Map<String, Object>> rows = new ArrayList<>();

    for (JsonNode stream : streams) {
      JsonNode values = stream.path("values");

      if (!values.isArray()) {
        throw unavailable();
      }

      for (JsonNode value : values) {
        if (!value.isArray() || value.size() != 2) {
          throw unavailable();
        }

        JsonNode line = JSON.readTree(value.get(1).asString());

        rows.add(parseRow(line));
      }
    }

    return rows;
  }

  private static Map<String, Object> parseRow(JsonNode line) {
    if (!line.isObject()) {
      throw unavailable();
    }

    Map<String, Object> row = new LinkedHashMap<>();

    String[] columns = {
      "TimeGenerated",
      "EventId",
      "Service",
      "Action",
      "Outcome",
      "ActorSubject",
      "ActorRole",
      "ActorFhirUser",
      "OnBehalfOf",
      "Relationship",
      "PatientId",
      "Resource",
      "PurposeOfUse",
      "Reason",
      "TraceId",
      "ClientIp",
      "ClientUserAgent"
    };

    for (String column : columns) {
      JsonNode value = line.path(column);

      row.put(column, value.isNull() || value.isMissingNode() ? null : value.asString(""));
    }

    AuditQueryRows.timestamp(row);
    AuditQueryRows.eventId(row);

    return row;
  }

  private static long nanos(Instant value) {
    return Math.addExact(
        Math.multiplyExact(value.getEpochSecond(), 1_000_000_000L), value.getNano());
  }

  private static Duration remainingTimeout(long deadline) {
    long remaining = deadline - System.nanoTime();

    if (remaining <= 0) {
      throw unavailable();
    }

    return Duration.ofNanos(Math.min(remaining, REQUEST_TIMEOUT.toNanos()));
  }

  private static ShpException unavailable() {
    return new ShpException("dependency-unavailable", "Audit query backend is unavailable");
  }
}
