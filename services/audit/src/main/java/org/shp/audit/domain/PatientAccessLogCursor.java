package org.shp.audit.domain;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Base64;
import java.util.Map;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Opaque keyset cursor for {@code patient_access_log} ordered by {@code occurredAt DESC, _id DESC}.
 */
public record PatientAccessLogCursor(Instant occurredAt, String eventId) {

  private static final int MAX_ENCODED_LENGTH = 2048;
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
      if (occurredAtRaw.isBlank() || eventId.isBlank()) {
        throw new IllegalArgumentException("cursor is invalid.");
      }
      return new PatientAccessLogCursor(Instant.parse(occurredAtRaw), eventId);
    } catch (IllegalArgumentException | DateTimeParseException e) {
      throw new IllegalArgumentException("cursor is invalid.");
    } catch (RuntimeException e) {
      throw new IllegalArgumentException("cursor is invalid.");
    }
  }
}
