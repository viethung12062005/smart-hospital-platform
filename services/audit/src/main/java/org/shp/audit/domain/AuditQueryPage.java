package org.shp.audit.domain;

import java.util.List;
import java.util.Map;

/** A1 response: audit records and an optional next-page cursor. */
public record AuditQueryPage(List<Map<String, Object>> items, String nextCursor) {

  public AuditQueryPage {
    items = List.copyOf(items);
  }
}
