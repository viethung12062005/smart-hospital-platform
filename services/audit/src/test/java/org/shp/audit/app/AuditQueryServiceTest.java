package org.shp.audit.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.shp.audit.domain.AuditQuery;
import org.shp.audit.domain.AuditQueryCursor;
import org.shp.web.errors.ShpException;

class AuditQueryServiceTest {

  private static final String PATIENT = "0192f8a4-6c1e-7b2a-9f00-1a2b3c4d5e02";

  private static final String REASON = "Synthetic emergency access";

  private static final String TIME = "2026-11-18T10:15:00Z";

  private static Map<String, String[]> parameters() {
    Map<String, String[]> values = new HashMap<>();

    values.put("from", new String[] {"2026-11-01T00:00:00Z"});
    values.put("to", new String[] {"2026-11-30T00:00:00Z"});

    return values;
  }

  private static AuditQuery query() {
    return AuditQuery.fromParameters(parameters());
  }

  private static Map<String, Object> row(int sequence) {
    Map<String, Object> row = new LinkedHashMap<>();

    row.put(
        "EventId", UUID.fromString("00000000-0000-0000-0000-%012d".formatted(sequence)).toString());

    row.put("TimeGenerated", TIME);
    row.put("Service", "clinical");
    row.put("Action", "read");
    row.put("Outcome", "success");
    row.put("ActorSubject", "synthetic-doctor");
    row.put("ActorRole", "doctor");
    row.put("ActorFhirUser", "");
    row.put("PatientId", PATIENT);
    row.put("Resource", "Patient");
    row.put("PurposeOfUse", "ETREAT");
    row.put("Reason", REASON);
    row.put("TraceId", "synthetic-trace");
    row.put("ClientIp", "10.1.2.x");

    return row;
  }

  @Test
  void dpoCanSeeTheReason() {
    var service = new AuditQueryService((query, position) -> List.of(row(1)));

    var page = service.search(query(), true, false);

    assertThat(page.items()).hasSize(1);
    assertThat(page.items().getFirst()).containsEntry("reason", REASON);

    assertThat(page.nextCursor()).isNull();
  }

  @Test
  void adminDoesNotReceiveTheReasonField() {
    var service = new AuditQueryService((query, position) -> List.of(row(1)));

    var page = service.search(query(), false, true);

    assertThat(page.items()).hasSize(1);
    assertThat(page.items().getFirst()).doesNotContainKey("reason");

    assertThat(page.items().toString()).doesNotContain(REASON);
  }

  @Test
  void adminPatientFilterIsRejectedBeforeCallingBackend() {
    var calls = new AtomicInteger();

    var service =
        new AuditQueryService((query, position) -> {
          calls.incrementAndGet();
          return List.of();
        });

    var values = parameters();
    values.put("patientId", new String[] {PATIENT});

    var query = AuditQuery.fromParameters(values);

    assertThatThrownBy(() -> service.search(query, false, true))
        .isInstanceOfSatisfying(
            ShpException.class, e -> assertThat(e.info().code()).isEqualTo("forbidden"));

    assertThat(calls.get()).isZero();
  }

  @Test
  void dpoCanQueryByPatient() {
    var captured = new AtomicReference<AuditQuery>();

    var service =
        new AuditQueryService((query, position) -> {
          captured.set(query);
          return List.of(row(1));
        });

    var values = parameters();
    values.put("patientId", new String[] {PATIENT});

    var page = service.search(AuditQuery.fromParameters(values), true, false);

    assertThat(page.items()).hasSize(1);
    assertThat(captured.get().patientId()).isEqualTo(UUID.fromString(PATIENT));
  }

  @Test
  void queryRowsAreMappedToTheAuditRecordSchema() {
    var service = new AuditQueryService((query, position) -> List.of(row(1)));

    var record = service.search(query(), true, false).items().getFirst();

    assertThat(record)
        .containsEntry("occurredAt", TIME)
        .containsEntry("service", "clinical")
        .containsEntry("action", "read")
        .containsEntry("outcome", "success")
        .containsEntry("patientId", PATIENT)
        .containsEntry("purposeOfUse", "ETREAT")
        .containsEntry(
            "actor",
            Map.of(
                "subject", "synthetic-doctor",
                "role", "doctor"))
        .containsEntry("client", Map.of("ip", "10.1.2.x"));
  }

  @Test
  void unexpectedBackendColumnsAreNotExposed() {
    var backendRow = row(1);

    backendRow.put("UnexpectedColumn", "synthetic-secret");
    backendRow.put("InternalMetadata", "internal-only");

    var service = new AuditQueryService((query, position) -> List.of(backendRow));

    var record = service.search(query(), true, false).items().getFirst();

    assertThat(record).doesNotContainKeys("UnexpectedColumn", "InternalMetadata");

    assertThat(record.toString()).doesNotContain("synthetic-secret", "internal-only");
  }

  @Test
  void anEmptyResultReturnsAnEmptyPage() {
    var service = new AuditQueryService((query, position) -> List.of());

    var page = service.search(query(), true, false);

    assertThat(page.items()).isEmpty();
    assertThat(page.nextCursor()).isNull();
  }

  @Test
  void optionalEmptyValuesAreHandledCorrectly() {
    var backendRow = row(1);

    backendRow.put("PatientId", "");
    backendRow.put("Reason", null);
    backendRow.put("TraceId", "");
    backendRow.put("ClientIp", "");
    backendRow.put("PurposeOfUse", "");

    var service = new AuditQueryService((query, position) -> List.of(backendRow));

    var record = service.search(query(), true, false).items().getFirst();

    assertThat(record)
        .containsEntry("patientId", null)
        .containsEntry("reason", null)
        .doesNotContainKeys("traceId", "client", "purposeOfUse");
  }

  @Test
  void anInvalidBackendRecordFailsClosed() {
    var backendRow = row(1);

    backendRow.remove("ActorSubject");

    var service = new AuditQueryService((query, position) -> List.of(backendRow));

    assertThatThrownBy(() -> service.search(query(), true, false))
        .isInstanceOfSatisfying(
            ShpException.class,
            e -> assertThat(e.info().code()).isEqualTo("dependency-unavailable"));
  }

  @Test
  void anExtraRecordCreatesTheNextCursor() {
    var values = parameters();
    values.put("limit", new String[] {"2"});

    var query = AuditQuery.fromParameters(values);

    var service = new AuditQueryService((criteria, position) -> List.of(row(3), row(2), row(1)));

    var page = service.search(query, true, false);

    assertThat(page.items()).hasSize(2);
    assertThat(page.nextCursor()).isNotBlank();

    values.put("cursor", new String[] {page.nextCursor()});

    var position = AuditQueryCursor.decode(AuditQuery.fromParameters(values));

    assertThat(position.occurredAt()).isEqualTo(Instant.parse(TIME));

    assertThat(position.eventId().toString()).isEqualTo(row(2).get("EventId"));
  }

  @Test
  void exactlyOneFullPageDoesNotCreateAnotherCursor() {
    var values = parameters();
    values.put("limit", new String[] {"2"});

    var service = new AuditQueryService((criteria, position) -> List.of(row(2), row(1)));

    var page = service.search(AuditQuery.fromParameters(values), true, false);

    assertThat(page.items()).hasSize(2);
    assertThat(page.nextCursor()).isNull();
  }

  @Test
  void cursorPositionIsPassedToTheBackend() {
    var captured = new AtomicReference<AuditQueryCursor.Position>();

    var service =
        new AuditQueryService((query, position) -> {
          captured.set(position);
          return List.of();
        });

    var query = query();

    UUID eventId = UUID.randomUUID();

    String cursor = AuditQueryCursor.encode(query, Instant.parse(TIME), eventId);

    var values = parameters();
    values.put("cursor", new String[] {cursor});

    service.search(AuditQuery.fromParameters(values), true, false);

    assertThat(captured.get())
        .isEqualTo(new AuditQueryCursor.Position(Instant.parse(TIME), eventId));
  }

  @Test
  void malformedCursorIsRejectedBeforeQueryingTheBackend() {
    var calls = new AtomicInteger();

    var service =
        new AuditQueryService((query, position) -> {
          calls.incrementAndGet();
          return List.of();
        });

    var values = parameters();
    values.put("cursor", new String[] {"invalid-cursor"});

    assertThatThrownBy(() -> service.search(AuditQuery.fromParameters(values), true, false))
        .isInstanceOfSatisfying(
            ShpException.class, e -> assertThat(e.info().code()).isEqualTo("validation-failed"));

    assertThat(calls.get()).isZero();
  }

  @Test
  void backendFailureIsPropagatedAsDependencyUnavailable() {
    var service =
        new AuditQueryService((query, position) -> {
          throw new ShpException("dependency-unavailable");
        });

    assertThatThrownBy(() -> service.search(query(), true, false))
        .isInstanceOfSatisfying(
            ShpException.class,
            e -> assertThat(e.info().code()).isEqualTo("dependency-unavailable"));
  }
}
