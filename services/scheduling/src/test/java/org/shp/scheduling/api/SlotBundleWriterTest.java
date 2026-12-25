package org.shp.scheduling.api;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.hl7.fhir.r4.model.CodeableConcept;
import org.hl7.fhir.r4.model.InstantType;
import org.hl7.fhir.r4.model.Reference;
import org.hl7.fhir.r4.model.Slot;
import org.hl7.fhir.r4.model.StringType;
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
        assertThat(writer.write(URL, params, rows, nextToken))
            .isEqualTo(expected)
            .doesNotContain("internal note");
        assertThat(writer.write(URL, params, rows, nextToken))
            .isEqualTo(expected)
            .doesNotContain("internal note");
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

  @Test
  void writesTheSameTextForSpecialCharactersMetaAndOptionalFields() {
    String text =
        "Khám tim mạch — 心 😀 \"quoted\" \\ / <a> & '},\"entry\":[' \n\t\u0001\u2028\u2029";
    UUID id = UUID.randomUUID();
    Slot stored = new Slot();
    stored.setId(id.toString());
    stored
        .getMeta()
        .setVersionId("7")
        .setLastUpdatedElement(new InstantType("2026-12-25T08:30:00.123+07:00"))
        .addTag("urn:x", "tag", text);
    stored.addExtension("urn:x:note", new StringType(text));
    stored.addIdentifier().setSystem("urn:x").setValue(text);
    stored.addServiceCategory().setText(text);
    stored.addServiceType().addCoding().setSystem("urn:x").setCode("c").setDisplay(text);
    stored.addSpecialty().setText(text);
    stored.setAppointmentType(new CodeableConcept().setText(text));
    stored.setSchedule(new Reference("Schedule/s1").setDisplay(text));
    stored.setStatus(Slot.SlotStatus.FREE);
    stored.setStartElement(new InstantType("2026-12-26T01:00:00Z"));
    stored.setEndElement(new InstantType("2026-12-26T01:30:00Z"));
    stored.setOverbooked(false);
    stored.setComment(text);
    String content = FhirJson.serialize(stored);
    SlotRecord template = slot("free", UUID.randomUUID());
    Map<String, List<String>> params = Map.of("specialty", List.of(text));

    // The practitioner extension replaces the stored ones.
    List<SlotRecord> rows = List.of(record(template, id, UUID.randomUUID(), content));
    for (String url : new String[] {URL, URL + "/"}) {
      String expected = wholeBundle(url, params, rows);
      assertThat(writer.write(url, params, rows, null)).isEqualTo(expected);
      assertThat(writer.write(url, params, rows, null)).isEqualTo(expected);
    }
  }

  @Test
  void aChangedPractitionerIsEncodedAgain() {
    SlotRecord first = slot("free", UUID.randomUUID());
    UUID other = UUID.randomUUID();
    SlotRecord moved = record(first, first.id(), other, first.content());

    writer.write(URL, Map.of(), List.of(first), null);

    assertThat(writer.write(URL, Map.of(), List.of(moved), null))
        .contains("Practitioner/" + other)
        .doesNotContain("Practitioner/" + first.practitionerId());
  }

  @Test
  void staysWithinTheBoundAndWritesTheSameTextWhenFull() {
    SlotBundleWriter small = new SlotBundleWriter(2);
    List<SlotRecord> rows =
        List.of(
            slot("free", UUID.randomUUID()),
            slot("free", UUID.randomUUID()),
            slot("free", UUID.randomUUID()));

    String first = small.write(URL, Map.of(), rows, null);

    assertThat(small.cachedEntries()).isEqualTo(2);
    assertThat(small.write(URL, Map.of(), rows, null)).isEqualTo(first);
    assertThat(small.cachedEntries()).isEqualTo(2);
  }

  private static String wholeBundle(
      String url, Map<String, List<String>> params, List<SlotRecord> rows) {
    return FhirJson.serialize(
        SearchBundles.searchset(
            url, params, rows.stream().map(SlotBundleWriter::prepare).toList(), null));
  }

  private static SlotRecord record(SlotRecord r, UUID id, UUID practitionerId, String content) {
    return new SlotRecord(
        id,
        r.versionId(),
        r.lastUpdated(),
        r.scheduleId(),
        practitionerId,
        r.specialty(),
        r.status(),
        r.startAt(),
        r.endAt(),
        content);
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
