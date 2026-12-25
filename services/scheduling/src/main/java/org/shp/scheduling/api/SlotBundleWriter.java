package org.shp.scheduling.api;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.hl7.fhir.r4.model.Extension;
import org.hl7.fhir.r4.model.Reference;
import org.hl7.fhir.r4.model.Slot;
import org.shp.fhir.FhirJson;
import org.shp.fhir.search.SearchBundles;
import org.shp.scheduling.domain.SlotRecord;
import tools.jackson.databind.json.JsonMapper;

/**
 * Writes the searchset Bundle of {@code GET /fhir/Slot}. Parsing and re-encoding every stored Slot
 * with HAPI costs most of the CPU of a search, so the encoded resource of a slot is kept in memory
 * and spliced into the Bundle. HAPI still encodes the Bundle envelope and its links, and the output
 * is the same text as encoding the whole Bundle.
 */
final class SlotBundleWriter {

  private static final String PRACTITIONER_EXTENSION =
      "https://shp.example.org/fhir/StructureDefinition/practitioner";
  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final int MAX_ENTRIES = 10_000;

  /** Everything the encoded resource depends on, so a changed slot can never be served stale. */
  private record Key(UUID id, UUID practitionerId, String content) {}

  private final Map<Key, String> encoded = new ConcurrentHashMap<>();

  String write(
      String baseUrl, Map<String, List<String>> params, List<SlotRecord> page, String nextToken) {
    String envelope =
        FhirJson.serialize(SearchBundles.searchset(baseUrl, params, List.of(), nextToken));
    if (page.isEmpty()) {
      return envelope;
    }
    String base = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
    List<String> entries = new ArrayList<>(page.size());
    for (SlotRecord r : page) {
      entries.add(
          "{\"fullUrl\":"
              + JSON.writeValueAsString(base + "/" + r.id())
              + ",\"resource\":"
              + resource(r)
              + ",\"search\":{\"mode\":\"match\"}}");
    }
    // The envelope ends with the closing brace of the Bundle; "entry" is its last element.
    return envelope.substring(0, envelope.length() - 1)
        + ",\"entry\":["
        + String.join(",", entries)
        + "]}";
  }

  private String resource(SlotRecord r) {
    Key key = new Key(r.id(), r.practitionerId(), r.content());
    String json = encoded.get(key);
    if (json == null) {
      json = encode(r);
      // Crude bound: slots roll over daily, so starting again is cheaper than tracking recency.
      if (encoded.size() >= MAX_ENTRIES) {
        encoded.clear();
      }
      encoded.put(key, json);
    }
    return json;
  }

  static String encode(SlotRecord r) {
    return FhirJson.serialize(prepare(r));
  }

  static Slot prepare(SlotRecord r) {
    Slot slot = FhirJson.parse(r.content(), Slot.class);
    slot.setId(r.id().toString());
    slot.setComment(null);
    if (r.practitionerId() != null) {
      slot.setExtension(
          List.of(
              new Extension(
                  PRACTITIONER_EXTENSION, new Reference("Practitioner/" + r.practitionerId()))));
    }
    return slot;
  }
}
