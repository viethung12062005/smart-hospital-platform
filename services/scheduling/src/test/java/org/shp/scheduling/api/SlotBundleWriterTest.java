package org.shp.scheduling.api;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.shp.fhir.FhirJson;
import org.shp.fhir.search.SearchBundles;
import org.shp.scheduling.domain.SlotRecord;

class SlotBundleWriterTest {

  private static final String URL = "http://localhost/fhir/Slot";
  private final SlotBundleWriter writer = new SlotBundleWriter();

  @Test
  void writesTheSameTextAsEncodingTheWholeBundle() {
    Map<String, List<String>> params = new LinkedHashMap<>();
    params.put("specialty", List.of("cardiology"));
    params.put("start", List.of("ge2026-12-26", "a \"quoted\" <value> & é"));
    List<SlotRecord> page =
        List.of(slot("free", UUID.randomUUID()), slot("busy", UUID.randomUUID()));

    for (String nextToken : new String[] {null, "abc.def"}) {
      for (List<SlotRecord> rows : List.of(page, List.<SlotRecord>of())) {
        String expected =
            FhirJson.serialize(
                SearchBundles.searchset(
                    URL, params, rows.stream().map(SlotBundleWriter::prepare).toList(), nextToken));
        // Twice: the second call is served from the encoded-resource cache.
        assertThat(writer.write(URL, params, rows, nextToken)).isEqualTo(expected);
        assertThat(writer.write(URL, params, rows, nextToken)).isEqualTo(expected);
      }
    }
  }

  @Test
  void aChangedSlotIsEncodedAgain() {
    SlotRecord free = slot("free", UUID.randomUUID());
    SlotRecord busy = copy(free, content(free.id(), "busy"));

    writer.write(URL, Map.of(), List.of(free), null);

    assertThat(writer.write(URL, Map.of(), List.of(busy), null)).contains("\"status\":\"busy\"");
  }

  private static SlotRecord slot(String status, UUID practitionerId) {
    UUID id = UUID.randomUUID();
    Instant start = Instant.parse("2026-12-26T01:00:00Z");
    return new SlotRecord(
        id,
        1,
        start,
        UUID.randomUUID(),
        practitionerId,
        "cardiology",
        status,
        start,
        start.plusSeconds(1800),
        content(id, status));
  }

  private static SlotRecord copy(SlotRecord r, String content) {
    return new SlotRecord(
        r.id(),
        r.versionId() + 1,
        r.lastUpdated(),
        r.scheduleId(),
        r.practitionerId(),
        r.specialty(),
        r.status(),
        r.startAt(),
        r.endAt(),
        content);
  }

  /** Key order as PostgreSQL returns {@code jsonb}, not as HAPI writes it. */
  private static String content(UUID id, String status) {
    return """
    {"id":"%s","end":"2026-12-26T01:30:00Z","start":"2026-12-26T01:00:00Z",        "status":"%s","comment":"internal note","schedule":{"reference":"Schedule/s1"},        "specialty":[{"coding":[{"code":"cardiology","system":"urn:x"}]}],        "resourceType":"Slot"}\
    """
        .formatted(id, status);
  }
}
