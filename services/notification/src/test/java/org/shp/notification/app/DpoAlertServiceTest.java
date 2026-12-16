package org.shp.notification.app;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.shp.notification.infra.MongoDpoAlertQueue;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

class DpoAlertServiceTest {

  private static final String REVIEW_ID = "0192f8a4-6c1e-7b2a-9f00-1a2b3c4d5e01";

  private static final Instant NOW = Instant.parse("2026-12-13T06:00:00Z");

  private MongoDpoAlertQueue queue;
  private TransactionTemplate tx;
  private DpoAlertService service;

  @BeforeEach
  void setUp() {

    queue = mock(MongoDpoAlertQueue.class);
    tx = mock(TransactionTemplate.class);

    doAnswer(
            invocation -> {
              java.util.function.Consumer<TransactionStatus> callback = invocation.getArgument(0);

              callback.accept(mock(TransactionStatus.class));

              return null;
            })
        .when(tx)
        .executeWithoutResult(any());

    service = new DpoAlertService(queue, tx);
  }

  @Test
  void schedulesAlertForAuthorizedRecipient() {

    service.enqueueAlert(REVIEW_ID, NOW, () -> List.of("dpo-1"));

    verify(queue).enqueue(REVIEW_ID, "dpo-1", NOW);

    verify(tx).executeWithoutResult(any());
  }

  @Test
  void schedulesAlertForEveryAuthorizedRecipient() {

    service.enqueueAlert(REVIEW_ID, NOW, () -> List.of("dpo-1", "dpo-2", "dpo-3"));

    verify(queue).enqueue(REVIEW_ID, "dpo-1", NOW);

    verify(queue).enqueue(REVIEW_ID, "dpo-2", NOW);

    verify(queue).enqueue(REVIEW_ID, "dpo-3", NOW);
  }

  @Test
  void duplicateRecipientReferencesAreRemoved() {

    service.enqueueAlert(REVIEW_ID, NOW, () -> List.of("dpo-1", "dpo-1", "dpo-2"));

    verify(queue, times(1)).enqueue(REVIEW_ID, "dpo-1", NOW);

    verify(queue, times(1)).enqueue(REVIEW_ID, "dpo-2", NOW);
  }

  @Test
  void emptyRecipientDirectoryIsNotSuccess() {

    assertThatThrownBy(() -> service.enqueueAlert(REVIEW_ID, NOW, List::of))
        .isInstanceOf(IllegalStateException.class);

    verifyNoInteractions(queue);
    verifyNoInteractions(tx);
  }

  @Test
  void nullRecipientDirectoryResultIsRejected() {

    assertThatThrownBy(() -> service.enqueueAlert(REVIEW_ID, NOW, () -> null))
        .isInstanceOf(IllegalStateException.class);

    verifyNoInteractions(queue);
  }

  @Test
  void blankRecipientIsRejectedBeforeScheduling() {

    assertThatThrownBy(() -> service.enqueueAlert(REVIEW_ID, NOW, () -> List.of("dpo-1", " ")))
        .isInstanceOf(IllegalStateException.class);

    verifyNoInteractions(queue);
  }

  @Test
  void nullRecipientIsRejectedBeforeScheduling() {

    assertThatThrownBy(
            () -> service.enqueueAlert(REVIEW_ID, NOW, () -> Arrays.asList("dpo-1", null)))
        .isInstanceOf(IllegalStateException.class);

    verifyNoInteractions(queue);
  }

  @Test
  void invalidReviewIdIsRejected() {

    assertThatThrownBy(() -> service.enqueueAlert("invalid-review", NOW, () -> List.of("dpo-1")))
        .isInstanceOf(IllegalArgumentException.class);

    verifyNoInteractions(queue);
  }

  @Test
  void missingOccurrenceTimeIsRejected() {

    assertThatThrownBy(() -> service.enqueueAlert(REVIEW_ID, null, () -> List.of("dpo-1")))
        .isInstanceOf(IllegalArgumentException.class);

    verifyNoInteractions(queue);
  }

  @Test
  void directoryFailureDoesNotSchedulePartialAlert() {

    assertThatThrownBy(() ->
            service.enqueueAlert(
                REVIEW_ID,
                NOW,
                () -> {
                  throw new IllegalStateException("directory unavailable");
                }))
        .isInstanceOf(IllegalStateException.class);

    verifyNoInteractions(queue);
    verifyNoInteractions(tx);
  }
}
