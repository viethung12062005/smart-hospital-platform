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
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.bson.Document;
import org.shp.web.errors.ShpException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.stereotype.Service;

/**
 * 09 C19: the chronological timeline of a patient, merged from encounters, observations,
 * conditions, allergies (four Mongo queries run in parallel) and the document service (300 ms
 * timeout, degrades to {@code partial: ["document"]}). Newest first, keyset paged by ({@code time}
 * desc, {@code id} asc, {@code type} asc).
 */
@Service
public class TimelineService {
  public static final Set<String> TYPES =
      Set.of("encounter", "observation", "condition", "allergy", "document");
  public static final int MAX_LIMIT = 50;
  public static final int DEFAULT_LIMIT = 20;
  static final Duration DOCUMENT_TIMEOUT = Duration.ofMillis(300);

  private static final String ENCOUNTERS_COLLECTION = "encounters";
  private static final String OBSERVATIONS_COLLECTION = "observations";
  private static final String CONDITIONS_COLLECTION = "conditions";
  private static final String ALLERGIES_COLLECTION = "allergy_intolerances";

  /** The fields the {@code to...Item} methods read, over the four collections. */
  private static final String[] ENTRY_FIELDS = {
    "search", "resource.code", "resource.reasonCode", "resource.valueQuantity", "resource.component"
  };

  /** Upper bound of the rows read from the document service (or non-Mongo fallback) per request. */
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

  private final MongoTemplate mongo;
  private final Encounters encounters;
  private final Observations observations;
  private final Conditions conditions;
  private final Allergies allergies;
  private final TimelineDocuments documents;
  private final Duration documentTimeout;

  @Autowired
  public TimelineService(
      MongoTemplate mongo,
      TimelineDocuments documents,
      @Value("${shp.document.timeline-timeout:300ms}") Duration documentTimeout) {
    this.mongo = mongo;
    this.encounters = null;
    this.observations = null;
    this.conditions = null;
    this.allergies = null;
    this.documents = documents;
    this.documentTimeout = documentTimeout != null ? documentTimeout : DOCUMENT_TIMEOUT;
  }

  public TimelineService(
      Encounters encounters,
      Observations observations,
      Conditions conditions,
      Allergies allergies,
      TimelineDocuments documents) {
    this.mongo = null;
    this.encounters = encounters;
    this.observations = observations;
    this.conditions = conditions;
    this.allergies = allergies;
    this.documents = documents;
    this.documentTimeout = DOCUMENT_TIMEOUT;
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
    int fetchLimit = limit + 1;

    var enc =
        start(types, "encounter", () -> encounterItems(patientId, from, to, after, fetchLimit));
    var obs =
        start(types, "observation", () -> observationItems(patientId, from, to, after, fetchLimit));
    var con =
        start(types, "condition", () -> conditionItems(patientId, from, to, after, fetchLimit));
    var alg = start(types, "allergy", () -> allergyItems(patientId, from, to, after, fetchLimit));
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
                        .toList())
            .orTimeout(documentTimeout.toMillis(), TimeUnit.MILLISECONDS);

    List<Item> all = new ArrayList<>();
    for (var f : List.of(enc, obs, con, alg)) {
      all.addAll(f.join());
    }
    List<String> partial = new ArrayList<>();
    try {
      all.addAll(doc.get());
    } catch (Exception e) {
      if (e instanceof InterruptedException) {
        Thread.currentThread().interrupt();
      }
      doc.cancel(true);
      partial.add("document"); // controlled degradation: never log the cause (may carry data)
    }

    Comparator<Item> order =
        Comparator.comparing(Item::time)
            .reversed()
            .thenComparing(Item::id)
            .thenComparing(Item::type);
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

  private List<Item> encounterItems(
      String patientId, Instant from, Instant to, Cursor after, int fetchLimit) {
    if (mongo != null) {
      return queryMongo(
              ENCOUNTERS_COLLECTION,
              "encounter",
              "search.periodStart",
              patientId,
              from,
              to,
              after,
              fetchLimit)
          .stream()
          .map(d ->
              toEncounterItem(
                  d.getString("_id"),
                  d.get("resource", Document.class),
                  d.get("search", Document.class)))
          .filter(Objects::nonNull)
          .toList();
    }
    return encounters.byPatient(patientId, null, SOURCE_CAP).stream()
        .map(s -> toEncounterItem(s.id(), s.resource(), s.search()))
        .filter(Objects::nonNull)
        .toList();
  }

  private static Item toEncounterItem(String id, Document resource, Document search) {
    Instant at = instant(search, "periodStart");
    if (at == null) {
      return null;
    }
    String specialty = search.getString("serviceType");
    String reason = firstText(resource, "reasonCode");
    return new Item(
        at,
        "encounter",
        id,
        specialty == null ? "Visit" : "Visit: " + specialty,
        reason != null ? reason : search.getString("status"),
        search.getString("practitionerId"),
        "Encounter/" + id);
  }

  private List<Item> observationItems(
      String patientId, Instant from, Instant to, Cursor after, int fetchLimit) {
    if (mongo != null) {
      return queryMongo(
              OBSERVATIONS_COLLECTION,
              "observation",
              "search.effective",
              patientId,
              from,
              to,
              after,
              fetchLimit)
          .stream()
          .map(d ->
              toObservationItem(
                  d.getString("_id"),
                  d.get("resource", Document.class),
                  d.get("search", Document.class)))
          .filter(Objects::nonNull)
          .toList();
    }
    return observations.byPatient(patientId, null, null, null, SOURCE_CAP).stream()
        .map(s -> toObservationItem(s.id(), s.resource(), s.search()))
        .filter(Objects::nonNull)
        .toList();
  }

  private static Item toObservationItem(String id, Document resource, Document search) {
    Instant at = instant(search, "effective");
    if (at == null) {
      return null;
    }
    return new Item(
        at, "observation", id, codeText(resource), quantity(resource), null, "Observation/" + id);
  }

  private List<Item> conditionItems(
      String patientId, Instant from, Instant to, Cursor after, int fetchLimit) {
    if (mongo != null) {
      return queryMongo(
              CONDITIONS_COLLECTION,
              "condition",
              "search.recordedDate",
              patientId,
              from,
              to,
              after,
              fetchLimit)
          .stream()
          .map(d ->
              toConditionItem(
                  d.getString("_id"),
                  d.get("resource", Document.class),
                  d.get("search", Document.class)))
          .filter(Objects::nonNull)
          .toList();
    }
    return conditions.byPatient(patientId, SOURCE_CAP).stream()
        .map(s -> toConditionItem(s.id(), s.resource(), s.search()))
        .filter(Objects::nonNull)
        .toList();
  }

  private static Item toConditionItem(String id, Document resource, Document search) {
    Instant at = instant(search, "recordedDate");
    if (at == null) {
      return null;
    }
    return new Item(
        at,
        "condition",
        id,
        codeText(resource),
        search.getString("clinicalStatus"),
        null,
        "Condition/" + id);
  }

  private List<Item> allergyItems(
      String patientId, Instant from, Instant to, Cursor after, int fetchLimit) {
    if (mongo != null) {
      return queryMongo(
              ALLERGIES_COLLECTION,
              "allergy",
              "search.recordedDate",
              patientId,
              from,
              to,
              after,
              fetchLimit)
          .stream()
          .map(d ->
              toAllergyItem(
                  d.getString("_id"),
                  d.get("resource", Document.class),
                  d.get("search", Document.class)))
          .filter(Objects::nonNull)
          .toList();
    }
    return allergies.byPatient(patientId, SOURCE_CAP).stream()
        .map(s -> toAllergyItem(s.id(), s.resource(), s.search()))
        .filter(Objects::nonNull)
        .toList();
  }

  private static Item toAllergyItem(String id, Document resource, Document search) {
    Instant at = instant(search, "recordedDate");
    if (at == null) {
      return null;
    }
    return new Item(
        at,
        "allergy",
        id,
        codeText(resource),
        search.getString("criticality"),
        null,
        "AllergyIntolerance/" + id);
  }

  private List<Document> queryMongo(
      String collection,
      String collectionKind,
      String timeField,
      String patientId,
      Instant from,
      Instant to,
      Cursor after,
      int fetchLimit) {
    List<Criteria> clauses = new ArrayList<>();
    clauses.add(Criteria.where("patientId").is(patientId));
    clauses.add(Criteria.where("deleted").ne(true));
    clauses.add(Criteria.where(timeField).ne(null));
    if (from != null) {
      if (from.getNano() % 1_000_000 == 0) {
        clauses.add(Criteria.where(timeField).gte(Date.from(from)));
      } else {
        clauses.add(Criteria.where(timeField).gt(Date.from(from)));
      }
    }
    if (to != null) {
      clauses.add(Criteria.where(timeField).lte(Date.from(to)));
    }
    if (after != null) {
      Date cursorTime = Date.from(after.timestamp());
      if (after.timestamp().getNano() % 1_000_000 != 0) {
        // MongoDB BSON Date has millisecond precision; any stored Date <= floor_ms(timestamp) is
        // strictly before a sub-millisecond cursor timestamp.
        clauses.add(Criteria.where(timeField).lte(cursorTime));
      } else if (after.kind() != null && collectionKind.compareTo(after.kind()) > 0) {
        clauses.add(
            new Criteria()
                .orOperator(
                    Criteria.where(timeField).lt(cursorTime),
                    Criteria.where(timeField).is(cursorTime).and("_id").gte(after.id())));
      } else {
        clauses.add(
            new Criteria()
                .orOperator(
                    Criteria.where(timeField).lt(cursorTime),
                    Criteria.where(timeField).is(cursorTime).and("_id").gt(after.id())));
      }
    }
    Query q =
        Query.query(new Criteria().andOperator(clauses.toArray(Criteria[]::new)))
            .with(Sort.by(Sort.Direction.DESC, timeField).and(Sort.by(Sort.Direction.ASC, "_id")))
            .limit(fetchLimit);
    // only what an entry shows: a visit note can be many times larger than the rest of the document
    q.fields().include(ENTRY_FIELDS);
    return mongo.find(q, Document.class, collection);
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
    if (resource == null) {
      return null;
    }
    Document direct = quantityDoc(resource.get("valueQuantity"));
    if (direct != null) {
      return formatQuantity(direct);
    }
    if (!(resource.get("component") instanceof List<?> components) || components.isEmpty()) {
      return null;
    }
    Document systolic = null;
    Document diastolic = null;
    List<String> formatted = new ArrayList<>();
    for (Object item : components) {
      if (!(item instanceof Document comp)) {
        continue;
      }
      Document q = quantityDoc(comp.get("valueQuantity"));
      if (q == null) {
        continue;
      }
      formatted.add(formatQuantity(q));
      if (hasCoding(comp, "8480-6")) {
        systolic = q;
      } else if (hasCoding(comp, "8462-4")) {
        diastolic = q;
      }
    }
    if (systolic != null && diastolic != null && formatted.size() == 2) {
      String unit = systolic.getString("unit");
      if (Objects.equals(unit, diastolic.getString("unit"))) {
        String pair = systolic.get("value") + "/" + diastolic.get("value");
        return unit == null ? pair : pair + " " + unit;
      }
      return formatQuantity(systolic) + " / " + formatQuantity(diastolic);
    }
    return formatted.isEmpty() ? null : String.join(" / ", formatted);
  }

  private static Document quantityDoc(Object q) {
    return q instanceof Document d && d.get("value") instanceof Number ? d : null;
  }

  private static String formatQuantity(Document d) {
    Number n = (Number) d.get("value");
    String unit = d.getString("unit");
    return unit == null ? n.toString() : n + " " + unit;
  }

  private static boolean hasCoding(Document component, String targetCode) {
    if (!(component.get("code") instanceof Document code)
        || !(code.get("coding") instanceof List<?> codings)) {
      return false;
    }
    for (Object item : codings) {
      if (item instanceof Document coding && targetCode.equals(coding.getString("code"))) {
        return true;
      }
    }
    return false;
  }

  private static String firstText(Document resource, String field) {
    Object v = resource == null ? null : resource.get(field);
    if (v instanceof List<?> l && !l.isEmpty() && l.get(0) instanceof Document d) {
      return d.getString("text");
    }
    return null;
  }

  /**
   * Keyset position: ({@code time} desc, {@code id} asc, {@code kind} asc). Opaque base64url, never
   * signed data.
   */
  record Cursor(Instant timestamp, String kind, String id) {
    private static final Instant MIN_TIMESTAMP = Instant.parse("1900-01-01T00:00:00Z");
    private static final Instant MAX_TIMESTAMP = Instant.parse("9999-12-31T23:59:59.999Z");

    static String encode(Item last) {
      String raw = last.time().toString() + "|" + last.type() + "|" + last.id();
      return Base64.getUrlEncoder()
          .withoutPadding()
          .encodeToString(raw.getBytes(StandardCharsets.UTF_8));
    }

    static Cursor decode(String token) {
      try {
        String raw = new String(Base64.getUrlDecoder().decode(token), StandardCharsets.UTF_8);
        String[] parts = raw.split("\\|", -1);
        final Instant timestamp;
        final String kind;
        final String id;
        if (parts.length == 3) {
          timestamp = Instant.parse(parts[0]);
          kind = parts[1];
          id = parts[2];
          if (!TYPES.contains(kind)) {
            throw new IllegalArgumentException();
          }
        } else if (parts.length == 2) {
          timestamp = Instant.ofEpochMilli(Long.parseLong(parts[0]));
          kind = null;
          id = parts[1];
        } else {
          throw new IllegalArgumentException();
        }
        if (timestamp.isBefore(MIN_TIMESTAMP)
            || timestamp.isAfter(MAX_TIMESTAMP)
            || !id.matches("^[A-Za-z0-9-]{1,64}$")) {
          throw new IllegalArgumentException();
        }
        return new Cursor(timestamp, kind, id);
      } catch (RuntimeException e) {
        throw new ShpException("validation-failed", "cursor is not a valid timeline cursor.");
      }
    }

    /** Whether {@code i} sorts strictly after this position. */
    boolean precedes(Item i) {
      int cmpTime = i.time().compareTo(timestamp);
      if (cmpTime != 0) {
        return cmpTime < 0;
      }
      int cmpId = i.id().compareTo(id);
      if (cmpId != 0) {
        return cmpId > 0;
      }
      if (kind == null) {
        return false;
      }
      return i.type().compareTo(kind) > 0;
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
