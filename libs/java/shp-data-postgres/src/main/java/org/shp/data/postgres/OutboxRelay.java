package org.shp.data.postgres;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import org.shp.events.EventPublisher;
import org.shp.events.StoredEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Outbox relay → bus. Each round: lock up to {@code batchSize} unpublished rows with {@code FOR
 * UPDATE SKIP LOCKED} (many replicas run in parallel without duplicates), publish in time order in
 * runs of distinct subjects, mark the confirmed rows in one statement. A row is marked only after
 * its own confirm. Bus failure: record {@code attempts}/{@code last_error} (never the payload),
 * STOP after that run (preserving order per subject), retry with backoff. At-least-once delivery:
 * consumers must be idempotent.
 */
public final class OutboxRelay implements SmartLifecycle {
  private static final Logger LOG = LoggerFactory.getLogger(OutboxRelay.class);

  private final JdbcClient jdbc;
  private final TransactionTemplate tx;
  private final EventPublisher publisher;
  private final Clock clock;
  private final int batchSize;
  private final Duration pollInterval;
  private final Duration maxBackoff;
  private final AtomicBoolean running = new AtomicBoolean();
  private Thread worker;

  public OutboxRelay(
      JdbcClient jdbc,
      TransactionTemplate tx,
      EventPublisher publisher,
      Clock clock,
      int batchSize,
      Duration pollInterval) {
    this.jdbc = jdbc;
    this.tx = tx;
    this.publisher = publisher;
    this.clock = clock;
    this.batchSize = batchSize;
    this.pollInterval = pollInterval;
    this.maxBackoff = Duration.ofSeconds(30);
  }

  /**
   * One publish round; returns the number of events published. Throws {@link
   * OutboxPublishException} (after recording) if the bus fails midway.
   */
  public int relayOnce() {
    int[] sent = {0};
    RuntimeException[] failure = {null};
    tx.executeWithoutResult(status -> {
      List<StoredEvent> claimed =
          jdbc.sql(
                  "SELECT id, event_type, subject, payload::text FROM outbox WHERE published_at IS NULL ORDER BY occurred_at, id LIMIT ? FOR UPDATE SKIP LOCKED")
              .param(batchSize)
              .query((rs, i) ->
                  new StoredEvent(
                      rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4)))
              .list();
      List<UUID> confirmed = new ArrayList<>(claimed.size());
      int from = 0;
      while (from < claimed.size() && failure[0] == null) {
        int to = endOfRun(claimed, from);
        failure[0] = publish(claimed.subList(from, to), confirmed);
        from = to;
      }
      if (!confirmed.isEmpty()) {
        jdbc.sql("UPDATE outbox SET published_at = ? WHERE id = ANY(?)")
            .params(Timestamp.from(clock.instant()), confirmed.toArray(UUID[]::new))
            .update();
      }
      sent[0] = confirmed.size();
    }); // commit: keep the published rows and the failure counter
    if (failure[0] != null) {
      throw new OutboxPublishException(sent[0], failure[0]);
    }
    return sent[0];
  }

  /**
   * End of the longest run from {@code from} with no subject twice: only such events may be in
   * flight together, else a failed one could be overtaken by a later one of the same aggregate.
   */
  private static int endOfRun(List<StoredEvent> events, int from) {
    Set<String> subjects = new HashSet<>();
    int to = from;
    while (to < events.size() && subjects.add(events.get(to).subject())) {
      to++;
    }
    return to;
  }

  /**
   * Publishes one run, collects the confirmed ids, records the others; returns the first failure.
   */
  private RuntimeException publish(List<StoredEvent> run, List<UUID> confirmed) {
    List<RuntimeException> results;
    try {
      results = publisher.publishBatch(run);
    } catch (RuntimeException e) {
      results = List.of(e);
    }
    RuntimeException first = null;
    for (int i = 0; i < results.size(); i++) {
      UUID id = UUID.fromString(run.get(i).id());
      RuntimeException e = results.get(i);
      if (e == null) {
        confirmed.add(id);
        continue;
      }
      String err = (e.getClass().getSimpleName() + ": " + e.getMessage());
      jdbc.sql("UPDATE outbox SET attempts = attempts + 1, last_error = ? WHERE id = ?")
          .params(err.length() > 500 ? err.substring(0, 500) : err, id)
          .update();
      first = first == null ? e : first;
    }
    return first;
  }

  @Override
  public void start() {
    if (running.compareAndSet(false, true)) {
      worker = Thread.ofVirtual().name("shp-outbox-relay").start(this::loop);
    }
  }

  @Override
  public void stop() {
    running.set(false);
    if (worker != null) {
      worker.interrupt();
    }
  }

  @Override
  public boolean isRunning() {
    return running.get();
  }

  private void loop() {
    Duration delay = pollInterval;
    while (running.get()) {
      try {
        int sent = relayOnce();
        delay =
            sent >= batchSize
                ? Duration.ZERO
                : pollInterval; // more work: publish again immediately
      } catch (RuntimeException e) {
        LOG.warn("Outbox relay failed; will retry with backoff", e);
        long next = Math.max(delay.toMillis(), pollInterval.toMillis()) * 2;
        delay = Duration.ofMillis(Math.min(next, maxBackoff.toMillis()));
      }
      try {
        Thread.sleep(delay);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return;
      }
    }
  }

  /** Bus rejected one event; earlier events in the round are still marked as published. */
  public static final class OutboxPublishException extends RuntimeException {
    private static final long serialVersionUID = 1L;
    private final int publishedBeforeFailure;

    OutboxPublishException(int publishedBeforeFailure, Throwable cause) {
      super("Could not publish event from outbox", cause);
      this.publishedBeforeFailure = publishedBeforeFailure;
    }

    public int publishedBeforeFailure() {
      return publishedBeforeFailure;
    }
  }
}
