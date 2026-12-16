package org.shp.document.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.Date;
import java.util.List;
import org.bson.Document;
import org.junit.jupiter.api.Test;
import org.shp.fhir.FhirJson;

/** The stored document as the DocumentReference that D3 and D4 return: no link to the file. */
class DocumentResourcesTest {
  private static final String ID = "0192f8a4-6c1e-7b2a-9f00-000000000001";
  private static final String PATIENT = "0192f8a4-6c1e-7b2a-9f00-1a2b3c4d5e01";

  private static Document stored(String state) {
    Date at = Date.from(Instant.parse("2026-12-01T03:00:00Z"));
    return new Document("_id", ID)
        .append("versionId", 2L)
        .append("lastUpdated", at)
        .append(
            "resource",
            new Document("resourceType", "DocumentReference")
                .append("id", ID)
                .append("status", "current")
                .append("docStatus", "final")
                .append("subject", new Document("reference", "Patient/" + PATIENT))
                .append("description", "Synthetic result")
                .append(
                    "content",
                    List.of(
                        new Document(
                            "attachment",
                            new Document("url", "https://blob.core.invalid/original.pdf")))))
        .append("processing", new Document("state", state))
        .append(
            "blob",
            new Document("path", "patients/x/original.pdf")
                .append("contentType", "application/pdf")
                .append("size", 10L)
                .append(
                    "sha1",
                    Base64.getEncoder()
                        .encodeToString("synthetic-digest-20b".getBytes(StandardCharsets.UTF_8))))
        .append("search", new Document("date", at).append("encounterId", PATIENT))
        .append("createdAt", at);
  }

  @Test
  void anAvailableDocumentHasMetadataAndNeverAUrl() {
    String json = FhirJson.serialize(DocumentResources.toResource(stored("available")));
    assertThat(json)
        .contains("\"contentType\":\"application/pdf\"")
        .contains("\"size\":10")
        .contains("\"title\":\"Synthetic result\"")
        .contains("\"hash\":")
        .contains("\"versionId\":\"2\"")
        .contains("Encounter/" + PATIENT)
        .contains("\"date\":\"2026-12-01T03:00:00")
        .doesNotContain("blob.core")
        .doesNotContain("original.pdf");
  }

  @Test
  void contentIsNotReturnedUntilAvailable() {
    for (String state : new String[] {"pending-upload", "scanning", "quarantined"}) {
      assertThat(DocumentResources.toResource(stored(state)).hasContent()).isFalse();
    }
  }
}
