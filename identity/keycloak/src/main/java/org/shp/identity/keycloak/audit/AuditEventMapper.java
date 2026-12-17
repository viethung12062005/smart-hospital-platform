package org.shp.identity.keycloak.audit;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;
import org.keycloak.events.Details;
import org.keycloak.events.Event;
import org.keycloak.events.EventType;
import org.keycloak.events.admin.AdminEvent;
import org.keycloak.events.admin.OperationType;
import org.keycloak.events.admin.ResourceType;

/**
 * Keycloak events to {@code audit.recorded} CloudEvents (contracts/events/audit/recorded.v1). Only
 * ids, the event kind and a masked IP are copied: event details and admin representations hold user
 * names, numbers and credentials and are never read into the record.
 */
final class AuditEventMapper {
  static final String TYPE = "shp.audit.recorded.v1";

  /** Detail set by {@code shp-change-contact} to tell which contact changed. */
  static final String CHANGE_DETAIL = "shp_change";

  private static final String NIL_UUID = "00000000-0000-0000-0000-000000000000";
  private static final Pattern ERROR_CODE = Pattern.compile("^[a-z_]{1,64}$");
  private static final Pattern IPV4 = Pattern.compile("^(\\d{1,3}\\.){3}\\d{1,3}$");

  private record Kind(String action, String outcome, String reason) {}

  /** The signed-in account the record is about: subject and platform role. */
  record Actor(String subject, String role) {}

  Optional<Map<String, Object>> map(Event event, String role, String userAgent) {
    return kind(event)
        .map(kind -> {
          String subject = event.getUserId() == null ? "anonymous" : event.getUserId();
          return envelope(
              event.getTime(),
              kind,
              new Actor(subject, role),
              event.getUserId(),
              event.getIpAddress(),
              userAgent);
        });
  }

  private Optional<Kind> kind(Event event) {
    EventType type = event.getType();
    if (type == null) {
      return Optional.empty();
    }
    Map<String, String> details = event.getDetails() == null ? Map.of() : event.getDetails();
    return Optional.ofNullable(
        switch (type) {
          case LOGIN -> new Kind("login", "success", null);
          case LOGIN_ERROR -> new Kind("login", "denied", errorCode(event.getError()));
          case REGISTER -> new Kind("create", "success", "sign-up");
          case USER_DISABLED_BY_TEMPORARY_LOCKOUT ->
              new Kind("update", "denied", "account-locked-temporary");
          case USER_DISABLED_BY_PERMANENT_LOCKOUT ->
              new Kind("update", "denied", "account-locked-permanent");
          case UPDATE_PASSWORD, RESET_PASSWORD -> new Kind("update", "success", "password-changed");
          case UPDATE_EMAIL -> new Kind("update", "success", "email-changed");
          case UPDATE_PROFILE ->
              new Kind(
                  "update",
                  "success",
                  "phone".equals(details.get(CHANGE_DETAIL))
                          || details.containsKey(Details.PREF_UPDATED + "phoneNumber")
                      ? "phone-changed"
                      : "profile-updated");
          case UPDATE_PASSWORD_ERROR -> new Kind("update", "error", "password-change-failed");
          default -> null;
        });
  }

  /** Admin changes to users and their credentials, groups and roles. */
  Optional<Map<String, Object>> map(AdminEvent event, String role) {
    ResourceType resource = event.getResourceType();
    if (resource != ResourceType.USER
        && resource != ResourceType.GROUP_MEMBERSHIP
        && resource != ResourceType.REALM_ROLE_MAPPING
        && resource != ResourceType.CLIENT_ROLE_MAPPING) {
      return Optional.empty();
    }
    String path = event.getResourcePath() == null ? "" : event.getResourcePath();
    String[] parts = path.split("/");
    String userId = parts.length > 1 && "users".equals(parts[0]) ? parts[1] : null;
    String action =
        resource == ResourceType.USER && event.getOperationType() == OperationType.CREATE
            ? "create"
            : resource == ResourceType.USER && event.getOperationType() == OperationType.DELETE
                ? "delete"
                : "update";
    String reason =
        path.endsWith("/reset-password")
            ? "admin-password-reset"
            : "admin-" + resource.name().toLowerCase(java.util.Locale.ROOT).replace('_', '-');
    var auth = event.getAuthDetails();
    String actor = auth == null || auth.getUserId() == null ? "unknown-admin" : auth.getUserId();
    return Optional.of(
        envelope(
            event.getTime(),
            new Kind(action, event.getError() == null ? "success" : "error", reason),
            new Actor(actor, role),
            userId,
            auth == null ? null : auth.getIpAddress(),
            null));
  }

  private static String errorCode(String error) {
    return error != null && ERROR_CODE.matcher(error).matches() ? error : "failed";
  }

  private static Map<String, Object> envelope(
      long epochMillis, Kind kind, Actor actor, String userId, String ip, String userAgent) {
    String id = UUID.randomUUID().toString();
    String time = Instant.ofEpochMilli(epochMillis).truncatedTo(ChronoUnit.MILLIS).toString();

    Map<String, Object> data = new LinkedHashMap<>();
    data.put("eventId", id);
    data.put("occurredAt", time);
    data.put("service", "keycloak");
    data.put("action", kind.action());
    data.put("outcome", kind.outcome());
    data.put("actor", Map.of("subject", actor.subject(), "role", actor.role()));
    data.put("resource", userId == null ? "User" : "User/" + userId);
    if (kind.reason() != null) {
      data.put("reason", kind.reason());
    }
    Map<String, String> client = new LinkedHashMap<>();
    String masked = maskIp(ip);
    if (masked != null) {
      client.put("ip", masked);
    }
    if (userAgent != null) {
      client.put("userAgent", userAgent.substring(0, Math.min(userAgent.length(), 256)));
    }
    if (!client.isEmpty()) {
      data.put("client", client);
    }

    Map<String, Object> event = new LinkedHashMap<>();
    event.put("specversion", "1.0");
    event.put("id", id);
    event.put("source", "/services/keycloak");
    event.put("type", TYPE);
    event.put("subject", "User/" + uuid(userId));
    event.put("time", time);
    event.put("datacontenttype", "application/json");
    event.put("data", data);
    return event;
  }

  /** The envelope subject must be a UUID: other user id formats are mapped to a name-based one. */
  private static String uuid(String userId) {
    if (userId == null) {
      return NIL_UUID;
    }
    return userId.matches("[0-9a-f-]{36}")
        ? userId
        : UUID.nameUUIDFromBytes(userId.getBytes(StandardCharsets.UTF_8)).toString();
  }

  /** Same masking as the services: last IPv4 octet, or all but the first three IPv6 groups. */
  static String maskIp(String ip) {
    if (ip == null) {
      return null;
    }
    if (IPV4.matcher(ip).matches()) {
      return ip.substring(0, ip.lastIndexOf('.')) + ".x";
    }
    if (ip.contains(":")) {
      String[] groups = ip.split(":");
      StringBuilder out = new StringBuilder();
      for (int i = 0; i < Math.min(3, groups.length) && !groups[i].isEmpty(); i++) {
        out.append(groups[i]).append(':');
      }
      return out.append(":x").toString();
    }
    return null;
  }
}
