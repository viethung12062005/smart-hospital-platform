package org.shp.audit.infra;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class AuditCsvWriterTest {

  private static final JsonMapper JSON = JsonMapper.builder().build();

  private final AuditCsvWriter writer = new AuditCsvWriter();

  private static final String REASON = "Synthetic emergency access";

  private static JsonNode record() {

    return JSON.readTree(
        """
        {
          "eventId": "00000000-0000-0000-0000-000000000001",
          "occurredAt": "2026-11-18T10:15:00Z",
          "service": "clinical",
          "action": "read",
          "outcome": "success",
          "actor": {
            "subject": "synthetic-doctor",
            "role": "doctor",
            "fhirUser": "Practitioner/synthetic-doctor"
          },
          "patientId": "0192f8a4-6c1e-7b2a-9f00-1a2b3c4d5e02",
          "resource": "Patient",
          "purposeOfUse": "ETREAT",
          "reason": "Synthetic emergency access",
          "traceId": "synthetic-trace",
          "client": {
            "ip": "10.1.2.x"
          },
          "clinicalContent": "must-not-be-exported"
        }
        """);
  }

  private String csv(List<JsonNode> records, boolean hideReason) {

    return new String(writer.write(records, hideReason), StandardCharsets.UTF_8);
  }

  @Test
  void dpoCsvIncludesReason() {

    String result = csv(List.of(record()), false);

    assertThat(result).contains("\"reason\"").contains(REASON);
  }

  @Test
  void adminCsvOmitsReasonColumnAndValue() {

    String result = csv(List.of(record()), true);

    assertThat(result).doesNotContain("\"reason\"").doesNotContain(REASON);
  }

  @Test
  void exportsOnlyAllowlistedFields() {

    String result = csv(List.of(record()), false);

    assertThat(result).doesNotContain("clinicalContent").doesNotContain("must-not-be-exported");
  }

  @Test
  void includesNestedActorAndClientFields() {

    String result = csv(List.of(record()), false);

    assertThat(result)
        .contains("actor.subject")
        .contains("synthetic-doctor")
        .contains("client.ip")
        .contains("10.1.2.x");
  }

  @Test
  void emptyExportContainsOnlyHeader() {

    String result = csv(List.of(), false);

    assertThat(result.lines()).hasSize(1);
    assertThat(result).contains("\"eventId\"");
  }

  @Test
  void exportsUtf8VietnameseText() {

    JsonNode node =
        JSON.readTree(
            """
            {"reason":"Báo cáo kiểm toán"}
            """);

    assertThat(csv(List.of(node), false)).contains("Báo cáo kiểm toán");
  }

  @Test
  void nullAndMissingFieldsBecomeEmptyCells() {

    JsonNode node =
        JSON.readTree(
            """
            {"patientId":null}
            """);

    assertThat(csv(List.of(node), false)).contains("\"\"");
  }

  @Test
  void escapesComma() {

    assertThat(AuditCsvWriter.escape("one,two")).isEqualTo("\"one,two\"");
  }

  @Test
  void escapesDoubleQuote() {

    assertThat(AuditCsvWriter.escape("a\"b")).isEqualTo("\"a\"\"b\"");
  }

  @Test
  void escapesEmbeddedNewline() {

    assertThat(AuditCsvWriter.escape("a\nb")).isEqualTo("\"a\nb\"");
  }

  @Test
  void neutralizesEqualsFormula() {

    assertThat(AuditCsvWriter.escape("=1+1")).isEqualTo("\"'=1+1\"");
  }

  @Test
  void neutralizesPlusFormula() {

    assertThat(AuditCsvWriter.escape("+1+1")).isEqualTo("\"'+1+1\"");
  }

  @Test
  void neutralizesMinusFormula() {

    assertThat(AuditCsvWriter.escape("-1+1")).isEqualTo("\"'-1+1\"");
  }

  @Test
  void neutralizesAtFormula() {

    assertThat(AuditCsvWriter.escape("@SUM(A1:A2)")).isEqualTo("\"'@SUM(A1:A2)\"");
  }

  @Test
  void neutralizesFormulaAfterWhitespace() {

    assertThat(AuditCsvWriter.escape("  =1+1")).isEqualTo("\"'  =1+1\"");
  }

  @Test
  void neutralizesLeadingTab() {

    assertThat(AuditCsvWriter.escape("\t=1+1")).isEqualTo("\"'\t=1+1\"");
  }

  @Test
  void handlesNullCell() {

    assertThat(AuditCsvWriter.escape(null)).isEqualTo("\"\"");
  }

  @Test
  void rejectsMoreThan100000Records() {

    var records = Collections.nCopies(100_001, record());

    assertThatThrownBy(() -> writer.write(records, false))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void rejectsUnexpectedStructuredField() {

    var node =
        JSON.readTree(
            """
            {"service":{"unexpected":"value"}}
            """);

    assertThatThrownBy(() -> writer.write(List.of(node), false))
        .isInstanceOf(IllegalArgumentException.class);
  }
}
