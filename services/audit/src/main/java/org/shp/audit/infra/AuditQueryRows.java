package org.shp.audit.infra;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.shp.audit.domain.AuditQuery;
import org.shp.audit.domain.AuditQueryCursor;

/** Shared filtering, ordering and deduplication for query backends. */
final class AuditQueryRows {

  private AuditQueryRows() {}

  static final Comparator<Map<String, Object>> ORDER =
      Comparator.comparing(AuditQueryRows::timestamp)
          .thenComparing(AuditQueryRows::eventId)
          .reversed();

  static String text(Map<String, Object> row, String name) {
    Object value = row.get(name);
    return value == null ? "" : String.valueOf(value);
  }

  static Instant timestamp(Map<String, Object> row) {
    return Instant.parse(text(row, "TimeGenerated"));
  }

  static String eventId(Map<String, Object> row) {
    return UUID.fromString(text(row, "EventId")).toString();
  }

  static boolean matches(
      Map<String, Object> row, AuditQuery query, AuditQueryCursor.Position position) {

    Instant time = timestamp(row);
    String id = eventId(row);

    if (time.isBefore(query.from()) || time.isAfter(query.to())) {
      return false;
    }

    if (query.patientId() != null && !query.patientId().toString().equals(text(row, "PatientId"))) {
      return false;
    }

    if (query.actor() != null
        && !query.actor().equals(text(row, "ActorSubject"))
        && !query.actor().equals(text(row, "ActorFhirUser"))) {
      return false;
    }

    if (!matchesEnum(query.actions(), text(row, "Action"))
        || !matchesEnum(query.outcomes(), text(row, "Outcome"))
        || !matchesEnum(query.purposes(), text(row, "PurposeOfUse"))) {
      return false;
    }

    if (position != null) {
      int timeOrder = time.compareTo(position.occurredAt());

      if (timeOrder > 0 || (timeOrder == 0 && id.compareTo(position.eventId().toString()) >= 0)) {
        return false;
      }
    }

    return true;
  }

  private static boolean matchesEnum(Set<String> values, String actual) {

    return values.isEmpty() || values.contains(actual);
  }

  static List<Map<String, Object>> page(
      List<Map<String, Object>> rows, AuditQuery query, AuditQueryCursor.Position position) {

    var sorted = rows.stream().filter(row -> matches(row, query, position)).sorted(ORDER).toList();

    Set<String> seen = new HashSet<>();
    List<Map<String, Object>> result = new ArrayList<>();

    for (var row : sorted) {
      if (seen.add(eventId(row))) {
        result.add(row);
      }

      if (result.size() == query.limit() + 1) {
        break;
      }
    }

    return List.copyOf(result);
  }
}
