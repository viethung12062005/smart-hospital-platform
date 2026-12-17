package org.shp.document.messaging;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.shp.events.CloudEvent;
import org.shp.events.CloudEvents;
import org.shp.events.EventSchemas;
import tools.jackson.databind.node.ObjectNode;

/**
 * DOC-12: the events {@code document} publishes (E8 document-uploaded, E9 document-released) and
 * consumes (E7 patient-merged) are registered, their contract examples validate, an extra field is
 * accepted (forward compatibility) and a missing required field is refused. The events the service
 * actually emits are validated in the tests that read its outbox ({@code DocumentScanServiceTest},
 * {@code DocumentDownloadReleaseErrorApiTest}) and the consumed E7 in {@code
 * PatientMergedConsumerTest}.
 */
class DocumentEventContractTest {
  private static final Path EVENTS = locate();

  private static Path locate() {
    Path dir = Path.of("").toAbsolutePath();
    while (dir != null && !Files.isDirectory(dir.resolve("contracts/events"))) {
      dir = dir.getParent();
    }
    assertThat(dir).as("contracts/events not found above the working directory").isNotNull();
    return dir.resolve("contracts/events");
  }

  private static ObjectNode example(String domain, String event) throws IOException {
    return (ObjectNode)
        CloudEvents.JSON.readTree(
            Files.readString(EVENTS.resolve(domain + "/" + event + ".v1.example.json")));
  }

  private static CloudEvent event(String domain, String event, String subject, ObjectNode data) {
    return CloudEvents.create(domain, "shp." + domain + "." + event + ".v1", subject, data);
  }

  @ParameterizedTest
  @CsvSource({
    "document,document-uploaded,DocumentReference/0192f8a4-6c1e-7b2a-9f00-1a2b3c4d5e31,documentId",
    "document,document-released,DocumentReference/0192f8a4-6c1e-7b2a-9f00-1a2b3c4d5e31,releasedAt",
    "clinical,patient-merged,Patient/0192f8a4-6c1e-7b2a-9f00-1a2b3c4d5e02,targetPatientId"
  })
  void publishedAndConsumedSchemasHoldTheirContract(
      String domain, String name, String subject, String requiredField) throws IOException {
    assertThat(EventSchemas.knownTypes()).contains("shp." + domain + "." + name + ".v1");

    ObjectNode valid = example(domain, name);
    assertThat(EventSchemas.validate(event(domain, name, subject, valid))).as(name).isEmpty();

    ObjectNode extra = valid.deepCopy();
    extra.put("futureOptionalField", "x");
    assertThat(EventSchemas.validate(event(domain, name, subject, extra))).as(name).isEmpty();

    ObjectNode missing = valid.deepCopy();
    missing.remove(requiredField);
    assertThat(EventSchemas.validate(event(domain, name, subject, missing)))
        .as(name + " without " + requiredField)
        .isNotEmpty();
  }
}
