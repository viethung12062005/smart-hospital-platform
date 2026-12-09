package org.shp.audit.domain;

import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Arrays;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;

/** Validated search criteria for A1 (11-api-notification-audit-ml). */
public record AuditQuery(
    Instant from,
    Instant to,
    UUID patientId,
    String actor,
    Set<String> actions,
    Set<String> outcomes,
    Set<String> purposes,
    int limit,
    String cursor) {

  public static final int DEFAULT_LIMIT = 50;
  public static final int MAX_LIMIT = 200;
  public static final Duration MAX_RANGE = Duration.ofDays(90);

  private static final Set<String> PARAMETERS =
      Set.of(
          "from",
          "to",
          "patientId",
          "actor",
          "action",
          "outcome",
          "purposeOfUse",
          "limit",
          "cursor");

  /** Must equal the action enum of shp.audit.recorded.v1 (checked by AuditQueryTest). */
  static final Set<String> ACTIONS =
      Set.of(
          "read",
          "search",
          "create",
          "update",
          "delete",
          "reschedule",
          "download-url",
          "ai-query",
          "ai-summary",
          "audit-query",
          "break-glass-start",
          "export",
          "login");

  private static final Set<String> OUTCOMES = Set.of("success", "denied", "error");

  private static final Set<String> PURPOSES = Set.of("TREAT", "ETREAT", "HOPERAT", "PATRQT");

  public AuditQuery {
    if (from == null || to == null) {
      throw invalid("from and to are required");
    }

    if (from.isAfter(to)) {
      throw invalid("from must not be after to");
    }

    if (Duration.between(from, to).compareTo(MAX_RANGE) > 0) {
      throw invalid("The query range must not exceed 90 days");
    }

    if (limit < 1 || limit > MAX_LIMIT) {
      throw invalid("limit must be between 1 and 200");
    }

    if (actor != null
        && (actor.isBlank()
            || actor.length() > 256
            || actor.chars().anyMatch(Character::isISOControl))) {
      throw invalid("Invalid actor");
    }

    if (cursor != null && (cursor.isBlank() || cursor.length() > 2048)) {
      throw invalid("Invalid cursor");
    }

    actions = validatedSet(actions, ACTIONS);
    outcomes = validatedSet(outcomes, OUTCOMES);
    purposes = validatedSet(purposes, PURPOSES);
  }

  public static AuditQuery fromParameters(Map<String, String[]> parameters) {

    for (var entry : parameters.entrySet()) {
      if (!PARAMETERS.contains(entry.getKey())) {
        throw new UnsupportedParameterException();
      }

      if (entry.getValue() == null || entry.getValue().length != 1) {
        throw invalid("Repeated query parameter");
      }
    }

    return new AuditQuery(
        parseInstant(value(parameters, "from")),
        parseInstant(value(parameters, "to")),
        parsePatientId(value(parameters, "patientId")),
        value(parameters, "actor"),
        parseEnumList(value(parameters, "action"), ACTIONS),
        parseEnumList(value(parameters, "outcome"), OUTCOMES),
        parseEnumList(value(parameters, "purposeOfUse"), PURPOSES),
        parseLimit(value(parameters, "limit")),
        value(parameters, "cursor"));
  }

  private static String value(Map<String, String[]> parameters, String name) {
    String[] values = parameters.get(name);
    return values == null ? null : values[0];
  }

  private static Instant parseInstant(String value) {
    if (value == null || value.isBlank()) {
      throw invalid("from and to are required");
    }

    try {
      return Instant.parse(value);
    } catch (DateTimeParseException e) {
      throw invalid("Invalid timestamp");
    }
  }

  private static UUID parsePatientId(String value) {
    if (value == null) {
      return null;
    }

    try {
      UUID id = UUID.fromString(value);

      if (!id.toString().equalsIgnoreCase(value)) {
        throw invalid("Invalid patientId");
      }

      return id;
    } catch (IllegalArgumentException e) {
      throw invalid("Invalid patientId");
    }
  }

  private static int parseLimit(String value) {
    if (value == null) {
      return DEFAULT_LIMIT;
    }

    try {
      if (!value.matches("[0-9]{1,3}")) {
        throw invalid("Invalid limit");
      }

      return Integer.parseInt(value);
    } catch (NumberFormatException e) {
      throw invalid("Invalid limit");
    }
  }

  private static Set<String> parseEnumList(String value, Set<String> allowed) {

    if (value == null) {
      return Set.of();
    }

    if (value.isBlank() || value.length() > 512) {
      throw invalid("Invalid enum filter");
    }

    Set<String> values = new TreeSet<>();

    Arrays.stream(value.split(",", -1)).map(String::strip).forEach(values::add);

    return validatedSet(values, allowed);
  }

  private static Set<String> validatedSet(Set<String> values, Set<String> allowed) {

    if (values == null || !allowed.containsAll(values)) {
      throw invalid("Invalid enum filter");
    }

    return Set.copyOf(values);
  }

  private static IllegalArgumentException invalid(String message) {
    return new IllegalArgumentException(message);
  }

  /** Mapped to unsupported-parameter by the API layer. */
  public static final class UnsupportedParameterException extends IllegalArgumentException {

    private static final long serialVersionUID = 1L;

    public UnsupportedParameterException() {
      super("Unsupported query parameter");
    }
  }
}
