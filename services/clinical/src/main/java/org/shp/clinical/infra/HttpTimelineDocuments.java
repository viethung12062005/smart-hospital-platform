package org.shp.clinical.infra;

import java.time.Instant;
import java.util.List;
import org.shp.clinical.app.TimelineDocuments;
import org.springframework.web.client.RestClient;

/**
 * Calls the document service's D8 {@code GET /internal/v1/documents?patient={id}&limit=} with
 * clinical's workload identity token (attached by the {@link RestClient} interceptor). The
 * connect/read timeouts are set on the client by the configuration.
 */
public final class HttpTimelineDocuments implements TimelineDocuments {
  private final RestClient http;

  public HttpTimelineDocuments(RestClient http) {
    this.http = http;
  }

  private record Listing(List<Doc> items) {}

  private record Doc(String id, String title, String category, String uploadedAt) {}

  @Override
  public List<Entry> list(String patientId, int limit) {
    Listing l =
        http.get()
            .uri(u ->
                u.path("/internal/v1/documents")
                    .queryParam("patient", patientId)
                    .queryParam("limit", limit)
                    .build())
            .retrieve()
            .body(Listing.class);
    if (l == null || l.items() == null) {
      return List.of();
    }
    return l.items().stream()
        .filter(d -> d.id() != null && d.uploadedAt() != null)
        .map(d -> new Entry(d.id(), d.title(), d.category(), Instant.parse(d.uploadedAt())))
        .toList();
  }
}
