package org.shp.audit.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

class AuditQueryTest {

  private static final String FROM = "2026-11-01T00:00:00Z";
  private static final String TO = "2026-11-30T00:00:00Z";

  private Map<String, String[]> parameters() {
    Map<String, String[]> values = new HashMap<>();
    values.put("from", new String[] {FROM});
    values.put("to", new String[] {TO});
    return values;
  }

  private AuditQuery query(String key, String value) {
    var values = parameters();
    values.put(key, new String[] {value});
    return AuditQuery.fromParameters(values);
  }

  @Test
  void aValidRangeUsesTheDefaultLimit() {
    var query = AuditQuery.fromParameters(parameters());

    assertThat(query.limit()).isEqualTo(50);
    assertThat(query.patientId()).isNull();
    assertThat(query.actions()).isEmpty();
    assertThat(query.outcomes()).isEmpty();
    assertThat(query.purposes()).isEmpty();
    assertThat(query.cursor()).isNull();
  }

  @Test
  void fromAndToAreBothRequired() {
    for (String field : new String[] {"from", "to"}) {
      var values = parameters();
      values.remove(field);

      assertThatThrownBy(() -> AuditQuery.fromParameters(values))
          .isInstanceOf(IllegalArgumentException.class);
    }
  }

  @Test
  void invalidTimestampsAreRejected() {
    assertThatThrownBy(() -> query("from", "not-a-timestamp"))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void aReversedRangeIsRejected() {
    assertThatThrownBy(() -> query("from", "2026-12-01T00:00:00Z"))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void exactlyNinetyDaysIsAllowed() {
    var query = query("from", "2026-09-01T00:00:00Z");

    assertThat(Duration.between(query.from(), query.to())).isEqualTo(Duration.ofDays(90));
  }

  @Test
  void moreThanNinetyDaysIsRejected() {
    assertThatThrownBy(() -> query("from", "2026-08-31T23:59:59Z"))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void validLimitsIncludeOneAndTwoHundred() {
    assertThat(query("limit", "1").limit()).isEqualTo(1);
    assertThat(query("limit", "200").limit()).isEqualTo(200);
  }

  @Test
  void invalidLimitsAreRejected() {
    for (String value : new String[] {"0", "-1", "201", "abc", "1.5", ""}) {

      assertThatThrownBy(() -> query("limit", value)).isInstanceOf(IllegalArgumentException.class);
    }
  }

  @Test
  void patientIdMustBeACanonicalUuid() {
    String id = "0192f8a4-6c1e-7b2a-9f00-1a2b3c4d5e01";

    assertThat(query("patientId", id).patientId().toString()).isEqualTo(id);

    assertThatThrownBy(() -> query("patientId", "not-a-uuid"))
        .isInstanceOf(IllegalArgumentException.class);

    assertThatThrownBy(() -> query("patientId", "1-1-1-1-1"))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void actorSupportsSubjectAndFhirReference() {
    assertThat(query("actor", "synthetic-doctor").actor()).isEqualTo("synthetic-doctor");

    assertThat(query("actor", "Practitioner/0192f8a4-6c1e-7b2a-9f00-1a2b3c4d5e02").actor())
        .startsWith("Practitioner/");
  }

  @Test
  void invalidActorValuesAreRejected() {
    for (String value : new String[] {"", " ", "a\nb", "x".repeat(257)}) {
      assertThatThrownBy(() -> query("actor", value)).isInstanceOf(IllegalArgumentException.class);
    }
  }

  @Test
  void commaSeparatedEnumFiltersAreAccepted() {
    var values = parameters();

    values.put("action", new String[] {"read,search,read"});
    values.put("outcome", new String[] {"success,denied"});
    values.put("purposeOfUse", new String[] {"TREAT,ETREAT"});

    var query = AuditQuery.fromParameters(values);

    assertThat(query.actions()).containsExactlyInAnyOrder("read", "search");

    assertThat(query.outcomes()).containsExactlyInAnyOrder("success", "denied");

    assertThat(query.purposes()).containsExactlyInAnyOrder("TREAT", "ETREAT");
  }

  @Test
  void actionFilterMatchesTheRecordedEventActionEnum() throws IOException {
    try (var schema = getClass().getResourceAsStream("/shp/events/audit/recorded.v1.json")) {
      var recorded =
          JsonMapper.builder()
              .build()
              .readTree(schema)
              .at("/properties/action/enum")
              .valueStream()
              .map(node -> node.asString())
              .toList();

      assertThat(recorded).isNotEmpty();
      assertThat(AuditQuery.ACTIONS).containsExactlyInAnyOrderElementsOf(recorded);
    }
  }

  @Test
  void unknownEnumValuesAreRejected() {
    assertThatThrownBy(() -> query("action", "unknown"))
        .isInstanceOf(IllegalArgumentException.class);

    assertThatThrownBy(() -> query("outcome", "allowed"))
        .isInstanceOf(IllegalArgumentException.class);

    assertThatThrownBy(() -> query("purposeOfUse", "UNKNOWN"))
        .isInstanceOf(IllegalArgumentException.class);

    assertThatThrownBy(() -> query("action", "read,")).isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void unsupportedParametersAreRejected() {
    assertThatThrownBy(() -> query("offset", "100"))
        .isInstanceOf(AuditQuery.UnsupportedParameterException.class);
  }

  @Test
  void repeatedParametersAreRejected() {
    var values = parameters();
    values.put("limit", new String[] {"10", "200"});

    assertThatThrownBy(() -> AuditQuery.fromParameters(values))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void excessivelyLongCursorsAreRejected() {
    assertThatThrownBy(() -> query("cursor", "x".repeat(2049)))
        .isInstanceOf(IllegalArgumentException.class);
  }
}
