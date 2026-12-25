package org.shp.data.postgres;

import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import org.shp.events.CloudEvents;
import org.shp.events.EventPublisher;
import org.shp.events.EventRejectedException;
import org.shp.events.StoredEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Outbox relay → bus. Each round locks, with {@code FOR UPDATE SKIP LOCKED}, at most the oldest
 * unpublished row of each subject, so replicas share the work and a later event never overtakes an
 * earlier one. The rows go out as one batch and only the confirmed ones are marked. A failed row
 * gets {@code attempts}/{@code last_error} (never the payload) and {@code next_attempt_at} with
 * exponential backoff; until it is published the later events of its subject wait, and the other
 * subjects go on. At-least-once delivery: consumers must be idempotent. The {@code outbox} table
 * needs the column {@code next_attempt_at} (scheduling: migration V006).
 */
public final class OutboxRelay implements SmartLifecycle {
  private static final Logger LOG = LoggerFactory.getLogger(OutboxRelay.class);

  private final JdbcClient jdbc;
  private final TransactionTemplate tx;
  private final EventPublisher publisher;
  private final Clock clock;
  private final int batchSize;
  private final int candidateLimit;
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
    this.candidateLimit = Math.max(batchSize * 10, 1000);
    this.pollInterval = pollInterval;
    this.maxBackoff = Duration.ofSeconds(30);
  }

  /**
   * The candidates are two bounded windows: rows that never failed, oldest first, without the later
   * events of a failed subject, and failed rows whose retry time has come. A waiting row is in
   * neither. Both are then taken in the order in which they became due ({@code occurred_at}, or
   * {@code next_attempt_at} for a retry), so neither new events nor retries can starve the other. A
   * row is claimed only when no older unpublished row exists for its subject. Under READ COMMITTED
   * a row locked by another replica is still unpublished for that check, so its successor is not
   * eligible; {@code FOR UPDATE OF o SKIP LOCKED} re-checks {@code published_at} and {@code
   * next_attempt_at} on the row itself.
   */
  static final String CLAIM =
      """
      WITH candidates AS (
          (SELECT o.id, o.occurred_at, o.subject, o.occurred_at AS due_at
          FROM outbox o
          WHERE o.published_at IS NULL
            AND o.next_attempt_at IS NULL
            AND NOT EXISTS (
                SELECT 1 FROM outbox failed
                WHERE failed.published_at IS NULL
                  AND failed.next_attempt_at IS NOT NULL
                  AND failed.subject = o.subject
                  AND (failed.occurred_at, failed.id) < (o.occurred_at, o.id))
          ORDER BY o.occurred_at, o.id
          LIMIT :window)
          UNION ALL
          (SELECT d.id, d.occurred_at, d.subject, d.next_attempt_at
          FROM outbox d
          WHERE d.published_at IS NULL AND d.next_attempt_at <= :now
            AND NOT EXISTS (
                SELECT 1 FROM outbox older
                WHERE older.published_at IS NULL
                  AND older.subject = d.subject
                  AND (older.occurred_at, older.id) < (d.occurred_at, d.id))
          ORDER BY d.next_attempt_at, d.id
          LIMIT :window)
      )
      SELECT o.id, o.event_type, o.subject, o.payload::text,
          o.payload - '{specversion,id,source,type,subject,time,datacontenttype,dataschema,traceparent,data}'::text[] <> '{}'::jsonb
      FROM candidates c
      JOIN outbox o ON o.id = c.id
      WHERE o.published_at IS NULL
        AND (o.next_attempt_at IS NULL OR o.next_attempt_at <= :now)
        AND NOT EXISTS (
            SELECT 1 FROM outbox earlier
            WHERE earlier.published_at IS NULL
              AND earlier.subject = c.subject
              AND (earlier.occurred_at, earlier.id) < (c.occurred_at, c.id))
      ORDER BY c.due_at, c.id
      LIMIT :batch
      FOR UPDATE OF o SKIP LOCKED\
      """;

  /** {@code attempts} is still the old value here: the first wait is one poll interval. */
  private static final String RECORD_FAILURE =
      """
      UPDATE outbox
      SET attempts = LEAST(attempts, 32766) + 1,
          last_error = :error,
          next_attempt_at = CAST(:now AS timestamptz)
              + make_interval(secs => LEAST(:first * power(2, LEAST(attempts, 20)), :max))
      WHERE id = :id\
      """;

  /**
   * The stored JSON goes out as it is, unless it must be written again from the envelope: it has a
   * field outside of it, or the spaces of the {@code jsonb} text form take it over the size limit.
   */
  private static String wire(String json, boolean foreignFields) {
    boolean tooBig =
        json.length() > CloudEvents.MAX_BYTES / 3
            && json.getBytes(StandardCharsets.UTF_8).length > CloudEvents.MAX_BYTES;
    if (!foreignFields && !tooBig) {
      return json;
    }
    try {
      return CloudEvents.toJson(CloudEvents.parse(json));
    } catch (RuntimeException e) {
      return json; // not an event: the publisher or the consumer refuses it
    }
  }

  private record PublishOutcome(RuntimeException firstFailure, boolean individualRefusal) {}

  /**
   * One publish round; returns the number of events published. Throws {@link
   * OutboxPublishException} (after recording) if any event was not confirmed.
   */
  public synchronized int relayOnce() {
    int[] sent = {0};
    PublishOutcome[] outcome = {null};
    tx.executeWithoutResult(status -> {
      List<StoredEvent> claimed =
          jdbc.sql(CLAIM)
              .param("now", Timestamp.from(clock.instant()))
              .param("window", candidateLimit)
              .param("batch", batchSize)
              .query((rs, i) ->
                  new StoredEvent(
                      rs.getString(1),
                      rs.getString(2),
                      rs.getString(3),
                      wire(rs.getString(4), rs.getBoolean(5))))
              .list();
      if (claimed.isEmpty()) {
        return;
      }
      List<UUID> confirmed = new ArrayList<>(claimed.size());
      outcome[0] = publish(claimed, confirmed);
      if (!confirmed.isEmpty()) {
        jdbc.sql("UPDATE outbox SET published_at = ? WHERE id = ANY(?)")
            .params(Timestamp.from(clock.instant()), confirmed.toArray(UUID[]::new))
            .update();
      }
      sent[0] = confirmed.size();
    }); // commit: keep the published rows and the failure counter
    if (outcome[0] != null && outcome[0].firstFailure() != null) {
      boolean continueImmediately = sent[0] > 0 || outcome[0].individualRefusal();
      throw new OutboxPublishException(sent[0], continueImmediately, outcome[0].firstFailure());
    }
    return sent[0];
  }

  /**
   * Publishes the claimed rows, collects the confirmed ids and records the others with their retry
   * time; returns the first failure and whether any row was refused individually by the broker.
   * Rows without a result were not attempted.
   */
  private PublishOutcome publish(List<StoredEvent> claimed, List<UUID> confirmed) {
    List<RuntimeException> results;
    try {
      results = publisher.publishBatch(claimed);
    } catch (RuntimeException e) {
      results = List.of(e);
    }
    RuntimeException first = null;
    boolean individualRefusal = false;
    for (int i = 0; i < results.size(); i++) {
      StoredEvent event = claimed.get(i);
      UUID id = UUID.fromString(event.id());
      RuntimeException e = results.get(i);
      if (e == null) {
        confirmed.add(id);
        continue;
      }
      if (e instanceof EventRejectedException) {
        individualRefusal = true;
      }
      String err = (e.getClass().getSimpleName() + ": " + e.getMessage());
      LOG.warn("Outbox event {} of type {} not published: {}", id, event.type(), err);
      // attempts is a smallint: stay at its maximum, an overflow would roll the whole batch back
      jdbc.sql(RECORD_FAILURE)
          .param("error", err.length() > 500 ? err.substring(0, 500) : err)
          .param("now", Timestamp.from(clock.instant()))
          .param("first", pollInterval.toMillis() / 1000.0)
          .param("max", maxBackoff.toMillis() / 1000.0)
          .param("id", id)
          .update();
      first = first == null ? e : first;
    }
    return new PublishOutcome(first, individualRefusal);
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
        // something went out: the next event of those subjects may be waiting
        delay = sent > 0 ? Duration.ZERO : pollInterval;
      } catch (OutboxPublishException e) {
        if (e.continueImmediately()) {
          delay = Duration.ZERO; // the bus answered: go on with the rows that are due
        } else {
          delay = backoff(delay);
        }
      } catch (RuntimeException e) {
        LOG.warn("Outbox relay failed; will retry with backoff", e);
        delay = backoff(delay);
      }
      try {
        Thread.sleep(delay);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return;
      }
    }
  }

  private Duration backoff(Duration delay) {
    long next = Math.max(delay.toMillis(), pollInterval.toMillis()) * 2;
    return Duration.ofMillis(Math.min(next, maxBackoff.toMillis()));
  }

  /** Some events were not confirmed; the others of the round are still marked as published. */
  public static final class OutboxPublishException extends RuntimeException {
    private static final long serialVersionUID = 1L;
    private final int publishedBeforeFailure;
    private final boolean continueImmediately;

    OutboxPublishException(
        int publishedBeforeFailure, boolean continueImmediately, Throwable cause) {
      super("Could not publish event from outbox", cause);
      this.publishedBeforeFailure = publishedBeforeFailure;
      this.continueImmediately = continueImmediately;
    }

    public int publishedBeforeFailure() {
      return publishedBeforeFailure;
    }

    boolean continueImmediately() {
      return continueImmediately;
    }
  }
}
