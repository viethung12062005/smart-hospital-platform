package org.shp.audit.infra;

import java.util.List;
import org.shp.audit.domain.AuditExportRequest;
import tools.jackson.databind.JsonNode;

/** Read-only source of audit records for an asynchronous CSV export. */
@FunctionalInterface
public interface AuditExportSource {

  List<JsonNode> read(AuditExportRequest request);
}
