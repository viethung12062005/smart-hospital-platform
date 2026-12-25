package org.shp.data.postgres;

import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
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
 * gets {@code attempts}/{@code last_error} (never the payload) and its subject waits with
 * exponential backoff while the other subjects go on. The waiting times live in this instance only:
 * after a restart, or on another replica, the row is simply tried again. At-least-once delivery:
 * consumers must be idempotent.
 */
public final class OutboxRelay implements SmartLifecycle {
  private static final Logger LOG = LoggerFactory.getLogger(OutboxRelay.class);
  static final int DEFAULT_MAX_WAITING = 10_000;

  private final JdbcClient jdbc;
  private final TransactionTemplate tx;
  private final EventPublisher publisher;
  private final Clock clock;
  private final int batchSize;
  private final int candidateLimit;
  private final int maxWaiting;
  private final Duration pollInterval;
  private final Duration maxBackoff;
  private final AtomicBoolean running = new AtomicBoolean();
  private final Map<String, Backoff> waiting = new HashMap<>();
  private Thread worker;

  public OutboxRelay(
      JdbcClient jdbc,
      TransactionTemplate tx,
      EventPublisher publisher,
      Clock clock,
      int batchSize,
      Duration pollInterval) {
    this(jdbc, tx, publisher, clock, batchSize, pollInterval, DEFAULT_MAX_WAITING);
  }

  OutboxRelay(
      JdbcClient jdbc,
      TransactionTemplate tx,
      EventPublisher publisher,
      Clock clock,
      int batchSize,
      Duration pollInterval,
      int maxWaiting) {
    this.jdbc = jdbc;
    this.tx = tx;
    this.publisher = publisher;
    this.clock = clock;
    this.batchSize = batchSize;
    this.candidateLimit = Math.max(batchSize * 10, 1000);
    this.maxWaiting = maxWaiting;
    this.pollInterval = pollInterval;
    this.maxBackoff = Duration.ofSeconds(30);
  }

  /**
   * Walks unpublished rows in {@code (occurred_at, id)} order over {@code ix_outbox_unpublished},
   * filters out blocked subjects via a hashable anti-join, bounds the candidate window so heavily
   * skewed backlogs do not scan the whole table, and keeps a row only when no older unpublished row
   * exists for the same subject (backed by {@code ix_outbox_unpublished_subject}). Under READ
   * COMMITTED a row locked by another replica is still unpublished for the {@code NOT EXISTS}
   * check, so its successor is not eligible; {@code FOR UPDATE OF o SKIP LOCKED} re-checks {@code
   * published_at} on the row itself.
   */
  static final String CLAIM =
      """
      WITH candidates AS (
          SELECT o.id, o.occurred_at, o.subject
          FROM outbox o
          WHERE o.published_at IS NULL
            AND NOT (o.subject IN (SELECT x FROM unnest(?::text[]) AS t(x) WHERE x IS NOT NULL))
          ORDER BY o.occurred_at, o.id
          LIMIT ?
      )
      SELECT o.id, o.event_type, o.subject, o.payload::text,
          o.payload - '{specversion,id,source,type,subject,time,datacontenttype,dataschema,traceparent,data}'::text[] <> '{}'::jsonb
      FROM candidates c
      JOIN outbox o ON o.id = c.id
      WHERE o.published_at IS NULL
        AND NOT EXISTS (
            SELECT 1 FROM outbox earlier
            WHERE earlier.published_at IS NULL
              AND earlier.subject = c.subject
              AND (earlier.occurred_at, earlier.id) < (c.occurred_at, c.id))
      ORDER BY c.occurred_at, c.id
      LIMIT ?
      FOR UPDATE OF o SKIP LOCKED\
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

  private record Backoff(Instant until, Duration delay) {}

  private record PublishOutcome(
      RuntimeException firstFailure, boolean individualRefusal, boolean waitingCapped) {}

  /**
   * One publish round; returns the number of events published. Throws {@link
   * OutboxPublishException} (after recording) if any event was not confirmed.
   */
  public synchronized int relayOnce() {
    int[] sent = {0};
    PublishOutcome[] outcome = {null};
    Instant started = clock.instant();
    // an entry not renewed long after it expired belongs to a row another replica has published
    waiting.values().removeIf(b -> b.until().plus(maxBackoff).isBefore(started));
    tx.executeWithoutResult(status -> {
      String[] blocked =
          waiting.entrySet().stream()
              .filter(e -> e.getValue().until().isAfter(started))
              .map(Map.Entry::getKey)
              .toArray(String[]::new);
      List<StoredEvent> claimed =
          jdbc.sql(CLAIM)
              .params(blocked, candidateLimit, batchSize)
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
      boolean continueImmediately =
          sent[0] > 0 || (outcome[0].individualRefusal() && !outcome[0].waitingCapped());
      throw new OutboxPublishException(sent[0], continueImmediately, outcome[0].firstFailure());
    }
    return sent[0];
  }

  /**
   * Publishes the claimed rows, collects the confirmed ids, records the others and delays their
   * subjects (up to {@code maxWaiting}); returns the first failure and whether any row was refused
   * individually by the broker. Rows without a result were not attempted.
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
    boolean waitingCapped = false;
    for (int i = 0; i < results.size(); i++) {
      StoredEvent event = claimed.get(i);
      UUID id = UUID.fromString(event.id());
      RuntimeException e = results.get(i);
      if (e == null) {
        confirmed.add(id);
        waiting.remove(event.subject());
        continue;
      }
      if (e instanceof EventRejectedException) {
        individualRefusal = true;
      }
      if (!deferSubject(event.subject(), clock.instant())) {
        waitingCapped = true;
      }
      String err = (e.getClass().getSimpleName() + ": " + e.getMessage());
      LOG.warn("Outbox event {} of type {} not published: {}", id, event.type(), err);
      // attempts is a smallint: stay at its maximum, an overflow would roll the whole batch back
      jdbc.sql(
              "UPDATE outbox SET attempts = LEAST(attempts, 32766) + 1, last_error = ? WHERE id = ?")
          .params(err.length() > 500 ? err.substring(0, 500) : err, id)
          .update();
      first = first == null ? e : first;
    }
    if (waitingCapped) {
      LOG.warn(
          "Outbox relay blocked-subject cap ({}) reached; throttling retries with global backoff",
          maxWaiting);
    }
    return new PublishOutcome(first, individualRefusal, waitingCapped);
  }

  /**
   * Records or extends per-subject backoff. When {@code waiting} is at {@code maxWaiting}, expired
   * entries are evicted first; if still full, the new subject is not stored and {@code false} is
   * returned so the loop backs off globally instead of spinning.
   */
  private boolean deferSubject(String subject, Instant now) {
    Backoff previous = waiting.get(subject);
    if (previous != null) {
      Duration delay = previous.delay().multipliedBy(2);
      delay = delay.compareTo(maxBackoff) > 0 ? maxBackoff : delay;
      waiting.put(subject, new Backoff(now.plus(delay), delay));
      return true;
    }
    if (waiting.size() >= maxWaiting) {
      waiting.values().removeIf(b -> !b.until().isAfter(now));
    }
    if (waiting.size() >= maxWaiting) {
      return false;
    }
    waiting.put(subject, new Backoff(now.plus(pollInterval), pollInterval));
    return true;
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
          delay = Duration.ZERO; // the bus answered: proceed with non-waiting subjects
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
