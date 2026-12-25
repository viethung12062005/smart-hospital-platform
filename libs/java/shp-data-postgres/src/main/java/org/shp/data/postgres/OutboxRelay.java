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

  private final JdbcClient jdbc;
  private final TransactionTemplate tx;
  private final EventPublisher publisher;
  private final Clock clock;
  private final int batchSize;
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
    this.jdbc = jdbc;
    this.tx = tx;
    this.publisher = publisher;
    this.clock = clock;
    this.batchSize = batchSize;
    this.pollInterval = pollInterval;
    this.maxBackoff = Duration.ofSeconds(30);
  }

  /**
   * Heads are computed and locked in one statement. Under READ COMMITTED a row that another replica
   * holds, or published after this snapshot, is still unpublished for the sub-query, so its
   * successor is not a head; the lock re-checks {@code published_at} on the row itself.
   */
  static final String CLAIM =
      """
      SELECT o.id, o.event_type, o.subject, o.payload::text,
          o.payload - '{specversion,id,source,type,subject,time,datacontenttype,dataschema,traceparent,data}'::text[] <> '{}'::jsonb
      FROM outbox o
      WHERE o.published_at IS NULL AND o.id IN (
          SELECT DISTINCT ON (subject) id FROM outbox
          WHERE published_at IS NULL AND subject <> ALL (?)
          ORDER BY subject, occurred_at, id)
      ORDER BY o.occurred_at, o.id
      LIMIT ?
      FOR UPDATE SKIP LOCKED\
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

  /**
   * One publish round; returns the number of events published. Throws {@link
   * OutboxPublishException} (after recording) if any event was not confirmed.
   */
  public synchronized int relayOnce() {
    int[] sent = {0};
    RuntimeException[] failure = {null};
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
              .params(blocked, batchSize)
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
      failure[0] = publish(claimed, confirmed);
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
   * Publishes the claimed rows, collects the confirmed ids, records the others and delays their
   * subjects; returns the first failure. Rows without a result were not attempted.
   */
  private RuntimeException publish(List<StoredEvent> claimed, List<UUID> confirmed) {
    List<RuntimeException> results;
    try {
      results = publisher.publishBatch(claimed);
    } catch (RuntimeException e) {
      results = List.of(e);
    }
    RuntimeException first = null;
    for (int i = 0; i < results.size(); i++) {
      StoredEvent event = claimed.get(i);
      UUID id = UUID.fromString(event.id());
      RuntimeException e = results.get(i);
      if (e == null) {
        confirmed.add(id);
        waiting.remove(event.subject());
        continue;
      }
      Backoff previous = waiting.get(event.subject());
      Duration delay = previous == null ? pollInterval : previous.delay().multipliedBy(2);
      delay = delay.compareTo(maxBackoff) > 0 ? maxBackoff : delay;
      waiting.put(event.subject(), new Backoff(clock.instant().plus(delay), delay));
      String err = (e.getClass().getSimpleName() + ": " + e.getMessage());
      LOG.warn("Outbox event {} of type {} not published: {}", id, event.type(), err);
      // attempts is a smallint: stay at its maximum, an overflow would roll the whole batch back
      jdbc.sql(
              "UPDATE outbox SET attempts = LEAST(attempts, 32766) + 1, last_error = ? WHERE id = ?")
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
        // something went out: the next event of those subjects may be waiting
        delay = sent > 0 ? Duration.ZERO : pollInterval;
      } catch (OutboxPublishException e) {
        if (e.publishedBeforeFailure() > 0) {
          delay = Duration.ZERO; // the bus works: only the failed subjects wait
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

    OutboxPublishException(int publishedBeforeFailure, Throwable cause) {
      super("Could not publish event from outbox", cause);
      this.publishedBeforeFailure = publishedBeforeFailure;
    }

    public int publishedBeforeFailure() {
      return publishedBeforeFailure;
    }
  }
}
