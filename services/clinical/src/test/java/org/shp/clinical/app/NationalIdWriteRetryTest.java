package org.shp.clinical.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.mongodb.MongoException;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.shp.data.mongo.search.SearchIndexes;
import org.shp.web.errors.ShpException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;

/**
 * CLN-31 (AC-ID.2): how a CCCD write answers when another record saves the same number at the same
 * moment. The real race is exercised over HTTP in {@code NationalIdApiTest}; here each outcome is
 * forced, including a conflict that never clears, which the HTTP test cannot provoke on demand.
 */
class NationalIdWriteRetryTest {

  static DataIntegrityViolationException writeConflict() {
    return new DataIntegrityViolationException(
        "WriteConflict", new MongoException(112, "Write conflict during plan execution"));
  }

  static String code(Throwable e) {
    return ((ShpException) e).info().code();
  }

  @Test
  void aConflictThatClearsIsWrittenOnTheNextTry() {
    AtomicInteger writes = new AtomicInteger();
    AtomicInteger rechecks = new AtomicInteger();
    String result =
        PatientService.writeNationalId(
            () -> {
              if (writes.incrementAndGet() == 1) {
                throw writeConflict();
              }
              return "saved";
            },
            rechecks::incrementAndGet);
    assertThat(result).isEqualTo("saved");
    assertThat(writes).hasValue(2);
    assertThat(rechecks).hasValue(1);
  }

  @Test
  void theRecheckDecidesWhenTheOtherRecordNowHoldsTheNumber() {
    AtomicInteger writes = new AtomicInteger();
    assertThatThrownBy(() ->
            PatientService.writeNationalId(
                () -> {
                  writes.incrementAndGet();
                  throw writeConflict();
                },
                () -> {
                  throw NationalIdRules.duplicate();
                }))
        .satisfies(e -> assertThat(code(e)).isEqualTo("duplicate-patient-suspected"));
    assertThat(writes).hasValue(1);
  }

  /** Review note on #824: a conflict that never clears answers 412, not 500. */
  @Test
  void aConflictThatNeverClearsIs412AfterTheLastTry() {
    AtomicInteger writes = new AtomicInteger();
    AtomicInteger rechecks = new AtomicInteger();
    assertThatThrownBy(() ->
            PatientService.writeNationalId(
                () -> {
                  writes.incrementAndGet();
                  throw writeConflict();
                },
                rechecks::incrementAndGet))
        .satisfies(e -> assertThat(code(e)).isEqualTo("version-conflict"));
    assertThat(writes).hasValue(PatientService.WRITE_CONFLICT_TRIES);
    assertThat(rechecks).hasValue(PatientService.WRITE_CONFLICT_TRIES);
  }

  @Test
  void aDuplicateKeyOnTheNationalIdIndexIs422() {
    assertThatThrownBy(() ->
            PatientService.writeNationalId(
                () -> {
                  throw new DuplicateKeyException(
                      "E11000 index: " + SearchIndexes.IX_PATIENTS_NATIONAL_ID_HASH);
                },
                () -> {}))
        .satisfies(e -> assertThat(code(e)).isEqualTo("duplicate-patient-suspected"));
  }

  @Test
  void otherDatabaseErrorsAreNotHidden() {
    DuplicateKeyException otherIndex = new DuplicateKeyException("E11000 index: ux_mrn");
    assertThatThrownBy(() ->
            PatientService.writeNationalId(
                () -> {
                  throw otherIndex;
                },
                () -> {}))
        .isSameAs(otherIndex);
    DataIntegrityViolationException other = new DataIntegrityViolationException("other");
    assertThatThrownBy(() ->
            PatientService.writeNationalId(
                () -> {
                  throw other;
                },
                () -> {}))
        .isSameAs(other);
  }
}
