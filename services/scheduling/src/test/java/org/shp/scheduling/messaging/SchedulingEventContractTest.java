package org.shp.scheduling.messaging;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.shp.events.CloudEvent;
import org.shp.events.CloudEvents;
import org.shp.events.EventSchemas;
import org.shp.events.Uuids;
import org.shp.messaging.PoisonEventException;
import org.shp.scheduling.app.AgeBandEnrichingPublisher;
import org.shp.scheduling.app.BookingService;
import org.shp.scheduling.app.BookingTestSupport;
import org.shp.scheduling.app.CancellationService;
import org.shp.scheduling.app.CheckInService;
import org.shp.scheduling.app.NoShowMarkingJob;
import org.shp.scheduling.app.RescheduleService;
import org.shp.scheduling.domain.AppointmentFhir;
import org.shp.scheduling.domain.AppointmentRecord;
import org.shp.scheduling.domain.BookingCommand;
import org.shp.scheduling.domain.RescheduleCommand;
import org.shp.scheduling.infra.AppointmentRepository;
import org.shp.web.idempotency.IdempotencyKeys;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.messaging.Message;
import org.springframework.messaging.support.MessageBuilder;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.rabbitmq.RabbitMQContainer;
import org.testcontainers.utility.DockerImageName;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * SCH-30 (US-015, 13 §1–§5): contract tests for scheduling's published events E1–E5 and consumed
 * clinical events E6–E7 against {@code contracts/events/}.
 */
@SpringBootTest(
    properties = {
      "shp.auth.authority=https://idp.test/realms/shp",
      "shp.auth.audience=shp-api",
      "shp.events.validate-schema=true",
      "shp.scheduling.no-show.cron=-"
    })
@Testcontainers
class SchedulingEventContractTest {
  @Container @ServiceConnection
  static final PostgreSQLContainer DB =
      new PostgreSQLContainer(
          DockerImageName.parse(
                  System.getenv().getOrDefault("SHP_TEST_POSTGRES_IMAGE", "postgres:16-alpine"))
              .asCompatibleSubstituteFor("postgres"));

  @Container @ServiceConnection
  static final RabbitMQContainer BUS =
      new RabbitMQContainer(
          DockerImageName.parse(
                  System.getenv().getOrDefault("SHP_TEST_RABBITMQ_IMAGE", "rabbitmq:4-management"))
              .asCompatibleSubstituteFor("rabbitmq"));

  @Autowired BookingService booking;
  @Autowired CancellationService cancellation;
  @Autowired RescheduleService reschedule;
  @Autowired CheckInService checkIn;
  @Autowired NoShowMarkingJob noShowJob;
  @Autowired AppointmentRepository appointments;
  @Autowired JdbcClient jdbc;
  @Autowired Clock clock;

  @Autowired
  @Qualifier("clinicalEvents")
  Consumer<Message<byte[]>> clinicalEvents;

  private BookingTestSupport data;
  private UUID doctor;
  private UUID schedule;
  private int counter;

  @BeforeEach
  void reset() {
    data = new BookingTestSupport(jdbc);
    data.clean();
    jdbc.sql("DELETE FROM scheduling.inbox").update();
    doctor = UUID.randomUUID();
    schedule = data.schedule(doctor, "cardiology");
    counter = 0;
  }

  @ParameterizedTest
  @CsvSource({
    "appointment-booked,appointmentId",
    "appointment-cancelled,cancelReason",
    "appointment-rescheduled,newAppointmentId",
    "appointment-checked-in,checkedInAt",
    "appointment-status-changed,newStatus"
  })
  @DisplayName("E1-E5 schemas are registered, examples validate, extra fields pass, missing fails")
  void everyPublishedSchedulingSchemaAndExampleIsValid(String event, String requiredField)
      throws IOException {
    String eventType = "shp.scheduling." + event + ".v1";
    assertThat(EventSchemas.knownTypes()).contains(eventType);

    ObjectNode valid = example("scheduling", event);
    assertThat(EventSchemas.validate(schedulingEvent(event, valid))).as(event).isEmpty();

    ObjectNode forwardCompatible = valid.deepCopy();
    forwardCompatible.put("futureOptionalField", "ignored");
    assertThat(EventSchemas.validate(schedulingEvent(event, forwardCompatible)))
        .as(event + " with optional field")
        .isEmpty();

    ObjectNode missingRequired = valid.deepCopy();
    missingRequired.remove(requiredField);
    assertThat(EventSchemas.validate(schedulingEvent(event, missingRequired)))
        .as(event + " missing " + requiredField)
        .isNotEmpty();
  }

  @Test
  @DisplayName("E1: $book emits schema-valid appointment-booked without PII and matches example")
  void e1BookingEmitsSchemaValidEventAndAgeBandPublisherMatchesExample() throws IOException {
    UUID patient = UUID.randomUUID();
    UUID slot =
        data.slot(
            schedule,
            doctor,
            "cardiology",
            "free",
            clock.instant().plus(2, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS));
    byte[] hash = IdempotencyKeys.hashBody("{}".getBytes(StandardCharsets.UTF_8));

    AppointmentRecord booked =
        booking
            .book(
                new BookingCommand(
                    "sub-" + patient, "key-e1-0001", hash, slot, patient, "web", "Chest pain"))
            .appointment();

    CloudEvent raw = singleOutboxEvent("shp.scheduling.appointment-booked.v1");
    assertThat(raw.source()).isEqualTo("/services/scheduling");
    assertThat(raw.type()).isEqualTo("shp.scheduling.appointment-booked.v1");
    assertThat(raw.subject()).isEqualTo("Appointment/" + booked.id());
    assertThat(EventSchemas.validate(raw)).isEmpty();
    assertNoPiiFields(raw.data());

    List<CloudEvent> captured = new ArrayList<>();
    new AgeBandEnrichingPublisher(captured::add, id -> Optional.of("40-49"), clock).publish(raw);
    new AgeBandEnrichingPublisher(
            captured::add,
            id -> {
              throw new RuntimeException("clinical down");
            },
            clock)
        .publish(raw);

    assertThat(captured).hasSize(2);
    List<String> expectedFields = fields(example("scheduling", "appointment-booked"));
    for (CloudEvent enriched : captured) {
      assertThat(EventSchemas.validate(enriched)).isEmpty();
      assertThat(fields(enriched.data())).containsExactlyInAnyOrderElementsOf(expectedFields);
      assertNoPiiFields(enriched.data());
    }
    assertThat(captured.get(0).data().get("ageBand").asString()).isEqualTo("40-49");
    assertThat(captured.get(1).data().get("ageBand").asString()).isEqualTo("unknown");
  }

  @Test
  @DisplayName(
      "E2: $cancel emits schema-valid appointment-cancelled matching the published example")
  void e2CancelEmitsSchemaValidEventMatchingExample() throws IOException {
    UUID patient = UUID.randomUUID();
    UUID slot =
        data.slot(
            schedule,
            doctor,
            "cardiology",
            "free",
            clock.instant().plus(1, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS));
    byte[] bookHash = IdempotencyKeys.hashBody("{}".getBytes(StandardCharsets.UTF_8));
    UUID apptId =
        booking
            .book(
                new BookingCommand(
                    "sub-" + patient, "key-e2-book", bookHash, slot, patient, "web", null))
            .appointment()
            .id();
    jdbc.sql("DELETE FROM scheduling.outbox").update();

    byte[] cancelHash =
        IdempotencyKeys.hashBody(
            "{\"reason\":\"patient-request\"}".getBytes(StandardCharsets.UTF_8));
    cancellation.cancel(
        "sub-" + patient, "key-e2-cancel", cancelHash, apptId, 1L, "patient-request", false);

    CloudEvent produced = singleOutboxEvent("shp.scheduling.appointment-cancelled.v1");
    assertThat(produced.source()).isEqualTo("/services/scheduling");
    assertThat(produced.subject()).isEqualTo("Appointment/" + apptId);
    assertThat(EventSchemas.validate(produced)).isEmpty();
    assertThat(fields(produced.data()))
        .containsExactlyInAnyOrderElementsOf(
            fields(example("scheduling", "appointment-cancelled")));
    assertThat(produced.data().get("cancelReason").asString()).isEqualTo("patient-request");
    assertThat(produced.data().get("cancelledBy").asString()).isEqualTo("patient");
    assertThat(produced.data().get("version").asInt()).isEqualTo(2);
    assertThat(produced.data().get("hoursBeforeStart").asDouble()).isPositive();
    assertNoPiiFields(produced.data());
  }

  @Test
  @DisplayName(
      "E3: $reschedule emits schema-valid appointment-rescheduled matching the published example")
  void e3RescheduleEmitsSchemaValidEventMatchingExample() throws IOException {
    UUID patient = UUID.randomUUID();
    Instant oldStart = clock.instant().plus(1, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS);
    UUID oldSlot = data.slot(schedule, doctor, "cardiology", "free", oldStart);
    Instant newStart = clock.instant().plus(2, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS);
    UUID newSlot = data.slot(schedule, doctor, "cardiology", "free", newStart);
    byte[] bookHash = IdempotencyKeys.hashBody("{}".getBytes(StandardCharsets.UTF_8));
    AppointmentRecord oldAppt =
        booking
            .book(
                new BookingCommand(
                    "sub-" + patient, "key-e3-book", bookHash, oldSlot, patient, "web", null))
            .appointment();
    jdbc.sql("DELETE FROM scheduling.outbox").update();

    byte[] rescheduleHash =
        IdempotencyKeys.hashBody(
            ("{\"slot\":\"" + newSlot + "\"}").getBytes(StandardCharsets.UTF_8));
    AppointmentRecord newAppt =
        reschedule
            .reschedule(
                new RescheduleCommand(
                    "sub-" + patient,
                    "key-e3-reschedule",
                    rescheduleHash,
                    oldAppt.id(),
                    1L,
                    newSlot,
                    "Prefer afternoon",
                    false))
            .appointment();

    assertThat(jdbc.sql("SELECT count(*) FROM scheduling.outbox").query(Long.class).single())
        .isEqualTo(1L);
    CloudEvent produced = singleOutboxEvent("shp.scheduling.appointment-rescheduled.v1");
    assertThat(produced.source()).isEqualTo("/services/scheduling");
    assertThat(produced.type()).isEqualTo("shp.scheduling.appointment-rescheduled.v1");
    assertThat(produced.subject()).isEqualTo("Appointment/" + newAppt.id());
    assertThat(EventSchemas.validate(produced)).isEmpty();
    assertThat(fields(produced.data()))
        .containsExactlyInAnyOrderElementsOf(
            fields(example("scheduling", "appointment-rescheduled")));
    assertThat(produced.data().get("oldAppointmentId").asString())
        .isEqualTo(oldAppt.id().toString());
    assertThat(produced.data().get("newAppointmentId").asString())
        .isEqualTo(newAppt.id().toString());
    assertThat(produced.data().get("version").asInt()).isEqualTo(1);
    assertThat(produced.data().get("patientId").asString()).isEqualTo(patient.toString());
    assertThat(produced.data().get("practitionerId").asString()).isEqualTo(doctor.toString());
    assertThat(produced.data().get("oldStart").asString()).isEqualTo(oldStart.toString());
    assertThat(produced.data().get("newStart").asString()).isEqualTo(newStart.toString());
    assertThat(produced.data().get("newEnd").asString()).isEqualTo(newAppt.end().toString());
    assertThat(produced.data().get("specialty").asString()).isEqualTo("cardiology");
    assertNoPiiFields(produced.data());
  }

  @Test
  @DisplayName("E4: $check-in emits schema-valid appointment-checked-in matching example")
  void e4CheckInEmitsSchemaValidEventMatchingExample() throws IOException {
    UUID patient = UUID.randomUUID();
    Instant start = clock.instant().plus(15, ChronoUnit.MINUTES).truncatedTo(ChronoUnit.SECONDS);
    UUID slot = data.slot(schedule, doctor, "cardiology", "free", start);
    byte[] hash = IdempotencyKeys.hashBody("{}".getBytes(StandardCharsets.UTF_8));
    UUID apptId =
        booking
            .book(
                new BookingCommand(
                    "sub-" + patient, "key-e4-book", hash, slot, patient, "web", null))
            .appointment()
            .id();
    jdbc.sql("DELETE FROM scheduling.outbox").update();

    checkIn.checkIn(apptId, 1L, "nurse-1");

    CloudEvent produced = singleOutboxEvent("shp.scheduling.appointment-checked-in.v1");
    assertThat(produced.source()).isEqualTo("/services/scheduling");
    assertThat(produced.subject()).isEqualTo("Appointment/" + apptId);
    assertThat(EventSchemas.validate(produced)).isEmpty();
    assertThat(fields(produced.data()))
        .containsExactlyInAnyOrderElementsOf(
            fields(example("scheduling", "appointment-checked-in")));
    assertThat(produced.data().get("version").asInt()).isEqualTo(2);
    assertNoPiiFields(produced.data());
  }

  @Test
  @DisplayName("E5: fulfilled (from E6) and noshow (job) emit schema-valid status-changed events")
  void e5FulfilledAndNoshowEmitSchemaValidEventsMatchingExample() throws IOException {
    List<String> expectedFields = fields(example("scheduling", "appointment-status-changed"));

    // 1. Fulfilled path via E6 encounter-finished
    UUID patient1 = UUID.randomUUID();
    UUID arrivedId = UUID.randomUUID();
    seedAppointment(
        arrivedId,
        patient1,
        doctor,
        "arrived",
        clock.instant().plus(1, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS));

    ObjectNode e6Data = example("clinical", "encounter-finished");
    e6Data.put("appointmentId", arrivedId.toString());
    e6Data.put("patientId", patient1.toString());
    e6Data.put("practitionerId", doctor.toString());
    CloudEvent e6 =
        CloudEvents.create(
            "clinical",
            "shp.clinical.encounter-finished.v1",
            "Encounter/" + e6Data.get("encounterId").asString(),
            e6Data,
            clock,
            Uuids.v7(clock));
    clinicalEvents.accept(message(e6));

    CloudEvent fulfilled = singleOutboxEvent("shp.scheduling.appointment-status-changed.v1");
    assertThat(fulfilled.source()).isEqualTo("/services/scheduling");
    assertThat(fulfilled.subject()).isEqualTo("Appointment/" + arrivedId);
    assertThat(EventSchemas.validate(fulfilled)).isEmpty();
    assertThat(fields(fulfilled.data())).containsExactlyInAnyOrderElementsOf(expectedFields);
    assertThat(fulfilled.data().get("previousStatus").asString()).isEqualTo("arrived");
    assertThat(fulfilled.data().get("newStatus").asString()).isEqualTo("fulfilled");
    assertNoPiiFields(fulfilled.data());

    // 2. No-show path via NoShowMarkingJob
    jdbc.sql("DELETE FROM scheduling.outbox").update();
    UUID patient2 = UUID.randomUUID();
    UUID overdueId = UUID.randomUUID();
    seedAppointment(
        overdueId,
        patient2,
        doctor,
        "booked",
        clock.instant().minus(120, ChronoUnit.MINUTES).truncatedTo(ChronoUnit.SECONDS));

    assertThat(noShowJob.markOverdueNoShows()).isEqualTo(1);

    CloudEvent noshow = singleOutboxEvent("shp.scheduling.appointment-status-changed.v1");
    assertThat(noshow.source()).isEqualTo("/services/scheduling");
    assertThat(noshow.subject()).isEqualTo("Appointment/" + overdueId);
    assertThat(EventSchemas.validate(noshow)).isEmpty();
    assertThat(fields(noshow.data())).containsExactlyInAnyOrderElementsOf(expectedFields);
    assertThat(noshow.data().get("previousStatus").asString()).isEqualTo("booked");
    assertThat(noshow.data().get("newStatus").asString()).isEqualTo("noshow");
    assertNoPiiFields(noshow.data());
  }

  @Test
  @DisplayName(
      "Scheduling consumer accepts clinical E6 and E7 contract examples (with extra fields) and rejects invalid")
  void schedulingConsumerAcceptsClinicalE6AndE7ContractExamplesAndToleratesExtraFields()
      throws IOException {
    ObjectNode e6Example = example("clinical", "encounter-finished");
    ObjectNode e7Example = example("clinical", "patient-merged");

    UUID apptId = UUID.fromString(e6Example.get("appointmentId").asString());
    UUID sourcePatientId = UUID.fromString(e6Example.get("patientId").asString());
    UUID practitionerId = UUID.fromString(e6Example.get("practitionerId").asString());
    UUID targetPatientId = UUID.fromString(e7Example.get("targetPatientId").asString());

    UUID pracSchedule = data.schedule(practitionerId, "cardiology");
    Instant start = clock.instant().plus(1, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS);
    UUID slotId = data.slot(pracSchedule, practitionerId, "cardiology", "busy", start);
    seedAppointmentOnSlot(apptId, slotId, sourcePatientId, practitionerId, "arrived", start);

    ObjectNode e6WithExtra = e6Example.deepCopy();
    e6WithExtra.put("futureOptionalField", "ignored");
    CloudEvent e6 =
        CloudEvents.create(
            "clinical",
            "shp.clinical.encounter-finished.v1",
            "Encounter/" + e6Example.get("encounterId").asString(),
            e6WithExtra,
            clock,
            Uuids.v7(clock));
    clinicalEvents.accept(message(e6));

    assertThat(
            jdbc.sql("SELECT status FROM scheduling.appointment WHERE id = ?")
                .param(apptId)
                .query(String.class)
                .single())
        .isEqualTo("fulfilled");
    assertThat(
            EventSchemas.validate(
                singleOutboxEvent("shp.scheduling.appointment-status-changed.v1")))
        .isEmpty();

    ObjectNode e7WithExtra = e7Example.deepCopy();
    e7WithExtra.put("futureOptionalField", "ignored");
    CloudEvent e7 =
        CloudEvents.create(
            "clinical",
            "shp.clinical.patient-merged.v1",
            "Patient/" + targetPatientId,
            e7WithExtra,
            clock,
            Uuids.v7(clock));
    clinicalEvents.accept(message(e7));

    assertThat(
            jdbc.sql("SELECT patient_id FROM scheduling.appointment WHERE id = ?")
                .param(apptId)
                .query(UUID.class)
                .single())
        .isEqualTo(targetPatientId);

    // Schema-invalid E6 and E7 throw PoisonEventException
    ObjectNode invalidE6 = e6Example.deepCopy();
    invalidE6.remove("appointmentId");
    CloudEvent badE6 =
        CloudEvents.create(
            "clinical",
            "shp.clinical.encounter-finished.v1",
            "Encounter/" + e6Example.get("encounterId").asString(),
            invalidE6,
            clock,
            Uuids.v7(clock));
    assertThatThrownBy(() -> clinicalEvents.accept(message(badE6)))
        .isInstanceOf(PoisonEventException.class);

    ObjectNode invalidE7 = e7Example.deepCopy();
    invalidE7.remove("targetPatientId");
    CloudEvent badE7 =
        CloudEvents.create(
            "clinical",
            "shp.clinical.patient-merged.v1",
            "Patient/" + targetPatientId,
            invalidE7,
            clock,
            Uuids.v7(clock));
    assertThatThrownBy(() -> clinicalEvents.accept(message(badE7)))
        .isInstanceOf(PoisonEventException.class);
  }

  private void seedAppointment(
      UUID apptId, UUID patientId, UUID practitionerId, String status, Instant start) {
    Instant slotStart = start.plusSeconds(900L * ++counter);
    UUID slotId = data.slot(schedule, practitionerId, "cardiology", "busy", slotStart);
    seedAppointmentOnSlot(apptId, slotId, patientId, practitionerId, status, slotStart);
  }

  private void seedAppointmentOnSlot(
      UUID apptId, UUID slotId, UUID patientId, UUID practitionerId, String status, Instant start) {
    AppointmentRecord draft =
        new AppointmentRecord(
            apptId,
            1,
            clock.instant().minus(1, ChronoUnit.DAYS),
            "booked",
            slotId,
            patientId,
            practitionerId,
            "cardiology",
            start,
            start.plusSeconds(900),
            "web",
            "seed-user",
            "{}");
    AppointmentRecord booked = draft.withContent(AppointmentFhir.booked(draft, null));
    appointments.insertWithHistory(booked);
    if (!"booked".equals(status)) {
      jdbc.sql("UPDATE scheduling.appointment SET status = ? WHERE id = ?")
          .params(status, apptId)
          .update();
    }
  }

  private CloudEvent singleOutboxEvent(String eventType) {
    List<String> payloads =
        jdbc.sql("SELECT payload::text FROM scheduling.outbox WHERE event_type = ?")
            .param(eventType)
            .query(String.class)
            .list();
    assertThat(payloads).hasSize(1);
    return CloudEvents.parse(payloads.getFirst());
  }

  private CloudEvent schedulingEvent(String event, ObjectNode data) {
    String subjectId =
        data.has("appointmentId")
            ? data.get("appointmentId").asString()
            : data.has("newAppointmentId")
                ? data.get("newAppointmentId").asString()
                : "0192f8a4-6c1e-7b2a-9f00-1a2b3c4d5e01";
    return CloudEvents.create(
        "scheduling",
        "shp.scheduling." + event + ".v1",
        "Appointment/" + subjectId,
        data,
        clock,
        Uuids.v7(clock));
  }

  private static Message<byte[]> message(CloudEvent event) {
    return MessageBuilder.withPayload(CloudEvents.toJson(event).getBytes(StandardCharsets.UTF_8))
        .build();
  }

  private static void assertNoPiiFields(JsonNode data) {
    for (String pii : List.of("name", "phone", "email", "comment", "reason", "diagnosis")) {
      assertThat(data.has(pii)).as("unexpected PII/clinical field '%s'", pii).isFalse();
    }
  }

  private static List<String> fields(JsonNode node) {
    List<String> names = new ArrayList<>();
    node.propertyNames().forEach(names::add);
    return names;
  }

  private static Path repoRoot() {
    Path root = Path.of("").toAbsolutePath();
    while (root != null && !Files.isDirectory(root.resolve("contracts/events"))) {
      root = root.getParent();
    }
    if (root == null) {
      throw new IllegalStateException("Could not find the repository root");
    }
    return root;
  }

  private static ObjectNode example(String context, String event) throws IOException {
    Path file =
        repoRoot().resolve("contracts/events").resolve(context).resolve(event + ".v1.example.json");
    return (ObjectNode) CloudEvents.JSON.readTree(Files.readString(file));
  }
}
