package org.shp.notification.infra;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.Optional;
import org.bson.Document;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.FindAndModifyOptions;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.stereotype.Repository;

@Repository
public class MongoReminderWorkQueue {

  private static final String COLLECTION = "reminders";
  private static final Duration LOCK_DURATION = Duration.ofMinutes(2);

  /**
   * Claims that may end with an unknown provider outcome before the reminder is dead-lettered. The
   * provider can have accepted each of them, so AC-07.2 (at most one duplicate) allows two.
   */
  private static final int MAX_UNKNOWN_OUTCOMES = 2;

  /**
   * Endless-loop guard. A claim that expires with no provider call in progress gives its attempt
   * back, so a reminder that keeps stopping its worker would be claimed forever. The 20th such
   * interruption dead-letters it instead; the document is kept for a manual retry (N7).
   */
  private static final int MAX_PRE_SEND_INTERRUPTIONS = 20;

  private static final String PUSH = "push";

  private static final Logger LOG = LoggerFactory.getLogger(MongoReminderWorkQueue.class);

  private final MongoTemplate mongoTemplate;
  private final Clock clock;

  public MongoReminderWorkQueue(MongoTemplate mongoTemplate) {
    this(mongoTemplate, Clock.systemUTC());
  }

  @Autowired
  public MongoReminderWorkQueue(MongoTemplate mongoTemplate, Clock clock) {
    this.mongoTemplate = mongoTemplate;
    this.clock = clock;
  }

  /**
   * Atomically claims the earliest due reminder. MongoDB guarantees atomicity for this
   * single-document update.
   */
  public Optional<Document> claimNext() {
    Instant now = clock.instant();
    Query query =
        Query.query(
            Criteria.where("status")
                .is("scheduled")
                .and("dueAt")
                .lte(Date.from(now))
                .and("attempts")
                .lt(5));
    query.with(Sort.by(Sort.Direction.ASC, "dueAt"));

    Update update =
        new Update()
            .set("status", "sending")
            .set("lockedUntil", Date.from(now.plus(LOCK_DURATION)))
            .set("updatedAt", Date.from(now))
            .inc("attempts", 1);

    Document claimed =
        mongoTemplate.findAndModify(
            query,
            update,
            FindAndModifyOptions.options().returnNew(true),
            Document.class,
            COLLECTION);

    return Optional.ofNullable(claimed);
  }

  /**
   * Marks, before a provider is called, that the outcome of this claim is unknown until it is
   * persisted. The caller must not send when this returns false.
   *
   * @return true when the claim is still owned by the caller
   */
  public boolean beginSend(Document claimed, String channel) {
    Instant now = clock.instant();
    Update update =
        new Update()
            .set("sendStartedAt", Date.from(now))
            .set("sendChannel", channel)
            .set("updatedAt", Date.from(now));

    return mongoTemplate.updateFirst(ownedClaim(claimed, now), update, COLLECTION).getMatchedCount()
        == 1;
  }

  /** Clears the marker after a definite failure. */
  public boolean endSend(Document claimed) {
    Instant now = clock.instant();
    Update update = new Update().set("sendStartedAt", null).set("updatedAt", Date.from(now));

    return mongoTemplate.updateFirst(ownedClaim(claimed, now), update, COLLECTION).getMatchedCount()
        == 1;
  }

  /**
   * Records an unknown push outcome while keeping the claim, so that it counts against the bound
   * before the fallback channel is called, even if this worker stops in between. Also updates
   * {@code unknownOutcomes} in {@code claimed}.
   *
   * @return true when the claim is still owned by the caller
   */
  public boolean recordUnknownPush(Document claimed) {
    Instant now = clock.instant();
    Update update =
        new Update()
            .set("sendStartedAt", null)
            .set("unknownChannel", PUSH)
            .set("updatedAt", Date.from(now))
            .inc("unknownOutcomes", 1);

    boolean owned =
        mongoTemplate.updateFirst(ownedClaim(claimed, now), update, COLLECTION).getMatchedCount()
            == 1;

    if (owned) {
      claimed.put("unknownOutcomes", unknownOutcomes(claimed) + 1);
    }

    return owned;
  }

  /** Unknown provider outcomes counted on a reminder; the field is absent until the first one. */
  public static int unknownOutcomes(Document reminder) {
    return reminder.get("unknownOutcomes") instanceof Number n ? n.intValue() : 0;
  }

  /**
   * Releases reminders whose workers stopped before completing them.
   *
   * <p>A claim interrupted with no provider call in progress goes back to the queue and gets its
   * attempt back, bounded by {@link #MAX_PRE_SEND_INTERRUPTIONS}. A claim interrupted during or
   * after a provider call has an unknown outcome: it keeps the attempt and is resent once, and the
   * next unknown outcome dead-letters the reminder.
   */
  public long recoverExpiredClaims() {
    Instant now = clock.instant();

    // Dead-letter branches run first, so that a reminder requeued below is not counted twice.
    long unknownDeadLettered =
        update(
            expiredClaims(
                now,
                Criteria.where("sendStartedAt")
                    .ne(null)
                    .and("unknownOutcomes")
                    .gte(MAX_UNKNOWN_OUTCOMES - 1)),
            deadLetter(now).set("sendStartedAt", null).inc("unknownOutcomes", 1));

    if (unknownDeadLettered > 0) {
      LOG.warn(
          "Dead-lettered {} reminder(s) after repeated unknown send outcomes", unknownDeadLettered);
    }

    long exhausted =
        update(
            expiredClaims(now, Criteria.where("sendStartedAt").ne(null).and("attempts").gte(5)),
            deadLetter(now).set("sendStartedAt", null).inc("unknownOutcomes", 1));

    long looping =
        update(
            expiredClaims(
                now,
                Criteria.where("sendStartedAt")
                    .is(null)
                    .and("preSendInterruptions")
                    .gte(MAX_PRE_SEND_INTERRUPTIONS - 1)),
            deadLetter(now).inc("preSendInterruptions", 1));

    if (looping > 0) {
      LOG.warn("Dead-lettered {} reminder(s) whose workers kept stopping before a send", looping);
    }

    long resentPush =
        update(
            expiredClaims(
                now,
                Criteria.where("sendStartedAt")
                    .ne(null)
                    .and("attempts")
                    .lt(5)
                    .and("sendChannel")
                    .is(PUSH)),
            requeue(now)
                .set("sendStartedAt", null)
                .set("unknownChannel", PUSH)
                .inc("unknownOutcomes", 1));

    long resentOther =
        update(
            expiredClaims(
                now,
                Criteria.where("sendStartedAt")
                    .ne(null)
                    .and("attempts")
                    .lt(5)
                    .and("sendChannel")
                    .ne(PUSH)),
            requeue(now).set("sendStartedAt", null).inc("unknownOutcomes", 1));

    long unsent =
        update(
            expiredClaims(now, Criteria.where("sendStartedAt").is(null)),
            requeue(now).inc("attempts", -1).inc("preSendInterruptions", 1));

    return unknownDeadLettered + exhausted + looping + resentPush + resentOther + unsent;
  }

  private long update(Query query, Update update) {
    return mongoTemplate.updateMulti(query, update, COLLECTION).getModifiedCount();
  }

  private static Query expiredClaims(Instant now, Criteria condition) {
    return Query.query(
        new Criteria()
            .andOperator(
                Criteria.where("status").is("sending").and("lockedUntil").lt(Date.from(now)),
                condition));
  }

  private static Update deadLetter(Instant now) {
    return new Update()
        .set("status", "dead-lettered")
        .set("lockedUntil", null)
        .set("updatedAt", Date.from(now))
        .set("completedAt", Date.from(now));
  }

  private static Update requeue(Instant now) {
    return new Update()
        .set("status", "scheduled")
        .set("lockedUntil", null)
        .set("updatedAt", Date.from(now));
  }

  /** Matches the claim only while its attempt number and unexpired lock are unchanged. */
  private static Query ownedClaim(Document claimed, Instant now) {
    return Query.query(
        Criteria.where("_id")
            .is(claimed.get("_id"))
            .and("status")
            .is("sending")
            .and("attempts")
            .is(((Number) claimed.get("attempts")).intValue())
            .and("lockedUntil")
            .is(claimed.get("lockedUntil"))
            .gt(Date.from(now)));
  }

  /**
   * Persists the result of one claimed attempt.
   *
   * <p>The attempt number and lock must still match, so an old worker cannot overwrite a reminder
   * reclaimed by another worker.
   */
  public boolean finishAttempt(
      Document claimed,
      java.util.List<Document> deliveries,
      Instant finishedAt,
      boolean sent,
      boolean permanentFailure) {

    return finishAttemptInternal(claimed, deliveries, finishedAt, sent, permanentFailure, false);
  }

  /** Atomically records an ambiguous result and applies the same bound as claim recovery. */
  public boolean finishUnknownAttempt(
      Document claimed, java.util.List<Document> deliveries, Instant finishedAt) {
    return finishAttemptInternal(claimed, deliveries, finishedAt, false, false, true);
  }

  private boolean finishAttemptInternal(
      Document claimed,
      java.util.List<Document> deliveries,
      Instant finishedAt,
      boolean sent,
      boolean permanentFailure,
      boolean unknownOutcome) {
    int attempt = ((Number) claimed.get("attempts")).intValue();
    int previousUnknown = unknownOutcomes(claimed);

    if (attempt < 1 || attempt > 5) {
      throw new IllegalArgumentException("Attempt must be between 1 and 5");
    }

    Query query = ownedClaim(claimed, clock.instant());

    Update update =
        new Update()
            .set("updatedAt", Date.from(finishedAt))
            .set("lockedUntil", null)
            .set("sendStartedAt", null);

    if (unknownOutcome) {
      update.inc("unknownOutcomes", 1);

      // An unknown outcome ends the claim, so it belongs to the last delivery.
      if (!deliveries.isEmpty()
          && PUSH.equals(deliveries.get(deliveries.size() - 1).getString("channel"))) {
        update.set("unknownChannel", PUSH);
      }
    }

    if (!deliveries.isEmpty()) {
      update.push("deliveries").each(deliveries.toArray());
    }

    if (sent) {
      update.set("status", "sent");
      update.set("completedAt", Date.from(finishedAt));
    } else if (permanentFailure
        || attempt == 5
        || (unknownOutcome && previousUnknown >= MAX_UNKNOWN_OUTCOMES - 1)) {
      update.set("status", "dead-lettered");
      update.set("completedAt", Date.from(finishedAt));
    } else {
      long[] backoffMinutes = {1, 5, 15, 60};
      update.set("status", "scheduled");
      update.set(
          "dueAt", Date.from(finishedAt.plus(Duration.ofMinutes(backoffMinutes[attempt - 1]))));
    }

    return mongoTemplate.updateFirst(query, update, COLLECTION).getModifiedCount() == 1;
  }

  /**
   * Closes a claimed reminder whose appointment has already started or whose scheduled moment has
   * passed beyond the allowed lateness. Uses {@code status = "cancelled"} (already allowed by the
   * collection validator) with {@code cancelReason = "expired"} and sets {@code completedAt} so the
   * 90-day TTL cleans it up without triggering dead-letter alerts.
   */
  public boolean expireClaim(Document claimed, Instant expiredAt) {
    Query query = ownedClaim(claimed, clock.instant());
    Update update =
        new Update()
            .set("status", "cancelled")
            .set("cancelReason", "expired")
            .set("lockedUntil", null)
            .set("sendStartedAt", null)
            .set("updatedAt", Date.from(expiredAt))
            .set("completedAt", Date.from(expiredAt));
    return mongoTemplate.updateFirst(query, update, COLLECTION).getModifiedCount() == 1;
  }

  /**
   * Defers a claimed reminder to a later send time (e.g. end of quiet hours) without consuming an
   * attempt. Updates {@code scheduledAt} alongside {@code dueAt} so NFR-P8 measures delivery
   * latency from the quiet-hours-adjusted send time.
   */
  public boolean deferClaim(Document claimed, Instant newDueAt, Instant now) {
    Query query = ownedClaim(claimed, clock.instant());
    Update update =
        new Update()
            .set("status", "scheduled")
            .set("dueAt", Date.from(newDueAt))
            .set("scheduledAt", Date.from(newDueAt))
            .set("lockedUntil", null)
            .set("sendStartedAt", null)
            .set("updatedAt", Date.from(now))
            .inc("attempts", -1);
    return mongoTemplate.updateFirst(query, update, COLLECTION).getModifiedCount() == 1;
  }
}
