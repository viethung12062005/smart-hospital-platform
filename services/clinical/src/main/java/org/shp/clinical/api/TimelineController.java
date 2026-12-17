package org.shp.clinical.api;

import jakarta.servlet.http.HttpServletRequest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.shp.clinical.app.ClinicalReads;
import org.shp.clinical.app.TimelineService;
import org.shp.web.authz.RequireShpAuthz;
import org.shp.web.errors.ShpException;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

/**
 * 09 C19 {@code GET /api/v1/clinical/patients/{id}/timeline}: the patient's encounters,
 * observations, conditions, allergies and documents, newest first. Authorized by the {@code
 * Timeline} rules of the matrix (doctor with care or break-glass, any nurse); every decision, allow
 * or deny, is audited by the shared interceptor (a break-glass read as {@code ETREAT}).
 */
@RestController
public class TimelineController {
  private final TimelineService service;
  private final ClinicalReads reads;

  public TimelineController(TimelineService service, ClinicalReads reads) {
    this.service = service;
    this.reads = reads;
  }

  @GetMapping(
      path = "/api/v1/clinical/patients/{id}/timeline",
      produces = MediaType.APPLICATION_JSON_VALUE)
  @RequireShpAuthz(resource = "Timeline", action = "read", context = "timelineFacts")
  public ResponseEntity<Map<String, Object>> timeline(
      @PathVariable String id, HttpServletRequest req) {
    Set<String> types = TimelineService.parseTypes(single(req, "types"));
    Instant from = TimelineService.parseInstant(single(req, "from"), "from").orElse(null);
    Instant to = TimelineService.parseInstant(single(req, "to"), "to").orElse(null);
    if (from != null && to != null && from.isAfter(to)) {
      throw new ShpException("validation-failed", "from must not be after to.");
    }
    int limit = limit(single(req, "limit"));
    if (reads.patient(id).isEmpty()) {
      throw new ShpException("not-found");
    }
    var page = service.timeline(id, types, from, to, limit, single(req, "cursor"));

    List<Map<String, Object>> items = new ArrayList<>();
    for (var i : page.items()) {
      Map<String, Object> m = new LinkedHashMap<>();
      m.put("time", i.time().toString());
      m.put("type", i.type());
      m.put("id", i.id());
      if (i.title() != null) {
        m.put("title", i.title());
      }
      if (i.summary() != null) {
        m.put("summary", i.summary());
      }
      if (i.practitionerId() != null) {
        m.put("practitioner", Map.of("id", i.practitionerId()));
      }
      m.put("ref", i.ref());
      items.add(m);
    }
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("items", items);
    if (page.nextCursor() != null) {
      body.put("nextCursor", page.nextCursor());
    }
    if (!page.partial().isEmpty()) {
      body.put("partial", page.partial());
    }
    return ResponseEntity.ok(body);
  }

  private static int limit(String raw) {
    if (raw == null || raw.isBlank()) {
      return TimelineService.DEFAULT_LIMIT;
    }
    try {
      int n = Integer.parseInt(raw);
      if (n >= 1 && n <= TimelineService.MAX_LIMIT) {
        return n;
      }
    } catch (NumberFormatException e) {
      // falls through to the 400
    }
    throw new ShpException(
        "validation-failed", "limit must be between 1 and " + TimelineService.MAX_LIMIT + ".");
  }

  private static String single(HttpServletRequest req, String name) {
    String[] v = req.getParameterValues(name);
    if (v == null) {
      return null;
    }
    if (v.length != 1) {
      throw new ShpException("validation-failed", name + " must be given once.");
    }
    return v[0];
  }
}
