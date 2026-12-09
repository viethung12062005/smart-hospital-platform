package org.shp.clinical.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.mongodb.MongoException;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.shp.data.mongo.search.SearchIndexes;
import org.shp.web.errors.ShpException;
import org.shp.web.errors.ShpExceptionHandler;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RestController;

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

  /** Exhaustion is retryable even when the patient version is unchanged. */
  @Test
  void aConflictThatNeverClearsIs503AfterTheLastTry() {
    AtomicInteger writes = new AtomicInteger();
    AtomicInteger rechecks = new AtomicInteger();
    assertThatThrownBy(() ->
            PatientService.writeNationalId(
                () -> {
                  writes.incrementAndGet();
                  throw writeConflict();
                },
                rechecks::incrementAndGet))
        .satisfies(e -> assertThat(code(e)).isEqualTo("dependency-unavailable"));
    assertThat(writes).hasValue(PatientService.WRITE_CONFLICT_TRIES);
    assertThat(rechecks).hasValue(PatientService.WRITE_CONFLICT_TRIES);
  }

  @Test
  void commitTimeConflictRetriesAndExhausts() {
    AtomicInteger writes = new AtomicInteger();
    AtomicInteger rechecks = new AtomicInteger();
    assertThatThrownBy(() ->
            PatientService.writeNationalId(
                () -> {
                  writes.incrementAndGet();
                  throw new TransactionSystemException(
                      "commit failed", new MongoException(112, "conflict"));
                },
                rechecks::incrementAndGet))
        .satisfies(e -> assertThat(code(e)).isEqualTo("dependency-unavailable"));
    assertThat(writes).hasValue(PatientService.WRITE_CONFLICT_TRIES);
    assertThat(rechecks).hasValue(PatientService.WRITE_CONFLICT_TRIES);
  }

  @Test
  void unrelatedCommitFailureIsNotHidden() {
    TransactionSystemException failure = new TransactionSystemException("commit failed");
    assertThatThrownBy(() ->
            PatientService.writeNationalId(
                () -> {
                  throw failure;
                },
                () -> {}))
        .isSameAs(failure);
  }

  @RestController
  static class ConflictEndpoint {
    @PutMapping("/fhir/Patient/test")
    String update() {
      return PatientService.writeNationalId(
          () -> {
            throw new TransactionSystemException(
                "commit failed", new MongoException(112, "conflict"));
          },
          () -> {});
    }
  }

  @Test
  void exhaustedCommitConflictProducesRetryableFhirResponse() throws Exception {
    var mvc =
        MockMvcBuilders.standaloneSetup(new ConflictEndpoint())
            .setControllerAdvice(new ShpExceptionHandler())
            .build();
    mvc.perform(put("/fhir/Patient/test").header("If-Match", "W/\"1\""))
        .andExpect(status().isServiceUnavailable())
        .andExpect(header().string("Retry-After", "1"))
        .andExpect(
            content().string(org.hamcrest.Matchers.containsString("dependency-unavailable")));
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
