package org.shp.audit.infra;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.shp.audit.domain.AuditQuery;
import org.shp.audit.domain.AuditQueryCursor;

class AuditQueryRowsTest {

  private static final String TIME = "2026-11-18T10:15:00Z";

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

  private static AuditQuery query(String name, String value) {
    var values = parameters();

    values.put(name, new String[] {value});

    return AuditQuery.fromParameters(values);
  }

  private static String id(int number) {
    return "00000000-0000-0000-0000-%012d".formatted(number);
  }

  private static Map<String, Object> row(int number, String timestamp) {

    Map<String, Object> row = new LinkedHashMap<>();

    row.put("EventId", id(number));
    row.put("TimeGenerated", timestamp);
    row.put("PatientId", PATIENT);
    row.put("ActorSubject", "synthetic-doctor");
    row.put("ActorFhirUser", "Practitioner/synthetic-doctor");
    row.put("Action", "read");
    row.put("Outcome", "success");
    row.put("PurposeOfUse", "TREAT");

    return row;
  }

  @Test
  void rowsAreOrderedByDescendingTimestamp() {
    var first = row(1, "2026-11-15T00:00:00Z");
    var second = row(2, "2026-11-16T00:00:00Z");
    var third = row(3, "2026-11-17T00:00:00Z");

    assertThat(AuditQueryRows.page(List.of(first, third, second), query(), null))
        .containsExactly(third, second, first);
  }

  @Test
  void equalTimestampsAreOrderedByEventId() {
    var first = row(1, TIME);
    var second = row(2, TIME);
    var third = row(3, TIME);

    assertThat(AuditQueryRows.page(List.of(first, third, second), query(), null))
        .containsExactly(third, second, first);
  }

  @Test
  void duplicateEventsAreReturnedOnlyOnce() {
    var first = row(1, TIME);
    var second = row(2, TIME);

    assertThat(AuditQueryRows.page(List.of(first, first, second, second), query(), null))
        .containsExactly(second, first);
  }

  @Test
  void rowsOutsideTheRequestedRangeAreExcluded() {
    var before = row(1, "2026-10-31T23:59:59Z");
    var inside = row(2, TIME);
    var after = row(3, "2026-12-01T00:00:00Z");

    assertThat(AuditQueryRows.page(List.of(before, inside, after), query(), null))
        .containsExactly(inside);
  }

  @Test
  void bothTimeBoundariesAreIncluded() {
    var from = row(1, "2026-11-01T00:00:00Z");
    var to = row(2, "2026-11-30T00:00:00Z");

    assertThat(AuditQueryRows.page(List.of(from, to), query(), null)).containsExactly(to, from);
  }

  @Test
  void patientFilterExcludesOtherPatients() {
    var matching = row(1, TIME);
    var other = row(2, TIME);

    other.put("PatientId", "00000000-0000-0000-0000-000000000999");

    assertThat(AuditQueryRows.page(List.of(matching, other), query("patientId", PATIENT), null))
        .containsExactly(matching);
  }

  @Test
  void actorCanBeMatchedBySubjectOrFhirUser() {
    var matching = row(1, TIME);

    assertThat(AuditQueryRows.matches(matching, query("actor", "synthetic-doctor"), null)).isTrue();

    assertThat(
            AuditQueryRows.matches(matching, query("actor", "Practitioner/synthetic-doctor"), null))
        .isTrue();

    assertThat(AuditQueryRows.matches(matching, query("actor", "other-actor"), null)).isFalse();
  }

  @Test
  void enumFiltersAreAppliedTogether() {
    var matching = row(1, TIME);
    var wrongAction = row(2, TIME);
    var wrongOutcome = row(3, TIME);
    var wrongPurpose = row(4, TIME);

    wrongAction.put("Action", "create");
    wrongOutcome.put("Outcome", "error");
    wrongPurpose.put("PurposeOfUse", "PATRQT");

    var values = parameters();

    values.put("action", new String[] {"read,search"});
    values.put("outcome", new String[] {"success,denied"});
    values.put("purposeOfUse", new String[] {"TREAT,ETREAT"});

    assertThat(
            AuditQueryRows.page(
                List.of(matching, wrongAction, wrongOutcome, wrongPurpose),
                AuditQuery.fromParameters(values),
                null))
        .containsExactly(matching);
  }

  @Test
  void cursorExcludesNewerRowsAndTheCursorRowItself() {
    var older = row(1, "2026-11-17T00:00:00Z");
    var sameTimestampOlderId = row(2, TIME);
    var cursorRow = row(3, TIME);
    var sameTimestampNewerId = row(4, TIME);
    var newer = row(5, "2026-11-19T00:00:00Z");

    var position = new AuditQueryCursor.Position(Instant.parse(TIME), UUID.fromString(id(3)));

    assertThat(
            AuditQueryRows.page(
                List.of(older, sameTimestampOlderId, cursorRow, sameTimestampNewerId, newer),
                query(),
                position))
        .containsExactly(sameTimestampOlderId, older);
  }

  @Test
  void resultContainsAtMostLimitPlusOneUniqueRows() {
    var first = row(1, TIME);
    var second = row(2, TIME);
    var third = row(3, TIME);
    var fourth = row(4, TIME);

    assertThat(
            AuditQueryRows.page(
                List.of(first, second, third, fourth, fourth), query("limit", "2"), null))
        .containsExactly(fourth, third, second);
  }

  @Test
  void missingOptionalColumnsAreHandled() {
    var row = row(1, TIME);

    row.remove("PatientId");

    assertThat(AuditQueryRows.text(row, "PatientId")).isEmpty();

    assertThat(AuditQueryRows.matches(row, query(), null)).isTrue();

    assertThat(AuditQueryRows.matches(row, query("patientId", PATIENT), null)).isFalse();
  }
}
