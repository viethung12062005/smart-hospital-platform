package org.shp.audit.app;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.shp.audit.domain.AuditQuery;
import org.shp.audit.domain.AuditQueryCursor;
import org.shp.audit.domain.AuditQueryPage;
import org.shp.audit.infra.AuditQueryBackend;
import org.shp.web.errors.ShpException;
import org.springframework.stereotype.Service;

/** A1: validated and permission-aware access to the interactive audit copy. */
@Service
public class AuditQueryService {

  private final AuditQueryBackend backend;

  public AuditQueryService(AuditQueryBackend backend) {
    this.backend = backend;
  }

  /**
   * Permissions must come from the server-side authorization decision, never from client-supplied
   * query parameters.
   */
  public AuditQueryPage search(AuditQuery query, boolean allowPatientFilter, boolean hideReason) {

    if (!allowPatientFilter && query.patientId() != null) {
      throw new ShpException(
          "forbidden", "Patient-specific audit queries require additional permission");
    }

    AuditQueryCursor.Position position;

    try {
      position = AuditQueryCursor.decode(query);
    } catch (IllegalArgumentException e) {
      throw new ShpException("validation-failed", "Invalid audit cursor");
    }

    List<Map<String, Object>> rows = backend.search(query, position);

    boolean hasMore = rows.size() > query.limit();

    int count = Math.min(rows.size(), query.limit());

    List<Map<String, Object>> items = new ArrayList<>();

    for (int i = 0; i < count; i++) {
      items.add(toRecord(rows.get(i), hideReason));
    }

    String nextCursor = null;

    if (hasMore) {
      Map<String, Object> last = rows.get(count - 1);

      try {
        nextCursor =
            AuditQueryCursor.encode(
                query,
                Instant.parse(required(last, "TimeGenerated")),
                UUID.fromString(required(last, "EventId")));
      } catch (IllegalArgumentException | java.time.format.DateTimeParseException e) {
        throw unavailable();
      }
    }

    return new AuditQueryPage(items, nextCursor);
  }

  /**
   * Explicit allowlist: never return a backend row directly. An optional column that is absent or
   * empty (for example in a row shipped before the column existed) is omitted, never fabricated.
   */
  private static Map<String, Object> toRecord(Map<String, Object> row, boolean hideReason) {

    Map<String, Object> record = new LinkedHashMap<>();

    record.put("eventId", required(row, "EventId"));
    record.put("occurredAt", required(row, "TimeGenerated"));
    record.put("service", required(row, "Service"));
    record.put("action", required(row, "Action"));
    record.put("outcome", required(row, "Outcome"));

    Map<String, Object> actor = new LinkedHashMap<>();

    actor.put("subject", required(row, "ActorSubject"));
    actor.put("role", required(row, "ActorRole"));

    putOptional(actor, "fhirUser", row, "ActorFhirUser");

    record.put("actor", actor);
    putOptional(record, "onBehalfOf", row, "OnBehalfOf");
    putOptional(record, "relationship", row, "Relationship");
    record.put("patientId", nullable(row, "PatientId"));
    record.put("resource", required(row, "Resource"));

    putOptional(record, "purposeOfUse", row, "PurposeOfUse");

    if (!hideReason) {
      record.put("reason", nullable(row, "Reason"));
    }

    putOptional(record, "traceId", row, "TraceId");

    Map<String, Object> client = new LinkedHashMap<>();

    putOptional(client, "ip", row, "ClientIp");
    putOptional(client, "userAgent", row, "ClientUserAgent");

    if (!client.isEmpty()) {
      record.put("client", client);
    }

    return record;
  }

  private static void putOptional(
      Map<String, Object> target, String name, Map<String, Object> row, String column) {

    String value = nullable(row, column);

    if (value != null) {
      target.put(name, value);
    }
  }

  private static String nullable(Map<String, Object> row, String column) {

    Object value = row.get(column);

    if (value == null) {
      return null;
    }

    String text = String.valueOf(value);

    return text.isBlank() ? null : text;
  }

  private static String required(Map<String, Object> row, String column) {

    String value = nullable(row, column);

    if (value == null) {
      throw unavailable();
    }

    return value;
  }

  private static ShpException unavailable() {
    return new ShpException(
        "dependency-unavailable", "Audit query backend returned an invalid record");
  }
}
