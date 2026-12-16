package org.shp.audit.domain;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.TreeSet;
import java.util.UUID;

/** Opaque keyset position bound to the original audit search filters. */
public final class AuditQueryCursor {

  private static final String VERSION = "v1";

  private AuditQueryCursor() {}

  public record Position(Instant occurredAt, UUID eventId) {}

  public static String encode(AuditQuery query, Instant occurredAt, UUID eventId) {

    String payload =
        String.join("|", VERSION, occurredAt.toString(), eventId.toString(), fingerprint(query));

    return Base64.getUrlEncoder()
        .withoutPadding()
        .encodeToString(payload.getBytes(StandardCharsets.UTF_8));
  }

  public static Position decode(AuditQuery query) {
    if (query.cursor() == null) {
      return null;
    }

    try {
      byte[] decoded = Base64.getUrlDecoder().decode(query.cursor());

      String payload = new String(decoded, StandardCharsets.UTF_8);

      String[] parts = payload.split("\\|", -1);

      if (parts.length != 4 || !VERSION.equals(parts[0]) || !fingerprint(query).equals(parts[3])) {
        throw invalid();
      }

      Instant timestamp = Instant.parse(parts[1]);
      UUID eventId = UUID.fromString(parts[2]);

      if (!eventId.toString().equals(parts[2])
          || timestamp.isBefore(query.from())
          || timestamp.isAfter(query.to())) {
        throw invalid();
      }

      return new Position(timestamp, eventId);

    } catch (RuntimeException e) {
      throw invalid();
    }
  }

  private static String fingerprint(AuditQuery query) {
    String canonical =
        String.join(
            "\n",
            query.from().toString(),
            query.to().toString(),
            query.patientId() == null ? "" : query.patientId().toString(),
            query.actor() == null ? "" : query.actor(),
            String.join(",", new TreeSet<>(query.actions())),
            String.join(",", new TreeSet<>(query.outcomes())),
            String.join(",", new TreeSet<>(query.purposes())));

    try {
      byte[] hash =
          MessageDigest.getInstance("SHA-256").digest(canonical.getBytes(StandardCharsets.UTF_8));

      return HexFormat.of().formatHex(hash);

    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 unavailable", e);
    }
  }

  private static IllegalArgumentException invalid() {
    return new IllegalArgumentException("Invalid audit cursor");
  }
}
