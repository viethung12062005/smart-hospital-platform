package org.shp.clinical.api;

import static org.assertj.core.api.Assertions.assertThat;

import com.mongodb.client.MongoCollection;
import com.mongodb.client.model.InsertManyOptions;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.List;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import org.bson.Document;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.shp.clinical.ClinicalApiTestBase;
import org.shp.clinical.app.TimelineDocuments;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;

/**
 * CLN-28 (US-032, NFR-P3): p95 of {@code GET .../timeline} over HTTP on year-1 volume (workload
 * analysis §3: 50,000 patients, about 2.2 million encounters, observations and conditions), read
 * for patients with 50 encounters (TC-NFR-P3). Not part of the normal build; run with {@code
 * -Dtest=TimelineLoadTest -Dshp.load=true}. Results: {@code docs/06-testing/timeline-p95.md}. Fake
 * data only.
 */
@EnabledIfSystemProperty(named = "shp.load", matches = "true")
@Import(TimelineLoadTest.StubDocuments.class)
class TimelineLoadTest extends ClinicalApiTestBase {
  private static final Logger LOG = LoggerFactory.getLogger(TimelineLoadTest.class);
  private static final int PATIENTS = 50_000;
  private static final int HEAVY = 400; // patients with 50 encounters each, the ones read
  private static final int ENCOUNTERS = 220_000;
  private static final int BATCH = 2_000;
  private static final Instant YEAR_END = Instant.parse("2026-12-01T00:00:00Z");
  private static final String NURSE = "load-nurse";

  /** Share of the requests to send; lower it to measure a build without the indexes. */
  private static final double SHARE = Double.parseDouble(System.getProperty("shp.load.share", "1"));

  /** Stands in for the document service: answers after {@code delayMs}. */
  @TestConfiguration
  static class StubDocuments {
    static volatile long delayMs;

    @Bean
    @Primary
    TimelineDocuments loadTimelineDocuments() {
      return (patientId, limit) -> {
        if (delayMs > 0) {
          try {
            Thread.sleep(delayMs);
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
          }
        }
        return java.util.stream.IntStream.range(0, 20)
            .mapToObj(i ->
                new TimelineDocuments.Entry(
                    "doc-" + i,
                    "Laboratory report",
                    "Synthetic result",
                    YEAR_END.minus(i * 17L, ChronoUnit.DAYS)))
            .toList();
      };
    }
  }

  private final Random random = new Random(42);
  private final HttpClient http = HttpClient.newHttpClient();
  private final List<String> heavy = new ArrayList<>();

  @Test
  @DisplayName("TC-NFR-P3: timeline p95 <= 500 ms on year-1 data, patients with 50 encounters")
  void timelineP95OnYearOneData() throws Exception {
    seed();
    link(NURSE, "Practitioner/prac-load");
    String token = token(NURSE, "nurse");
    run("warm-up", token, 8, 200, "");
    List<Double> p95 = new ArrayList<>();
    p95.add(run("first page, limit 20, 1 client", token, 1, 300, ""));
    p95.add(run("first page, limit 20, 16 clients", token, 16, 2_000, ""));
    p95.add(run("first page, limit 50, 16 clients", token, 16, 2_000, "?limit=50"));
    p95.add(
        run(
            "6-month window, limit 50, 16 clients",
            token,
            16,
            2_000,
            "?limit=50&from=2026-03-01T00:00:00Z&to=2026-09-01T00:00:00Z"));
    StubDocuments.delayMs = 2_000;
    p95.add(run("document service hung (300 ms cut-off), 16 clients", token, 16, 600, ""));
    StubDocuments.delayMs = 0;
    assertThat(p95).allSatisfy(ms -> assertThat(ms).isLessThanOrEqualTo(500));
  }

  private double run(String name, String token, int clients, int full, String query)
      throws Exception {
    int requests = Math.max(clients, (int) (full * SHARE));
    List<Callable<Long>> calls = new ArrayList<>();
    for (int i = 0; i < requests; i++) {
      calls.add(() -> {
        String id = heavy.get(ThreadLocalRandom.current().nextInt(heavy.size()));
        var req =
            HttpRequest.newBuilder(
                    URI.create(
                        "http://localhost:"
                            + env.getProperty("local.server.port")
                            + "/api/v1/clinical/patients/"
                            + id
                            + "/timeline"
                            + query))
                .header("Authorization", "Bearer " + token)
                .timeout(Duration.ofSeconds(60))
                .build();
        long start = System.nanoTime();
        var res = http.send(req, HttpResponse.BodyHandlers.ofString());
        long took = System.nanoTime() - start;
        assertThat(res.statusCode()).as(res.body()).isEqualTo(200);
        assertThat(res.body()).contains("\"nextCursor\"");
        return took;
      });
    }
    long began = System.nanoTime();
    long[] ns = new long[requests];
    try (var pool = Executors.newFixedThreadPool(clients)) {
      int i = 0;
      for (Future<Long> f : pool.invokeAll(calls)) {
        ns[i++] = f.get();
      }
    }
    double seconds = (System.nanoTime() - began) / 1e9;
    Arrays.sort(ns);
    LOG.info(
        "TIMELINE | {} | {} | {} | {} | {} | {} | {}",
        name,
        requests,
        ms(ns, 0.50),
        ms(ns, 0.95),
        ms(ns, 0.99),
        ms(ns, 1.0),
        Math.round(requests / seconds));
    return pick(ns, 0.95) / 1e6;
  }

  private static long pick(long[] sorted, double q) {
    return sorted[(int) Math.max(0, Math.ceil(q * sorted.length) - 1)];
  }

  private static String ms(long[] sorted, double q) {
    return String.format(java.util.Locale.ROOT, "%.1f", pick(sorted, q) / 1e6);
  }

  /** Raw inserts (the public API cannot load this volume); same document shape as the store. */
  private void seed() {
    for (String c : List.of("encounters", "observations", "conditions", "allergy_intolerances")) {
      mongo.getCollection(c).deleteMany(new Document());
    }
    List<String> patients = new ArrayList<>(PATIENTS);
    var patientRows = new Batch("patients");
    var allergies = new Batch("allergy_intolerances");
    for (int i = 0; i < PATIENTS; i++) {
      String id = id();
      patients.add(id);
      patientRows.add(
          new Document("_id", id)
              .append("versionId", 1)
              .append("deleted", false)
              .append("resource", new Document("resourceType", "Patient").append("id", id))
              .append("search", new Document("mrn", "LOAD" + i).append("active", true)));
      if (i % 2 == 0) {
        allergies.add(
            row(
                "AllergyIntolerance",
                id,
                new Document("code", new Document("text", "Penicillin")),
                new Document("clinicalStatus", "active")
                    .append("criticality", "high")
                    .append("recordedDate", someDay())));
      }
    }
    patientRows.flush();
    allergies.flush();
    heavy.addAll(patients.subList(0, HEAVY));

    var encounters = new Batch("encounters");
    var observations = new Batch("observations");
    var conditions = new Batch("conditions");
    for (int i = 0; i < ENCOUNTERS; i++) {
      String patient =
          i < HEAVY * 50
              ? heavy.get(i % HEAVY)
              : patients.get(HEAVY + random.nextInt(PATIENTS - HEAVY));
      Date at = someDay();
      Document encounter =
          row(
              "Encounter",
              patient,
              new Document("status", "finished")
                  .append("reasonCode", List.of(new Document("text", "Follow-up visit")))
                  .append("note", "Synthetic visit note. ".repeat(40)),
              new Document("status", "finished")
                  .append("appointmentId", id())
                  .append("practitionerId", "prac-" + random.nextInt(120))
                  .append("periodStart", at)
                  .append("serviceType", "cardiology"));
      encounters.add(encounter);
      String encounterId = encounter.getString("_id");
      for (int v = 0; v < 8; v++) {
        observations.add(
            row(
                "Observation",
                patient,
                new Document("status", "final")
                    .append("category", List.of(coding("observation-category", "vital-signs")))
                    .append(
                        "code", coding("http://loinc.org", "8867-4").append("text", "Vital " + v))
                    .append("encounter", new Document("reference", "Encounter/" + encounterId))
                    .append("valueQuantity", new Document("value", 60 + v).append("unit", "/min")),
                new Document("encounterId", encounterId)
                    .append("category", "vital-signs")
                    .append("code", "8867-4")
                    .append("effective", Date.from(at.toInstant().plusSeconds(60L * v)))));
      }
      conditions.add(
          row(
              "Condition",
              patient,
              new Document("code", coding("http://hl7.org/fhir/sid/icd-10", "I10"))
                  .append("encounter", new Document("reference", "Encounter/" + encounterId)),
              new Document("encounterId", encounterId)
                  .append("category", "encounter-diagnosis")
                  .append("code", "I10")
                  .append("clinicalStatus", "active")
                  .append("recordedDate", Date.from(at.toInstant().plusSeconds(1_800)))));
    }
    encounters.flush();
    observations.flush();
    conditions.flush();
    for (String c :
        List.of("patients", "encounters", "observations", "conditions", "allergy_intolerances")) {
      Document stats = mongo.getDb().runCommand(new Document("collStats", c));
      LOG.info(
          "TIMELINE seed | {} | {} | {} MB | indexes {} MB",
          c,
          stats.get("count"),
          ((Number) stats.get("size")).longValue() / 1_000_000,
          ((Number) stats.get("totalIndexSize")).longValue() / 1_000_000);
    }
  }

  private final class Batch {
    private final MongoCollection<Document> target;
    private final List<Document> rows = new ArrayList<>(BATCH);

    Batch(String collection) {
      target = mongo.getCollection(collection);
    }

    void add(Document row) {
      rows.add(row);
      if (rows.size() == BATCH) {
        flush();
      }
    }

    void flush() {
      if (!rows.isEmpty()) {
        target.insertMany(rows, new InsertManyOptions().ordered(false));
        rows.clear();
      }
    }
  }

  private Document row(String type, String patient, Document resource, Document search) {
    String id = id();
    resource
        .append("resourceType", type)
        .append("id", id)
        .append("subject", new Document("reference", "Patient/" + patient));
    return new Document("_id", id)
        .append("versionId", 1)
        .append("lastUpdated", Date.from(YEAR_END))
        .append("patientId", patient)
        .append("deleted", false)
        .append("resource", resource)
        .append("search", search);
  }

  private static Document coding(String system, String code) {
    return new Document(
        "coding",
        List.of(new Document("system", system).append("code", code).append("display", code)));
  }

  private Date someDay() {
    return Date.from(YEAR_END.minusSeconds(random.nextInt(365 * 24 * 3_600)));
  }

  private String id() {
    return new UUID(random.nextLong(), random.nextLong()).toString();
  }
}
