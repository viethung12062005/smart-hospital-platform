package org.shp.clinical.app;

import static org.assertj.core.api.Assertions.assertThat;

import com.mongodb.MongoException;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.mongodb.UncategorizedMongoDbException;
import org.springframework.transaction.TransactionSystemException;

/** Only a real concurrent change of a consent may be reported as 412 version-conflict. */
class ConsentConflictTest {
  @Test
  void duplicateKeyAndWriteConflict_areConcurrentChanges() {
    assertThat(ConsentService.isConcurrentChange(new DuplicateKeyException("E11000"))).isTrue();
    assertThat(ConsentService.isConcurrentChange(wrapped(112, "WriteConflict"))).isTrue();
    assertThat(
            ConsentService.isConcurrentChange(
                new TransactionSystemException("commit", new MongoException(112, "conflict"))))
        .isTrue();
  }

  @Test
  void otherTransientFailures_areNot() {
    var stepDown = new MongoException(189, "PrimarySteppedDown");
    stepDown.addLabel(MongoException.TRANSIENT_TRANSACTION_ERROR_LABEL);
    assertThat(
            ConsentService.isConcurrentChange(
                new UncategorizedMongoDbException("TransientTransactionError", stepDown)))
        .isFalse();
    assertThat(ConsentService.isConcurrentChange(wrapped(50, "MaxTimeMSExpired"))).isFalse();
  }

  private static UncategorizedMongoDbException wrapped(int code, String message) {
    return new UncategorizedMongoDbException(message, new MongoException(code, message));
  }
}
