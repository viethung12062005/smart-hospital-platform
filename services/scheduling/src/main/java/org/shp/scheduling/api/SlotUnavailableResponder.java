package org.shp.scheduling.api;

import io.opentelemetry.api.trace.Span;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import org.shp.events.CloudEvents;
import org.shp.fhir.FhirJson;
import org.shp.scheduling.app.BookingService;
import org.shp.scheduling.domain.SlotUnavailableException;
import org.shp.scheduling.domain.SuggestedSlot;
import org.shp.scheduling.infra.SuggestedSlotRepository;
import org.shp.web.errors.ErrorWriter;

/**
 * Shared 409 {@code slot-unavailable} OperationOutcome writer carrying up to 3 nearest free slots
 * for {@code $book} (S11) and {@code $reschedule} (S15).
 */
final class SlotUnavailableResponder {
  private SlotUnavailableResponder() {}

  static void write(
      SlotUnavailableException ex,
      SuggestedSlotRepository suggestions,
      Clock clock,
      HttpServletRequest req,
      HttpServletResponse res)
      throws IOException {
    Instant now = clock.instant();
    List<SuggestedSlot> nearest =
        suggestions.nearestFree(
            ex.specialty(),
            ex.practitionerId(),
            ex.slotId(),
            now,
            now.plus(BookingService.BOOKING_WINDOW),
            BookingController.SUGGESTIONS);
    String traceId = traceId();
    var issue = new LinkedHashMap<String, Object>();
    issue.put("severity", "error");
    issue.put("code", ex.info().fhirIssueType());
    issue.put(
        "details",
        Map.of(
            "coding",
            List.of(Map.of("system", ErrorWriter.FHIR_ERROR_SYSTEM, "code", ex.info().code()))));
    issue.put("diagnostics", wantsEnglish(req) ? ex.info().messageEn() : ex.info().messageVi());
    var outcome = new LinkedHashMap<String, Object>();
    outcome.put("resourceType", "OperationOutcome");
    if (!nearest.isEmpty()) {
      outcome.put("extension", suggestedSlots(nearest));
    }
    outcome.put("issue", List.of(issue));
    res.setStatus(ex.info().status());
    res.setHeader("X-Request-Id", traceId);
    res.setContentType(FhirJson.MEDIA_TYPE);
    res.setCharacterEncoding("UTF-8");
    res.getWriter().write(CloudEvents.JSON.writeValueAsString(outcome));
  }

  private static String traceId() {
    var ctx = Span.current().getSpanContext();
    return ctx.isValid() ? ctx.getTraceId() : UUID.randomUUID().toString().replace("-", "");
  }

  private static boolean wantsEnglish(HttpServletRequest req) {
    String lang = req.getHeader("Accept-Language");
    return lang != null && lang.toLowerCase(Locale.ROOT).startsWith("en");
  }

  static List<Object> suggestedSlots(List<SuggestedSlot> slots) {
    List<Object> items = new ArrayList<>();
    for (SuggestedSlot s : slots) {
      items.add(
          Map.of(
              "url",
              "slot",
              "extension",
              List.of(
                  Map.of(
                      "url", "reference", "valueReference", Map.of("reference", "Slot/" + s.id())),
                  Map.of(
                      "url",
                      "practitioner",
                      "valueReference",
                      Map.of("reference", "Practitioner/" + s.practitionerId())),
                  Map.of("url", "start", "valueInstant", s.start().toString()),
                  Map.of("url", "end", "valueInstant", s.end().toString()))));
    }
    return List.of(Map.of("url", BookingController.SUGGESTED_SLOTS_URL, "extension", items));
  }
}
