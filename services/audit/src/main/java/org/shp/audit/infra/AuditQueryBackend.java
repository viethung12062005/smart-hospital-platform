package org.shp.audit.infra;

import java.util.List;
import java.util.Map;
import org.shp.audit.domain.AuditQuery;
import org.shp.audit.domain.AuditQueryCursor;

/** Read-only access to the interactive copy of the audit log. */
public interface AuditQueryBackend {

  /**
   * Returns matching rows in descending timestamp and eventId order.
   *
   * <p>Implementations must deduplicate eventIds and return at most limit + 1 rows so the service
   * can determine whether another page exists.
   */
  List<Map<String, Object>> search(AuditQuery query, AuditQueryCursor.Position position);
}
