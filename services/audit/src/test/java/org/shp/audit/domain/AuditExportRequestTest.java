package org.shp.audit.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class AuditExportRequestTest {

  private static final Instant FROM = Instant.parse("2025-11-01T00:00:00Z");

  private static final Instant TO = FROM.plus(Duration.ofDays(366));

  private static final String PURPOSE = "Synthetic regulatory report";

  @Test
  void acceptsExactly366Days() {
    var request = new AuditExportRequest(FROM, TO, null, "csv", PURPOSE);

    assertThat(request.from()).isEqualTo(FROM);
    assertThat(request.to()).isEqualTo(TO);
    assertThat(request.format()).isEqualTo("csv");
    assertThat(request.purpose()).isEqualTo(PURPOSE);
  }

  @Test
  void rejectsRangeLongerThan366Days() {
    assertThatThrownBy(() -> new AuditExportRequest(FROM, TO.plusSeconds(1), null, "csv", PURPOSE))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void rejectsMissingFrom() {
    assertThatThrownBy(() -> new AuditExportRequest(null, TO, null, "csv", PURPOSE))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void rejectsMissingTo() {
    assertThatThrownBy(() -> new AuditExportRequest(FROM, null, null, "csv", PURPOSE))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void rejectsReversedRange() {
    assertThatThrownBy(() -> new AuditExportRequest(TO, FROM, null, "csv", PURPOSE))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void acceptsEqualRangeEndpoints() {
    var request = new AuditExportRequest(FROM, FROM, null, "csv", PURPOSE);

    assertThat(request.from()).isEqualTo(request.to());
  }

  @Test
  void rejectsUnsupportedFormat() {
    assertThatThrownBy(() -> new AuditExportRequest(FROM, TO, null, "pdf", PURPOSE))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void rejectsMissingFormat() {
    assertThatThrownBy(() -> new AuditExportRequest(FROM, TO, null, null, PURPOSE))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void rejectsMissingPurpose() {
    assertThatThrownBy(() -> new AuditExportRequest(FROM, TO, null, "csv", null))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void rejectsBlankPurpose() {
    assertThatThrownBy(() -> new AuditExportRequest(FROM, TO, null, "csv", "   "))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void rejectsPurposeLongerThan500Characters() {
    assertThatThrownBy(() -> new AuditExportRequest(FROM, TO, null, "csv", "a".repeat(501)))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void acceptsPurposeOf500Characters() {
    var request = new AuditExportRequest(FROM, TO, null, "csv", "a".repeat(500));

    assertThat(request.purpose()).hasSize(500);
  }

  @Test
  void rejectsControlCharactersInPurpose() {
    assertThatThrownBy(() -> new AuditExportRequest(FROM, TO, null, "csv", "report\ninjected"))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void trimsPurpose() {
    var request = new AuditExportRequest(FROM, TO, null, "csv", "  " + PURPOSE + "  ");

    assertThat(request.purpose()).isEqualTo(PURPOSE);
  }

  @Test
  void preservesOptionalPatientFilter() {
    UUID patientId = UUID.randomUUID();

    var request = new AuditExportRequest(FROM, TO, patientId, "csv", PURPOSE);

    assertThat(request.patientId()).isEqualTo(patientId);
  }

  @Test
  void onlyPendingAndRunningExportsAreActive() {
    assertThat(AuditExportStatus.PENDING.active()).isTrue();
    assertThat(AuditExportStatus.RUNNING.active()).isTrue();
    assertThat(AuditExportStatus.COMPLETED.active()).isFalse();
    assertThat(AuditExportStatus.FAILED.active()).isFalse();
    assertThat(AuditExportStatus.EXPIRED.active()).isFalse();
  }
}
