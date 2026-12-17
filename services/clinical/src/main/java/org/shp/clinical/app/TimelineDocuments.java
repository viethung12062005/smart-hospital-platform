package org.shp.clinical.app;

import java.time.Instant;
import java.util.List;

/**
 * The document service's internal list (10 D8, {@code GET /internal/v1/documents?patient=}) as the
 * timeline needs it. An implementation throws a {@link RuntimeException} when the document service
 * cannot answer in time; the timeline then degrades (09 C19).
 */
public interface TimelineDocuments {

  /** Shortened metadata of one document. {@code uploadedAt} orders it on the timeline. */
  record Entry(String id, String title, String summary, Instant uploadedAt) {}

  List<Entry> list(String patientId, int limit);
}
