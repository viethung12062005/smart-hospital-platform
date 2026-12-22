package org.shp.audit.domain;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Opaque keyset cursor for {@code patient_access_log} ordered by {@code occurredAt DESC, _id DESC}.
 */
public record PatientAccessLogCursor(Instant occurredAt, String eventId) {

  private static final int MAX_ENCODED_LENGTH = 2048;

  /** Bounds that every BSON date can hold; {@code Date.from} overflows far outside them. */
  private static final Instant MIN_TIME = Instant.EPOCH;

  private static final Instant MAX_TIME = Instant.parse("9999-12-31T23:59:59Z");
  private static final Pattern EVENT_ID = Pattern.compile("^[A-Za-z0-9-]{1,64}$");
  private static final JsonMapper JSON = JsonMapper.builder().build();

  public String encode() {
    String json =
        JSON.writeValueAsString(Map.of("occurredAt", occurredAt.toString(), "eventId", eventId));
    return Base64.getUrlEncoder()
        .withoutPadding()
        .encodeToString(json.getBytes(StandardCharsets.UTF_8));
  }

  public static PatientAccessLogCursor decode(String raw) {
    if (raw == null || raw.isBlank() || raw.length() > MAX_ENCODED_LENGTH) {
      throw new IllegalArgumentException("cursor is invalid.");
    }
    try {
      byte[] bytes = Base64.getUrlDecoder().decode(raw);
      JsonNode node = JSON.readTree(bytes);
      if (!node.isObject()) {
        throw new IllegalArgumentException("cursor is invalid.");
      }
      String occurredAtRaw = node.path("occurredAt").asString("");
      String eventId = node.path("eventId").asString("");
      Instant occurredAt = Instant.parse(occurredAtRaw);
      if (occurredAt.isBefore(MIN_TIME)
          || occurredAt.isAfter(MAX_TIME)
          || !EVENT_ID.matcher(eventId).matches()) {
        throw new IllegalArgumentException("cursor is invalid.");
      }
      return new PatientAccessLogCursor(occurredAt, eventId);
    } catch (RuntimeException e) {
      throw new IllegalArgumentException("cursor is invalid.");
    }
  }
}
