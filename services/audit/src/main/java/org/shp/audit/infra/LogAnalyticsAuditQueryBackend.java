package org.shp.audit.infra;

import com.azure.core.credential.AccessToken;
import com.azure.core.credential.TokenCredential;
import com.azure.core.credential.TokenRequestContext;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.shp.audit.domain.AuditQuery;
import org.shp.audit.domain.AuditQueryCursor;
import org.shp.web.errors.ShpException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Reads the cloud interactive audit copy through the Logs Query API. */
public final class LogAnalyticsAuditQueryBackend implements AuditQueryBackend {

  private static final String BASE_URL = "https://api.loganalytics.azure.com";

  private static final String SCOPE = "https://api.loganalytics.io/.default";

  private static final JsonMapper JSON = JsonMapper.builder().build();

  private final HttpClient http;
  private final TokenCredential credential;
  private final URI uri;

  public LogAnalyticsAuditQueryBackend(String workspaceId, TokenCredential credential) {

    this(BASE_URL, workspaceId, credential);
  }

  /** Alternate endpoint for local HTTP integration tests. */
  LogAnalyticsAuditQueryBackend(String baseUrl, String workspaceId, TokenCredential credential) {

    String workspace = UUID.fromString(workspaceId).toString();

    this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    this.credential = credential;

    this.uri = URI.create(baseUrl.replaceAll("/+$", "") + "/v1/workspaces/" + workspace + "/query");
  }

  @Override
  public List<Map<String, Object>> search(AuditQuery query, AuditQueryCursor.Position position) {

    try {
      String kql = AuditQueryExpressions.kql(query, position);

      AccessToken token = credential.getTokenSync(new TokenRequestContext().addScopes(SCOPE));

      if (token == null) {
        throw unavailable();
      }

      String body = AuditRows.toJson(Map.of("query", kql));

      HttpRequest request =
          HttpRequest.newBuilder(uri)
              .timeout(Duration.ofSeconds(15))
              .header("Content-Type", "application/json")
              .header("Authorization", "Bearer " + token.getToken())
              .POST(HttpRequest.BodyPublishers.ofString(body))
              .build();

      HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());

      if (response.statusCode() != 200) {
        throw unavailable();
      }

      List<Map<String, Object>> rows = parseResponse(response.body());

      return AuditQueryRows.page(rows, query, position);

    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw unavailable();

    } catch (IOException | RuntimeException e) {
      throw unavailable();
    }
  }

  private static List<Map<String, Object>> parseResponse(String body) {

    JsonNode root = JSON.readTree(body);

    // A partial result must not be presented as a complete page.
    if (root.has("error")) {
      throw unavailable();
    }

    JsonNode tables = root.path("tables");

    if (!tables.isArray() || tables.size() != 1) {
      throw unavailable();
    }

    JsonNode table = tables.get(0);

    JsonNode columns = table.path("columns");
    JsonNode rows = table.path("rows");

    if (!columns.isArray() || !rows.isArray()) {
      throw unavailable();
    }

    List<String> names = new ArrayList<>();

    for (JsonNode column : columns) {
      String name = column.path("name").asString("");

      if (name.isBlank() || names.contains(name)) {
        throw unavailable();
      }

      names.add(name);
    }

    if (!names.contains("TimeGenerated") || !names.contains("EventId")) {
      throw unavailable();
    }

    List<Map<String, Object>> result = new ArrayList<>();

    for (JsonNode values : rows) {
      if (!values.isArray() || values.size() != names.size()) {
        throw unavailable();
      }

      Map<String, Object> row = new LinkedHashMap<>();

      for (int i = 0; i < names.size(); i++) {
        JsonNode value = values.get(i);

        row.put(names.get(i), value.isNull() ? null : value.asString(""));
      }

      AuditQueryRows.timestamp(row);
      AuditQueryRows.eventId(row);

      result.add(row);
    }

    return result;
  }

  private static ShpException unavailable() {
    return new ShpException("dependency-unavailable", "Audit query backend is unavailable");
  }
}
