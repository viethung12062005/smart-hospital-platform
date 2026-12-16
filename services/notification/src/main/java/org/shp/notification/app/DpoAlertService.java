package org.shp.notification.app;

import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.shp.notification.infra.MongoDpoAlertQueue;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class DpoAlertService {

  private final MongoDpoAlertQueue queue;
  private final TransactionTemplate tx;

  public DpoAlertService(MongoDpoAlertQueue queue, TransactionTemplate tx) {

    this.queue = queue;
    this.tx = tx;
  }

  /**
   * Schedules both required delivery channels for every authorized DPO recipient.
   *
   * <p>An empty recipient directory is a failure, not a successfully handled alert.
   */
  public void enqueueAlert(String reviewId, Instant occurredAt, DpoRecipientDirectory directory) {

    validateReviewId(reviewId);

    if (occurredAt == null || directory == null) {
      throw new IllegalArgumentException("Invalid break-glass alert");
    }

    List<String> resolved = directory.activeRecipients();

    if (resolved == null || resolved.isEmpty()) {
      throw new IllegalStateException("No authorized DPO recipient available");
    }

    Set<String> recipients = new LinkedHashSet<>();

    for (String recipient : resolved) {

      if (recipient == null || recipient.isBlank()) {
        throw new IllegalStateException("Invalid DPO recipient reference");
      }

      recipients.add(recipient);
    }

    tx.executeWithoutResult(status -> {
      for (String recipient : recipients) {
        queue.enqueue(reviewId, recipient, occurredAt);
      }
    });
  }

  private static void validateReviewId(String reviewId) {

    if (reviewId == null || reviewId.isBlank()) {
      throw new IllegalArgumentException("Review ID is required");
    }

    try {
      UUID parsed = UUID.fromString(reviewId);

      if (!parsed.toString().equals(reviewId)) {
        throw new IllegalArgumentException();
      }

    } catch (IllegalArgumentException e) {
      throw new IllegalArgumentException("Invalid review ID");
    }
  }
}
