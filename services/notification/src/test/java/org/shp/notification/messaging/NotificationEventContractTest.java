package org.shp.notification.messaging;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.shp.events.CloudEvent;
import org.shp.events.CloudEvents;
import org.shp.events.EventSchemas;
import org.shp.events.Uuids;
import org.shp.notification.app.ReminderService;
import tools.jackson.databind.node.ObjectNode;

/**
 * NTF-14 (13 §1.1, §5): the notification side of the event contracts, without a database.
 * Notification consumes E1 (appointment-booked), E10 (no-show-scored), E9 (document-released), E7
 * (patient-merged), appointment-cancelled and appointment-rescheduled and produces no domain event
 * of its own. The reminder milestones created from the examples are asserted in {@code
 * ReminderServiceTest} and {@code ReminderConsumerIntegrationTest}; here the contract itself is
 * checked: the producer examples validate against the published schemas, the fields the consumer
 * reads are required by them, and a within-version addition does not break validation.
 */
class NotificationEventContractTest {
  static final Clock CLOCK = Clock.fixed(Instant.parse("2026-11-20T02:00:00Z"), ZoneOffset.UTC);

  @Test
  void notificationConsumesExactlyTheSixTypesAndEachHasASchema() throws IOException {
    // The allowed set is built inline in ReminderConsumerConfig from the ReminderService
    // constants. Every *_TYPE constant of the service is a consumed type, so the set is read
    // from the code by reflection; the integration test sends every other known type through the
    // real consumer bean and checks that it is ignored (ReminderConsumerIntegrationTest).
    List<String> consumed = new java.util.ArrayList<>();
    for (var field : ReminderService.class.getFields()) {
      if (field.getName().endsWith("_TYPE") && field.getType() == String.class) {
        try {
          consumed.add((String) field.get(null));
        } catch (IllegalAccessException e) {
          throw new IllegalStateException(e);
        }
      }
    }
    assertThat(consumed)
        .containsExactlyInAnyOrder(
            "shp.scheduling.appointment-booked.v1",
            "shp.ml.no-show-scored.v1",
            "shp.document.document-released.v1",
            "shp.clinical.patient-merged.v1",
            "shp.scheduling.appointment-cancelled.v1",
            "shp.scheduling.appointment-rescheduled.v1");
    assertThat(EventSchemas.knownTypes()).containsAll(consumed);
  }

  @ParameterizedTest
  @CsvSource({
    "scheduling,appointment-booked",
    "ml,no-show-scored",
    "document,document-released",
    "clinical,patient-merged",
    "scheduling,appointment-cancelled",
    "scheduling,appointment-rescheduled"
  })
  void theProducerExampleIsValid(String context, String event) throws IOException {
    CloudEvent e = event(context, event, example(context, event));
    assertThat(EventSchemas.validate(e)).as(event).isEmpty();
  }

  @ParameterizedTest
  @CsvSource({
    "scheduling,appointment-booked,appointmentId;patientId;start;bookedAt",
    "ml,no-show-scored,appointmentId;patientId;start;highRisk",
    "document,document-released,documentId;patientId",
    "clinical,patient-merged,sourcePatientId;targetPatientId",
    "scheduling,appointment-cancelled,appointmentId;patientId;start",
    "scheduling,appointment-rescheduled,oldAppointmentId;newAppointmentId;patientId;oldStart;newStart"
  })
  void theFieldsTheConsumerReadsAreRequiredByTheSchema(String context, String event, String fields)
      throws IOException {
    var schema =
        CloudEvents.JSON.readTree(
            Files.readString(
                root().resolve("contracts/events/%s/%s.v1.json".formatted(context, event))));
    List<String> required = new java.util.ArrayList<>();
    schema.get("required").forEach(n -> required.add(n.asString()));
    assertThat(required).containsAll(List.of(fields.split(";")));
  }

  @ParameterizedTest
  @CsvSource({
    "scheduling,appointment-booked",
    "ml,no-show-scored",
    "document,document-released",
    "clinical,patient-merged",
    "scheduling,appointment-cancelled",
    "scheduling,appointment-rescheduled"
  })
  void anUnknownOptionalFieldWithinTheSameVersionStillValidates(String context, String event)
      throws IOException {
    ObjectNode data = example(context, event);
    data.put("futureOptionalField", "ignored");
    assertThat(EventSchemas.validate(event(context, event, data))).as(event).isEmpty();
  }

  @ParameterizedTest
  @CsvSource({
    "scheduling,appointment-booked,patientId",
    "ml,no-show-scored,highRisk",
    "document,document-released,patientId",
    "clinical,patient-merged,targetPatientId",
    "scheduling,appointment-cancelled,patientId",
    "scheduling,appointment-rescheduled,newAppointmentId"
  })
  void aMissingRequiredFieldIsRejectedByTheSchema(String context, String event, String field)
      throws IOException {
    ObjectNode data = example(context, event);
    data.remove(field);
    assertThat(EventSchemas.validate(event(context, event, data))).as(event).isNotEmpty();
  }

  static CloudEvent event(String context, String event, ObjectNode data) {
    return CloudEvents.create(
        context,
        "shp." + context + "." + event + ".v1",
        subject(event),
        data,
        CLOCK,
        Uuids.v7(CLOCK));
  }

  /**
   * The CloudEvent subject per event, independent of the data so a removed field cannot break it.
   */
  private static String subject(String event) {
    String id = "0192f8a4-6c1e-7b2a-9f00-1a2b3c4d5e01";
    return switch (event) {
      case "document-released" -> "DocumentReference/" + id;
      case "patient-merged" -> "Patient/" + id;
      default -> "Appointment/" + id;
    };
  }

  static Path root() {
    Path root = Path.of("").toAbsolutePath();
    while (root != null && !Files.isDirectory(root.resolve("contracts/events"))) {
      root = root.getParent();
    }
    if (root == null) {
      throw new IllegalStateException("Could not find the repository root");
    }
    return root;
  }

  /** The producer's contract example (contracts/events/{context}). */
  static ObjectNode example(String context, String event) throws IOException {
    Path file =
        root().resolve("contracts/events").resolve(context).resolve(event + ".v1.example.json");
    return (ObjectNode) CloudEvents.JSON.readTree(Files.readString(file));
  }
}
