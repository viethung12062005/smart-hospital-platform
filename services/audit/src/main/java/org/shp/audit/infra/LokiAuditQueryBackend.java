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
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.shp.audit.domain.AuditQuery;
import org.shp.audit.domain.AuditQueryCursor;
import org.shp.web.errors.ShpException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Reads the local interactive audit copy through the Loki HTTP API. */
public final class LokiAuditQueryBackend implements AuditQueryBackend {

  private static final JsonMapper JSON = JsonMapper.builder().build();

  static final int DEFAULT_FETCH_LIMIT = 1000;
  static final long MAX_CHUNK_NANOS = Duration.ofDays(7).toNanos();
  private static final int MAX_REQUESTS = 64;
  private static final Duration QUERY_TIMEOUT = Duration.ofSeconds(15);
  private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(10);

  private record FetchedRow(long nanos, Map<String, Object> row) {}

  private final HttpClient http;
  private final String endpoint;
  private final Duration queryTimeout;
  private final int fetchLimit;

  public LokiAuditQueryBackend(String baseUrl) {
    this(baseUrl, QUERY_TIMEOUT, DEFAULT_FETCH_LIMIT);
  }

  LokiAuditQueryBackend(String baseUrl, Duration queryTimeout) {
    this(baseUrl, queryTimeout, DEFAULT_FETCH_LIMIT);
  }

  LokiAuditQueryBackend(String baseUrl, Duration queryTimeout, int fetchLimit) {
    if (fetchLimit < 1) {
      throw new IllegalArgumentException("fetchLimit must be positive");
    }
    this.queryTimeout = queryTimeout;
    this.fetchLimit = fetchLimit;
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

      int target = query.limit() + 1;
      String expression = AuditQueryExpressions.logql(query);
      List<Map<String, Object>> collected = new ArrayList<>(target);
      Set<String> seenIds = new HashSet<>();
      int[] requests = {0};

      long chunkEnd = end;
      while (chunkEnd > start && collected.size() < target) {
        long chunkStart = chunkEnd - start > MAX_CHUNK_NANOS ? chunkEnd - MAX_CHUNK_NANOS : start;
        collectChunk(
            expression,
            chunkStart,
            chunkEnd,
            query,
            position,
            target,
            collected,
            seenIds,
            requests,
            deadline);
        chunkEnd = chunkStart;
      }

      remainingTimeout(deadline);
      return List.copyOf(collected);

    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw unavailable();

    } catch (IOException | RuntimeException e) {
      throw unavailable();
    }
  }

  private void collectChunk(
      String expression,
      long chunkStart,
      long chunkEnd,
      AuditQuery query,
      AuditQueryCursor.Position position,
      int target,
      List<Map<String, Object>> collected,
      Set<String> seenIds,
      int[] requests,
      long deadline)
      throws IOException, InterruptedException {

    long currentEnd = chunkEnd;
    while (chunkStart < currentEnd && collected.size() < target) {
      remainingTimeout(deadline);

      if (++requests[0] > MAX_REQUESTS) {
        throw unavailable();
      }

      List<FetchedRow> fetched = fetch(expression, chunkStart, currentEnd, deadline);
      if (fetched.isEmpty()) {
        return;
      }

      if (fetched.size() < fetchLimit) {
        appendMatching(fetched, Long.MIN_VALUE, query, position, target, collected, seenIds);
        return;
      }

      long minNanos = Long.MAX_VALUE;
      long maxNanos = Long.MIN_VALUE;
      for (FetchedRow item : fetched) {
        if (item.nanos() < minNanos) {
          minNanos = item.nanos();
        }
        if (item.nanos() > maxNanos) {
          maxNanos = item.nanos();
        }
      }

      // The backend cannot prove completeness when a single nanosecond is saturated.
      if (minNanos >= maxNanos || currentEnd - chunkStart <= 1) {
        throw unavailable();
      }

      // Loki direction=backward returns newest entries first, so every record strictly newer than
      // minNanos in (minNanos, currentEnd) is complete and can be retained immediately.
      appendMatching(fetched, minNanos, query, position, target, collected, seenIds);
      if (collected.size() >= target) {
        return;
      }

      currentEnd = Math.min(Math.addExact(minNanos, 1L), currentEnd - 1L);
    }
  }

  private static void appendMatching(
      List<FetchedRow> fetched,
      long strictlyNewerThanNanos,
      AuditQuery query,
      AuditQueryCursor.Position position,
      int target,
      List<Map<String, Object>> collected,
      Set<String> seenIds) {

    boolean added = false;
    for (FetchedRow item : fetched) {
      if (item.nanos() <= strictlyNewerThanNanos) {
        continue;
      }
      Map<String, Object> row = item.row();
      if (AuditQueryRows.matches(row, query, position)
          && seenIds.add(AuditQueryRows.eventId(row))) {
        collected.add(row);
        added = true;
      }
    }

    if (added) {
      collected.sort(AuditQueryRows.ORDER);
      if (collected.size() > target) {
        collected.subList(target, collected.size()).clear();
      }
    }
  }

  private List<FetchedRow> fetch(String expression, long start, long end, long deadline)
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
                + fetchLimit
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

    List<FetchedRow> rows = new ArrayList<>();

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

  private static FetchedRow parseRow(JsonNode line) {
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

    Instant ts = AuditQueryRows.timestamp(row);
    AuditQueryRows.eventId(row);

    return new FetchedRow(nanos(ts), row);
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
