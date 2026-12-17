package org.shp.clinical.app;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.Date;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.bson.Document;
import org.shp.web.errors.ShpException;
import org.springframework.stereotype.Service;

/**
 * 09 C19: the chronological timeline of a patient, merged from encounters, observations,
 * conditions, allergies (four Mongo queries run in parallel) and the document service (300 ms
 * timeout, degrades to {@code partial: ["document"]}). Newest first, keyset paged by ({@code time}
 * desc, {@code id} asc).
 */
@Service
public class TimelineService {
  public static final Set<String> TYPES =
      Set.of("encounter", "observation", "condition", "allergy", "document");
  public static final int MAX_LIMIT = 50;
  public static final int DEFAULT_LIMIT = 20;
  static final Duration DOCUMENT_TIMEOUT = Duration.ofMillis(300);

  /** Upper bound of the rows read from each collection for one request. */
  private static final int SOURCE_CAP = 1_000;

  private static final ExecutorService POOL = Executors.newVirtualThreadPerTaskExecutor();

  /** One timeline entry. {@code practitionerId} is only set for encounters. */
  public record Item(
      Instant time,
      String type,
      String id,
      String title,
      String summary,
      String practitionerId,
      String ref) {}

  /** A page: {@code partial} lists the sources that could not be read. */
  public record Page(List<Item> items, String nextCursor, List<String> partial) {}

  private final Encounters encounters;
  private final Observations observations;
  private final Conditions conditions;
  private final Allergies allergies;
  private final TimelineDocuments documents;

  public TimelineService(
      Encounters encounters,
      Observations observations,
      Conditions conditions,
      Allergies allergies,
      TimelineDocuments documents) {
    this.encounters = encounters;
    this.observations = observations;
    this.conditions = conditions;
    this.allergies = allergies;
    this.documents = documents;
  }

  /** Parses the {@code types} parameter; null or blank means every type (400 on an unknown one). */
  public static Set<String> parseTypes(String raw) {
    if (raw == null || raw.isBlank()) {
      return TYPES;
    }
    Set<String> out = new LinkedHashSet<>();
    for (String t : raw.split(",", -1)) {
      String type = t.strip();
      if (!TYPES.contains(type)) {
        throw new ShpException(
            "validation-failed", "types must be a list of " + String.join(", ", TYPES) + ".");
      }
      out.add(type);
    }
    return out;
  }

  public Page timeline(
      String patientId, Set<String> types, Instant from, Instant to, int limit, String cursor) {
    Cursor after = cursor == null || cursor.isBlank() ? null : Cursor.decode(cursor);

    var enc = start(types, "encounter", () -> encounterItems(patientId));
    var obs = start(types, "observation", () -> observationItems(patientId));
    var con = start(types, "condition", () -> conditionItems(patientId));
    var alg = start(types, "allergy", () -> allergyItems(patientId));
    var doc =
        start(
            types,
            "document",
            () ->
                documents.list(patientId, SOURCE_CAP).stream()
                    .filter(d -> d.uploadedAt() != null && d.id() != null)
                    .map(d ->
                        new Item(
                            d.uploadedAt(),
                            "document",
                            d.id(),
                            d.title(),
                            d.summary(),
                            null,
                            "DocumentReference/" + d.id()))
                    .toList());

    List<Item> all = new ArrayList<>();
    for (var f : List.of(enc, obs, con, alg)) {
      all.addAll(f.join());
    }
    List<String> partial = new ArrayList<>();
    try {
      all.addAll(doc.get(DOCUMENT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS));
    } catch (Exception e) {
      doc.cancel(true);
      partial.add("document"); // controlled degradation: never log the cause (may carry data)
    }

    Comparator<Item> order = Comparator.comparing(Item::time).reversed().thenComparing(Item::id);
    List<Item> page =
        all.stream()
            .filter(i -> from == null || !i.time().isBefore(from))
            .filter(i -> to == null || !i.time().isAfter(to))
            .filter(i -> after == null || after.precedes(i))
            .sorted(order)
            .limit((long) limit + 1)
            .toList();
    String next = null;
    if (page.size() > limit) {
      page = page.subList(0, limit);
      next = Cursor.encode(page.get(limit - 1));
    }
    return new Page(page, next, partial);
  }

  private static CompletableFuture<List<Item>> start(
      Set<String> types, String type, Supplier<List<Item>> source) {
    if (!types.contains(type)) {
      return CompletableFuture.completedFuture(List.of());
    }
    return CompletableFuture.supplyAsync(source, POOL);
  }

  private List<Item> encounterItems(String patientId) {
    return encounters.byPatient(patientId, null, SOURCE_CAP).stream()
        .map(s -> {
          Document r = s.resource();
          Document search = s.search();
          Instant at = instant(search, "periodStart");
          if (at == null) {
            return null;
          }
          String specialty = search.getString("serviceType");
          String reason = firstText(r, "reasonCode");
          return new Item(
              at,
              "encounter",
              s.id(),
              specialty == null ? "Visit" : "Visit: " + specialty,
              reason != null ? reason : search.getString("status"),
              search.getString("practitionerId"),
              "Encounter/" + s.id());
        })
        .filter(java.util.Objects::nonNull)
        .toList();
  }

  private List<Item> observationItems(String patientId) {
    return observations.byPatient(patientId, null, null, null, SOURCE_CAP).stream()
        .map(s -> {
          Instant at = instant(s.search(), "effective");
          if (at == null) {
            return null;
          }
          return new Item(
              at,
              "observation",
              s.id(),
              codeText(s.resource()),
              quantity(s.resource()),
              null,
              "Observation/" + s.id());
        })
        .filter(java.util.Objects::nonNull)
        .toList();
  }

  private List<Item> conditionItems(String patientId) {
    return conditions.byPatient(patientId, SOURCE_CAP).stream()
        .map(s -> {
          Instant at = instant(s.search(), "recordedDate");
          if (at == null) {
            return null;
          }
          return new Item(
              at,
              "condition",
              s.id(),
              codeText(s.resource()),
              s.search().getString("clinicalStatus"),
              null,
              "Condition/" + s.id());
        })
        .filter(java.util.Objects::nonNull)
        .toList();
  }

  private List<Item> allergyItems(String patientId) {
    return allergies.byPatient(patientId, SOURCE_CAP).stream()
        .map(s -> {
          Instant at = instant(s.search(), "recordedDate");
          if (at == null) {
            return null;
          }
          return new Item(
              at,
              "allergy",
              s.id(),
              codeText(s.resource()),
              s.search().getString("criticality"),
              null,
              "AllergyIntolerance/" + s.id());
        })
        .filter(java.util.Objects::nonNull)
        .toList();
  }

  private static Instant instant(Document search, String field) {
    Object v = search == null ? null : search.get(field);
    return v instanceof Date d ? d.toInstant() : null;
  }

  /** {@code code.text}, else the first coding's display, else its code. */
  @SuppressWarnings("unchecked")
  private static String codeText(Document resource) {
    Object code = resource == null ? null : resource.get("code");
    if (!(code instanceof Document c)) {
      return null;
    }
    if (c.getString("text") != null) {
      return c.getString("text");
    }
    Object codings = c.get("coding");
    if (codings instanceof List<?> l && !l.isEmpty() && l.get(0) instanceof Document first) {
      return first.getString("display") != null
          ? first.getString("display")
          : first.getString("code");
    }
    return null;
  }

  private static String quantity(Document resource) {
    Object q = resource == null ? null : resource.get("valueQuantity");
    if (q instanceof Document d && d.get("value") instanceof Number n) {
      String unit = d.getString("unit");
      return unit == null ? n.toString() : n + " " + unit;
    }
    return null;
  }

  private static String firstText(Document resource, String field) {
    Object v = resource == null ? null : resource.get(field);
    if (v instanceof List<?> l && !l.isEmpty() && l.get(0) instanceof Document d) {
      return d.getString("text");
    }
    return null;
  }

  /** Keyset position: ({@code time} desc, {@code id} asc). Opaque base64url, never signed data. */
  record Cursor(long millis, String id) {
    static String encode(Item last) {
      String raw = last.time().toEpochMilli() + "|" + last.id();
      return Base64.getUrlEncoder()
          .withoutPadding()
          .encodeToString(raw.getBytes(StandardCharsets.UTF_8));
    }

    static Cursor decode(String token) {
      try {
        String raw = new String(Base64.getUrlDecoder().decode(token), StandardCharsets.UTF_8);
        int bar = raw.indexOf('|');
        String id = raw.substring(bar + 1);
        if (bar < 1 || !id.matches("^[A-Za-z0-9-]{1,64}$")) {
          throw new IllegalArgumentException();
        }
        return new Cursor(Long.parseLong(raw.substring(0, bar)), id);
      } catch (RuntimeException e) {
        throw new ShpException("validation-failed", "cursor is not a valid timeline cursor.");
      }
    }

    /** Whether {@code i} sorts strictly after this position. */
    boolean precedes(Item i) {
      long t = i.time().toEpochMilli();
      return t < millis || (t == millis && i.id().compareTo(id) > 0);
    }
  }

  /** Used by the controller. */
  public static Optional<Instant> parseInstant(String raw, String name) {
    if (raw == null || raw.isBlank()) {
      return Optional.empty();
    }
    try {
      return Optional.of(Instant.parse(raw));
    } catch (RuntimeException e) {
      try {
        return Optional.of(java.time.OffsetDateTime.parse(raw).toInstant());
      } catch (RuntimeException e2) {
        throw new ShpException("validation-failed", name + " must be an ISO 8601 date-time.");
      }
    }
  }
}
