package org.shp.audit.infra;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.shp.audit.domain.AuditQuery;
import org.shp.audit.domain.AuditQueryCursor;

class AuditQueryExpressionsTest {

  private static final String PATIENT = "0192f8a4-6c1e-7b2a-9f00-1a2b3c4d5e02";

  private static Map<String, String[]> parameters() {
    Map<String, String[]> values = new HashMap<>();

    values.put("from", new String[] {"2026-11-01T00:00:00Z"});
    values.put("to", new String[] {"2026-11-30T00:00:00Z"});

    return values;
  }

  private static AuditQuery query() {
    return AuditQuery.fromParameters(parameters());
  }

  private static AuditQuery allFilters() {
    var values = parameters();

    values.put("patientId", new String[] {PATIENT});
    values.put("actor", new String[] {"synthetic-doctor"});
    values.put("action", new String[] {"read,search"});
    values.put("outcome", new String[] {"success"});
    values.put("purposeOfUse", new String[] {"TREAT,ETREAT"});
    values.put("limit", new String[] {"20"});

    return AuditQuery.fromParameters(values);
  }

  @Test
  void defaultKqlUsesTheAuditTableAndTimeRange() {
    String expression = AuditQueryExpressions.kql(query(), null);

    assertThat(expression)
        .startsWith("SHPAudit_CL")
        .contains(
            "TimeGenerated >= datetime(2026-11-01T00:00:00Z)",
            "TimeGenerated <= datetime(2026-11-30T00:00:00Z)",
            "summarize arg_max(TimeGenerated, *) by EventId",
            "order by TimeGenerated desc, EventId desc")
        .endsWith(" | take 51");
  }

  @Test
  void kqlContainsAllRequestedFilters() {
    String expression = AuditQueryExpressions.kql(allFilters(), null);

    assertThat(expression)
        .contains(
            "PatientId == \"" + PATIENT + "\"",
            "ActorSubject == \"synthetic-doctor\"",
            "ActorFhirUser == \"synthetic-doctor\"",
            "Action in (\"read\", \"search\")",
            "Outcome in (\"success\")",
            "PurposeOfUse in (\"ETREAT\", \"TREAT\")")
        .endsWith(" | take 21");
  }

  @Test
  void kqlUsesTimestampAndEventIdForKeysetPagination() {
    var eventId = UUID.fromString("00000000-0000-0000-0000-000000000001");

    var position = new AuditQueryCursor.Position(Instant.parse("2026-11-18T10:15:00Z"), eventId);

    String expression = AuditQueryExpressions.kql(query(), position);

    assertThat(expression)
        .contains(
            "TimeGenerated < datetime(2026-11-18T10:15:00Z)",
            "TimeGenerated == datetime(2026-11-18T10:15:00Z)",
            "strcmp(EventId, \"" + eventId + "\") < 0");
  }

  @Test
  void defaultLogqlSelectsOnlyTheAuditStream() {
    assertThat(AuditQueryExpressions.logql(query()))
        .isEqualTo("{job=\"shp-audit\"} | json | __error__=\"\"");
  }

  @Test
  void logqlContainsAllRequestedFilters() {
    String expression = AuditQueryExpressions.logql(allFilters());

    assertThat(expression)
        .contains(
            "PatientId = \"" + PATIENT + "\"",
            "ActorSubject = \"synthetic-doctor\"",
            "ActorFhirUser = \"synthetic-doctor\"",
            "Action = \"read\" or Action = \"search\"",
            "Outcome = \"success\"",
            "PurposeOfUse = \"ETREAT\" or PurposeOfUse = \"TREAT\"");
  }

  @Test
  void stringLiteralsEscapeQuotesAndBackslashes() {
    String value = "synthetic\"actor\\demo";

    assertThat(AuditQueryExpressions.literal(value)).isEqualTo("\"synthetic\\\"actor\\\\demo\"");
  }
}
