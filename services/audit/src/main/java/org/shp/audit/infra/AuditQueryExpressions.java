package org.shp.audit.infra;

import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import org.shp.audit.domain.AuditQuery;
import org.shp.audit.domain.AuditQueryCursor;

/** Builds queries using fixed fields and escaped string literals. */
final class AuditQueryExpressions {

  private AuditQueryExpressions() {}

  static String literal(String value) {
    return AuditRows.toJson(value);
  }

  private static String enumValues(Set<String> values) {
    return new TreeSet<>(values)
        .stream().map(AuditQueryExpressions::literal).collect(Collectors.joining(", "));
  }

  static String kql(AuditQuery query, AuditQueryCursor.Position position) {

    StringBuilder kql = new StringBuilder("SHPAudit_CL");

    kql.append(" | where TimeGenerated >= datetime(")
        .append(query.from())
        .append(") and TimeGenerated <= datetime(")
        .append(query.to())
        .append(")");

    if (query.patientId() != null) {
      kql.append(" | where PatientId == ").append(literal(query.patientId().toString()));
    }

    if (query.actor() != null) {
      String actor = literal(query.actor());

      kql.append(" | where (ActorSubject == ")
          .append(actor)
          .append(" or ActorFhirUser == ")
          .append(actor)
          .append(")");
    }

    appendKqlEnum(kql, "Action", query.actions());
    appendKqlEnum(kql, "Outcome", query.outcomes());
    appendKqlEnum(kql, "PurposeOfUse", query.purposes());

    if (position != null) {
      kql.append(" | where (TimeGenerated < datetime(")
          .append(position.occurredAt())
          .append(") or (TimeGenerated == datetime(")
          .append(position.occurredAt())
          .append(") and strcmp(EventId, ")
          .append(literal(position.eventId().toString()))
          .append(") < 0))");
    }

    kql.append(" | summarize arg_max(TimeGenerated, *) by EventId")
        .append(" | order by TimeGenerated desc, EventId desc")
        .append(" | take ")
        .append(query.limit() + 1);

    return kql.toString();
  }

  private static void appendKqlEnum(StringBuilder kql, String field, Set<String> values) {

    if (!values.isEmpty()) {
      kql.append(" | where ").append(field).append(" in (").append(enumValues(values)).append(")");
    }
  }

  static String logql(AuditQuery query) {
    StringBuilder logql = new StringBuilder("{job=\"shp-audit\"} | json");

    logql.append(" | __error__=\"\"");

    if (query.patientId() != null) {
      logql.append(" | PatientId = ").append(literal(query.patientId().toString()));
    }

    if (query.actor() != null) {
      String actor = literal(query.actor());

      logql
          .append(" | (ActorSubject = ")
          .append(actor)
          .append(" or ActorFhirUser = ")
          .append(actor)
          .append(")");
    }

    appendLogqlEnum(logql, "Action", query.actions());
    appendLogqlEnum(logql, "Outcome", query.outcomes());
    appendLogqlEnum(logql, "PurposeOfUse", query.purposes());

    return logql.toString();
  }

  private static void appendLogqlEnum(StringBuilder logql, String field, Set<String> values) {

    if (!values.isEmpty()) {
      String expression =
          new TreeSet<>(values)
              .stream()
                  .map(value -> field + " = " + literal(value))
                  .collect(Collectors.joining(" or "));

      logql.append(" | (").append(expression).append(")");
    }
  }
}
