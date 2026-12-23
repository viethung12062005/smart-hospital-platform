package org.shp.audit.domain;

import java.util.List;

/** Keyset-paginated page returned by A7 and A8. */
public record PatientAccessLogPage(List<PatientAccessLogItem> items, String nextCursor) {
  public PatientAccessLogPage {
    items = List.copyOf(items);
  }
}
