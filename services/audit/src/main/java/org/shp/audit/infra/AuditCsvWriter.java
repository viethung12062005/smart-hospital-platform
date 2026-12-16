package org.shp.audit.infra;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.shp.audit.domain.AuditExportRequest;
import tools.jackson.databind.JsonNode;

/** Creates a UTF-8 CSV containing only permitted audit metadata. */
public final class AuditCsvWriter {

  private static final List<String> COLUMNS =
      List.of(
          "eventId",
          "occurredAt",
          "service",
          "action",
          "outcome",
          "actor.subject",
          "actor.role",
          "actor.fhirUser",
          "onBehalfOf",
          "relationship",
          "patientId",
          "resource",
          "purposeOfUse",
          "reason",
          "traceId",
          "client.ip",
          "client.userAgent");

  public byte[] write(List<JsonNode> records, boolean hideReason) {

    if (records.size() > AuditExportRequest.MAX_ROWS) {
      throw new IllegalArgumentException("Too many audit records");
    }

    List<String> columns =
        COLUMNS.stream().filter(column -> !hideReason || !"reason".equals(column)).toList();

    StringBuilder csv = new StringBuilder();

    appendRow(csv, columns);

    for (JsonNode record : records) {

      List<String> values = new ArrayList<>();

      for (String column : columns) {
        values.add(value(record, column));
      }

      appendRow(csv, values);
    }

    return csv.toString().getBytes(StandardCharsets.UTF_8);
  }

  private static String value(JsonNode record, String path) {

    JsonNode node = record;

    for (String segment : path.split("\\.")) {
      node = node.path(segment);
    }

    if (node.isNull() || node.isMissingNode()) {
      return "";
    }

    if (node.isObject() || node.isArray()) {
      throw new IllegalArgumentException("Unexpected structured audit field");
    }

    return node.asString("");
  }

  private static void appendRow(StringBuilder csv, List<String> values) {

    for (int i = 0; i < values.size(); i++) {

      if (i > 0) {
        csv.append(',');
      }

      csv.append(escape(values.get(i)));
    }

    csv.append("\r\n");
  }

  static String escape(String value) {

    if (value == null) {
      value = "";
    }

    // Spreadsheet applications may execute cells beginning
    // with formula characters, including after whitespace.
    String stripped = value.stripLeading();

    boolean formula = !stripped.isEmpty() && "=+-@＝＋－＠".indexOf(stripped.charAt(0)) >= 0;

    boolean dangerousControl =
        !value.isEmpty()
            && (value.charAt(0) == '\t' || value.charAt(0) == '\r' || value.charAt(0) == '\n');

    if (formula || dangerousControl) {
      value = "'" + value;
    }

    return "\"" + value.replace("\"", "\"\"") + "\"";
  }
}
