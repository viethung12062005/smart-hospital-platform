package org.shp.scheduling.api;

import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Iterator;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.hl7.fhir.r4.model.Parameters;
import org.hl7.fhir.r4.model.Parameters.ParametersParameterComponent;
import org.hl7.fhir.r4.model.Reference;
import org.shp.events.CloudEvents;
import org.shp.fhir.FhirJson;
import org.shp.web.errors.ShpException;
import org.shp.web.idempotency.IdempotencyKeys;
import tools.jackson.databind.JsonNode;

/**
 * The parsed body of {@code POST /fhir/Appointment/$reschedule} (08 §4, S15). Accepts either {@code
 * { "slot": Reference(Slot), "comment"? }} or a FHIR {@code Parameters} resource with {@code slot}
 * and optional {@code comment}.
 *
 * @param slotId the target slot UUID
 * @param comment optional note of at most 500 characters
 * @param hash SHA-256 of the canonicalized body, the Idempotency-Key request hash
 */
record RescheduleRequest(UUID slotId, String comment, byte[] hash) {
  static final int MAX_BODY_BYTES = 16 * 1024;
  static final int MAX_COMMENT = 500;

  private static final Set<String> PLAIN_KEYS = Set.of("slot", "comment");
  private static final Set<String> SLOT_REF_KEYS = Set.of("reference", "display");
  private static final Set<String> PARAM_NAMES = Set.of("slot", "comment");
  private static final Pattern SLOT_REF_PATTERN =
      Pattern.compile(
          "^Slot/([0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12})$");

  static RescheduleRequest from(HttpServletRequest req) {
    return parse(readBody(req));
  }

  static RescheduleRequest parse(byte[] body) {
    String json = new String(body, StandardCharsets.UTF_8);
    JsonNode root;
    try {
      root = CloudEvents.JSON.readTree(json);
    } catch (RuntimeException e) {
      throw new ShpException("validation-failed");
    }
    if (!root.isObject()) {
      throw new ShpException("validation-failed");
    }
    if (root.has("resourceType")) {
      return parseParameters(json, body);
    }
    return parsePlainObject(root, body);
  }

  private static RescheduleRequest parsePlainObject(JsonNode root, byte[] body) {
    Iterator<String> names = root.propertyNames().iterator();
    while (names.hasNext()) {
      if (!PLAIN_KEYS.contains(names.next())) {
        throw new ShpException("validation-failed");
      }
    }
    JsonNode slotNode = root.get("slot");
    if (slotNode == null || !slotNode.isObject()) {
      throw new ShpException("validation-failed");
    }
    Iterator<String> slotKeys = slotNode.propertyNames().iterator();
    while (slotKeys.hasNext()) {
      String k = slotKeys.next();
      if (!SLOT_REF_KEYS.contains(k)) {
        throw new ShpException("validation-failed");
      }
      if ("display".equals(k) && !slotNode.get(k).isString()) {
        throw new ShpException("validation-failed");
      }
    }
    JsonNode refNode = slotNode.get("reference");
    if (refNode == null || !refNode.isString()) {
      throw new ShpException("validation-failed");
    }
    UUID slotId = parseSlotReference(refNode.asString());

    String comment = null;
    if (root.has("comment") && !root.get("comment").isNull()) {
      JsonNode commentNode = root.get("comment");
      if (!commentNode.isString()) {
        throw new ShpException("validation-failed");
      }
      comment = commentNode.asString();
      if (comment.length() > MAX_COMMENT) {
        throw new ShpException("validation-failed");
      }
    }
    return new RescheduleRequest(slotId, comment, IdempotencyKeys.hashBody(body));
  }

  private static RescheduleRequest parseParameters(String json, byte[] body) {
    Parameters params;
    try {
      params = FhirJson.parse(json, Parameters.class);
    } catch (RuntimeException e) {
      throw new ShpException("validation-failed");
    }
    UUID slotId = null;
    String comment = null;
    Set<String> seen = new HashSet<>();
    for (ParametersParameterComponent p : params.getParameter()) {
      String name = p.getName();
      if (name == null
          || !PARAM_NAMES.contains(name)
          || !seen.add(name)
          || p.hasPart()
          || p.hasResource()) {
        throw new ShpException("validation-failed");
      }
      if ("slot".equals(name)) {
        if (!(p.getValue() instanceof Reference r) || r.getReference() == null) {
          throw new ShpException("validation-failed");
        }
        slotId = parseSlotReference(r.getReference());
      } else {
        if (p.getValue() == null || !"string".equals(p.getValue().fhirType())) {
          throw new ShpException("validation-failed");
        }
        comment = p.getValue().primitiveValue();
        if (comment == null || comment.length() > MAX_COMMENT) {
          throw new ShpException("validation-failed");
        }
      }
    }
    if (slotId == null) {
      throw new ShpException("validation-failed");
    }
    return new RescheduleRequest(slotId, comment, IdempotencyKeys.hashBody(body));
  }

  private static UUID parseSlotReference(String ref) {
    Matcher m = SLOT_REF_PATTERN.matcher(ref);
    if (!m.matches()) {
      throw new ShpException("validation-failed");
    }
    return UUID.fromString(m.group(1));
  }

  private static byte[] readBody(HttpServletRequest req) {
    try (InputStream in = req.getInputStream()) {
      byte[] body = in.readNBytes(MAX_BODY_BYTES + 1);
      if (body.length == 0 || body.length > MAX_BODY_BYTES) {
        throw new ShpException("validation-failed");
      }
      return body;
    } catch (IOException e) {
      throw new ShpException("validation-failed");
    }
  }
}
