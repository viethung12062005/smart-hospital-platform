package org.shp.notification.infra;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.Optional;
import org.bson.Document;
import org.shp.notification.app.ReminderService;
import org.shp.notification.domain.ReminderKind;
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

/**
 * MongoDB work queue for appointment reminders.
 *
 * <p>Delivery semantics: SMTP does not provide server-side idempotency. If the mail server accepts
 * a message and the worker process dies before persisting {@code status = "sent"}, claim recovery
 * allows one automatic resend ({@code MAX_UNKNOWN_OUTCOMES = 2}). Delivery is therefore
 * <strong>at-least-once</strong> (bounded to at most one automatic duplicate), never exactly-once.
 */
@Repository
public class MongoReminderWorkQueue {

  private static final String COLLECTION = "reminders";
  private static final Duration LOCK_DURATION = Duration.ofMinutes(2);

  /** NFR-P8 delivery SLA window measured from each eligible reminder's SLA baseline. */
  public static final Duration SLA_WINDOW = Duration.ofMinutes(5);

  /** Default per-cycle cap on bulk backlog expiry so fresh due reminders are not starved. */
  public static final int DEFAULT_RECONCILE_BATCH_LIMIT = 500;

  /**
   * Claims that may end with an unknown provider outcome before the reminder is dead-lettered. The
   * provider can have accepted each of them, so at-least-once recovery bounds automatic resends to
   * at most one duplicate (AC-07.2).
   */
  private static final int MAX_UNKNOWN_OUTCOMES = 2;

  /**
   * Endless-loop guard. A claim that expires with no provider call in progress gives its attempt
   * back, so a reminder that keeps stopping its worker would be claimed forever. The 20th such
   * interruption dead-letters it instead; the document is kept for a manual retry (N7).
   */
  /** Maximum delivery history entries kept per reminder (contracts/db/mongo-notification-ml.js). */
  public static final int MAX_DELIVERY_HISTORY = 15;

  private static final int MAX_PRE_SEND_INTERRUPTIONS = 20;

  private static final String PUSH = "push";
  private static final List<String> TIMED_REMINDER_KINDS =
      List.of(
          ReminderKind.T_24H.value(), ReminderKind.T_6H_RISK.value(), ReminderKind.T_2H.value());
  private static final List<String> ALL_APPOINTMENT_KINDS =
      List.of(
          ReminderKind.BOOKING_CONFIRMATION.value(),
          ReminderKind.T_24H.value(),
          ReminderKind.T_6H_RISK.value(),
          ReminderKind.T_2H.value());

  private static final Logger LOG = LoggerFactory.getLogger(MongoReminderWorkQueue.class);

  private final MongoTemplate mongoTemplate;
  private final Clock clock;
  private final QuietHoursSlaBaseline quietHoursBaseline;

  public MongoReminderWorkQueue(MongoTemplate mongoTemplate) {
    this(mongoTemplate, Clock.systemUTC());
  }

  @Autowired
  public MongoReminderWorkQueue(MongoTemplate mongoTemplate, Clock clock) {
    this.mongoTemplate = mongoTemplate;
    this.clock = clock;
    this.quietHoursBaseline = new QuietHoursSlaBaseline(mongoTemplate);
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

    if (claimed != null) {
      quietHoursBaseline.freeze(claimed);
    }
    return Optional.ofNullable(claimed);
  }

  /**
   * Returns true when {@code subjectRef} has been recorded as closed (cancelled or rescheduled) in
   * the authoritative {@code reminder_appointment_states} collection.
   */
  public boolean isAppointmentClosed(String subjectRef) {
    if (subjectRef == null || subjectRef.isBlank()) {
      return false;
    }
    return mongoTemplate.exists(
        Query.query(Criteria.where("_id").is(subjectRef)), ReminderService.APPOINTMENT_STATES);
  }

  /**
   * Marks, before a provider is called, that the outcome of this claim is unknown until it is
   * persisted. The caller must not send when this returns false.
   *
   * <p>Note: if the worker crashes after the provider accepts the message but before {@link
   * #finishAttempt} succeeds, recovery treats the send as unknown and permits one automatic retry
   * (at-least-once delivery).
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
   * Returns the immutable SLA baseline for a reminder (quiet-hours baseline, scheduledAt, or
   * dueAt).
   */
  public static Instant slaBaseline(Document reminder) {
    if (reminder == null) {
      return null;
    }
    if (reminder.get("slaScheduledAt") instanceof Date sla) {
      return sla.toInstant();
    }
    if (reminder.get("scheduledAt") instanceof Date scheduled) {
      return scheduled.toInstant();
    }
    return reminder.get("dueAt") instanceof Date due ? due.toInstant() : null;
  }

  /** A cancellation requested before the SLA deadline is excluded; a later one is a miss. */
  private static String cancellationSla(Instant baseline, Instant cancelledAt) {
    return cancelledAt.isBefore(baseline.plus(SLA_WINDOW)) ? "excluded" : "missed";
  }

  /**
   * Atomically transitions {@code slaOutcome} from absent to {@code outcome} on one reminder.
   *
   * <p>Returns true only for the single worker/replica that performed the transition, guaranteeing
   * that restarts and multiple replicas never double-count {@code
   * shp.notification.reminder.sla.total}.
   */
  public boolean recordSlaOutcomeOnce(String reminderId, String outcome, Instant now) {
    if (reminderId == null || reminderId.isBlank() || outcome == null || outcome.isBlank()) {
      return false;
    }
    Query query = Query.query(Criteria.where("_id").is(reminderId).and("slaOutcome").exists(false));
    Update update = new Update().set("slaOutcome", outcome).set("slaEvaluatedAt", Date.from(now));
    return mongoTemplate.updateFirst(query, update, COLLECTION).getModifiedCount() == 1;
  }

  /**
   * Sweeps eligible reminders whose 5-minute NFR-P8 deadline has passed without an {@code
   * slaOutcome}, atomically classifying each as {@code missed} and recording the metric once. A
   * reminder whose cancellation was requested before the deadline is {@code excluded} instead.
   */
  public int evaluateOverdueSla(ReminderSlaMetrics slaMetrics) {
    Instant now = clock.instant();
    Date cutoff = Date.from(now.minus(SLA_WINDOW));
    quietHoursBaseline.freezeDue(Criteria.where("slaOutcome").exists(false), now);

    Criteria eligibleStatus =
        new Criteria()
            .orOperator(
                Criteria.where("status")
                    .in("scheduled", "sending", "dead-lettered", "not-deliverable"),
                Criteria.where("status").is("cancelled").and("cancelReason").is("expired"));

    Criteria deadlinePassed =
        new Criteria()
            .orOperator(
                Criteria.where("slaScheduledAt").lte(cutoff),
                Criteria.where("slaScheduledAt").exists(false).and("scheduledAt").lte(cutoff),
                Criteria.where("slaScheduledAt")
                    .exists(false)
                    .and("scheduledAt")
                    .exists(false)
                    .and("dueAt")
                    .lte(cutoff));

    Criteria unclassified = Criteria.where("slaOutcome").exists(false);
    int classified = 0;

    // Cancellation already requested (the provider call may still be running): the request time
    // decides, exactly as in finishAttempt.
    Query cancelRequested =
        Query.query(
            new Criteria()
                .andOperator(
                    unclassified,
                    eligibleStatus,
                    deadlinePassed,
                    Criteria.where("cancelRequestedAt").ne(null)));
    for (Document doc : mongoTemplate.find(cancelRequested, Document.class, COLLECTION)) {
      String outcome =
          cancellationSla(slaBaseline(doc), doc.getDate("cancelRequestedAt").toInstant());
      if (recordSlaOutcomeOnce(doc.getString("_id"), outcome, now)) {
        classified++;
        if ("missed".equals(outcome) && slaMetrics != null) {
          slaMetrics.recordSla(doc.getString("kind"), outcome);
        }
      }
    }

    // The null check is part of the atomic update, so a cancellation arriving now is not missed.
    Query query =
        Query.query(
            new Criteria()
                .andOperator(
                    unclassified,
                    eligibleStatus,
                    deadlinePassed,
                    Criteria.where("cancelRequestedAt").is(null)));

    Update update = new Update().set("slaOutcome", "missed").set("slaEvaluatedAt", Date.from(now));

    while (true) {
      Document updated =
          mongoTemplate.findAndModify(
              query,
              update,
              FindAndModifyOptions.options().returnNew(true),
              Document.class,
              COLLECTION);
      if (updated == null) {
        break;
      }
      classified++;
      if (slaMetrics != null) {
        slaMetrics.recordSla(updated.getString("kind"), "missed");
      }
    }
    return classified;
  }

  /**
   * Reconciles stale scheduled appointment reminders in bulk, capped per cycle so a large initial
   * backlog does not starve newly due reminders. Cancellation and result-available notices are
   * never expired here.
   */
  public long reconcileExpiredBacklog(Duration maxLateness, ReminderSlaMetrics slaMetrics) {
    return reconcileExpiredBacklog(maxLateness, slaMetrics, DEFAULT_RECONCILE_BATCH_LIMIT);
  }

  public long reconcileExpiredBacklog(
      Duration maxLateness, ReminderSlaMetrics slaMetrics, int limit) {
    if (limit <= 0) {
      return 0L;
    }
    Instant now = clock.instant();
    long expired = 0;

    // 1. Appointment reminders whose appointment has already started.
    Criteria pastStart =
        Criteria.where("status")
            .is("scheduled")
            .and("kind")
            .in(ALL_APPOINTMENT_KINDS)
            .and("appointmentStart")
            .lte(Date.from(now));
    expired += expireMatchingScheduled(pastStart, now, slaMetrics, limit - expired);

    // 2. Timed appointment reminders (t-24h, t-6h-risk, t-2h) older than maxLateness, unless
    //    manually retried within maxLateness. Uses the legitimately adjusted quiet-hours schedule
    //    (slaScheduledAt) when present, falling back to scheduledAt then dueAt.
    if (expired < limit && maxLateness != null && !maxLateness.isNegative()) {
      Date latenessCutoff = Date.from(now.minus(maxLateness));
      quietHoursBaseline.freezeDue(Criteria.where("status").is("scheduled"), now);
      Criteria staleOrigin =
          new Criteria()
              .orOperator(
                  Criteria.where("slaScheduledAt").lt(latenessCutoff),
                  Criteria.where("slaScheduledAt")
                      .exists(false)
                      .and("scheduledAt")
                      .lt(latenessCutoff),
                  Criteria.where("slaScheduledAt")
                      .exists(false)
                      .and("scheduledAt")
                      .exists(false)
                      .and("dueAt")
                      .lt(latenessCutoff));
      Criteria notRecentlyRetried =
          new Criteria()
              .orOperator(
                  Criteria.where("manualRetryAt").exists(false),
                  Criteria.where("manualRetryAt").is(null),
                  Criteria.where("manualRetryAt").lt(latenessCutoff));
      Criteria staleTimed =
          new Criteria()
              .andOperator(
                  Criteria.where("status").is("scheduled"),
                  Criteria.where("kind").in(TIMED_REMINDER_KINDS),
                  staleOrigin,
                  notRecentlyRetried);
      expired += expireMatchingScheduled(staleTimed, now, slaMetrics, limit - expired);
    }

    return expired;
  }

  private long expireMatchingScheduled(
      Criteria baseCriteria, Instant now, ReminderSlaMetrics slaMetrics, long remainingLimit) {
    long count = 0;

    // Branch 1: atomically expire AND record slaOutcome=missed in a single write when absent.
    Query withoutSla =
        Query.query(
            new Criteria().andOperator(baseCriteria, Criteria.where("slaOutcome").exists(false)));
    Update expireAndMiss =
        new Update()
            .set("status", "cancelled")
            .set("cancelReason", "expired")
            .set("lockedUntil", null)
            .set("sendStartedAt", null)
            .set("updatedAt", Date.from(now))
            .set("completedAt", Date.from(now))
            .set("slaOutcome", "missed")
            .set("slaEvaluatedAt", Date.from(now));
    while (count < remainingLimit) {
      Document doc =
          mongoTemplate.findAndModify(
              withoutSla,
              expireAndMiss,
              FindAndModifyOptions.options().returnNew(true),
              Document.class,
              COLLECTION);
      if (doc == null) {
        break;
      }
      count++;
      if (slaMetrics != null) {
        slaMetrics.recordSla(doc.getString("kind"), "missed");
      }
    }

    // Branch 2: slaOutcome already classified earlier -> expire without double-counting SLA.
    // Must explicitly require slaOutcome to exist so a newly inserted document arriving between
    // Branch 1 and Branch 2 is never expired without SLA classification.
    Update expireOnly =
        new Update()
            .set("status", "cancelled")
            .set("cancelReason", "expired")
            .set("lockedUntil", null)
            .set("sendStartedAt", null)
            .set("updatedAt", Date.from(now))
            .set("completedAt", Date.from(now));
    Query withExistingSla =
        Query.query(
            new Criteria().andOperator(baseCriteria, Criteria.where("slaOutcome").exists(true)));
    while (count < remainingLimit) {
      Document doc =
          mongoTemplate.findAndModify(
              withExistingSla,
              expireOnly,
              FindAndModifyOptions.options().returnNew(true),
              Document.class,
              COLLECTION);
      if (doc == null) {
        break;
      }
      count++;
    }
    return count;
  }

  /**
   * Releases reminders whose workers stopped before completing them.
   *
   * <p>A claim interrupted with no provider call in progress goes back to the queue and gets its
   * attempt back, bounded by {@link #MAX_PRE_SEND_INTERRUPTIONS}. A claim interrupted during or
   * after a provider call has an unknown outcome: it keeps the attempt and is resent once
   * (at-least-once delivery), and the next unknown outcome dead-letters the reminder.
   */
  public long recoverExpiredClaims() {
    return recoverExpiredClaims(null);
  }

  public long recoverExpiredClaims(ReminderSlaMetrics slaMetrics) {
    Instant now = clock.instant();

    // Claims whose appointment was cancelled while a send was in flight: retire cleanly without
    // resending an obsolete appointment reminder, and classify overdue vs pre-deadline SLA once.
    long cancelledInFlight =
        cancelExpiredInFlightClaims(
            expiredClaims(now, Criteria.where("cancelRequestedAt").ne(null)), now, slaMetrics);

    // Dead-letter branches run first, so that a reminder requeued below is not counted twice.
    long unknownDeadLettered =
        deadLetterMatching(
            expiredClaims(
                now,
                Criteria.where("sendStartedAt")
                    .ne(null)
                    .and("unknownOutcomes")
                    .gte(MAX_UNKNOWN_OUTCOMES - 1)),
            deadLetter(now).set("sendStartedAt", null).inc("unknownOutcomes", 1),
            now,
            slaMetrics);

    if (unknownDeadLettered > 0) {
      LOG.warn(
          "Dead-lettered {} reminder(s) after repeated unknown send outcomes", unknownDeadLettered);
    }

    long exhausted =
        deadLetterMatching(
            expiredClaims(now, Criteria.where("sendStartedAt").ne(null).and("attempts").gte(5)),
            deadLetter(now).set("sendStartedAt", null).inc("unknownOutcomes", 1),
            now,
            slaMetrics);

    long looping =
        deadLetterMatching(
            expiredClaims(
                now,
                Criteria.where("sendStartedAt")
                    .is(null)
                    .and("preSendInterruptions")
                    .gte(MAX_PRE_SEND_INTERRUPTIONS - 1)),
            deadLetter(now).inc("preSendInterruptions", 1),
            now,
            slaMetrics);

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

    return cancelledInFlight
        + unknownDeadLettered
        + exhausted
        + looping
        + resentPush
        + resentOther
        + unsent;
  }

  private long cancelExpiredInFlightClaims(
      Query query, Instant now, ReminderSlaMetrics slaMetrics) {
    Update cancelUpdate =
        new Update()
            .set("status", "cancelled")
            .set("lockedUntil", null)
            .set("sendStartedAt", null)
            .set("updatedAt", Date.from(now))
            .set("completedAt", Date.from(now));
    long count = 0;
    while (true) {
      Document doc =
          mongoTemplate.findAndModify(
              query,
              cancelUpdate,
              FindAndModifyOptions.options().returnNew(true),
              Document.class,
              COLLECTION);
      if (doc == null) {
        break;
      }
      count++;
      Instant baseline = slaBaseline(doc);
      if (baseline != null) {
        Instant cancelAt = doc.get("cancelRequestedAt") instanceof Date req ? req.toInstant() : now;
        String targetSla = cancelAt.isBefore(baseline.plus(SLA_WINDOW)) ? "excluded" : "missed";
        if (recordSlaOutcomeOnce(doc.getString("_id"), targetSla, now)
            && "missed".equals(targetSla)
            && slaMetrics != null) {
          slaMetrics.recordSla(doc.getString("kind"), "missed");
        }
      }
    }
    return count;
  }

  private long deadLetterMatching(
      Query query, Update update, Instant now, ReminderSlaMetrics slaMetrics) {
    long count = 0;
    while (true) {
      Document doc =
          mongoTemplate.findAndModify(
              query,
              update,
              FindAndModifyOptions.options().returnNew(true),
              Document.class,
              COLLECTION);
      if (doc == null) {
        break;
      }
      count++;
      if (recordSlaOutcomeOnce(doc.getString("_id"), "missed", now) && slaMetrics != null) {
        slaMetrics.recordSla(doc.getString("kind"), "missed");
      }
    }
    return count;
  }

  /**
   * Promptly releases a claim that failed unexpectedly during preparation (before any provider call
   * started). Uses an ownership-checked update requiring {@code sendStartedAt == null}. Restores
   * the attempt and bounds repeated interruptions at {@link #MAX_PRE_SEND_INTERRUPTIONS}.
   *
   * @return true if the reminder was dead-lettered by hitting the interruption limit
   */
  public boolean releaseClaimBeforeSend(Document claimed, Instant now) {
    int preSend = claimed.get("preSendInterruptions") instanceof Number n ? n.intValue() : 0;
    Query query = ownedClaim(claimed, now);
    query.addCriteria(Criteria.where("sendStartedAt").is(null));

    if (preSend >= MAX_PRE_SEND_INTERRUPTIONS - 1) {
      Update dl = deadLetter(now).inc("preSendInterruptions", 1);
      return mongoTemplate.updateFirst(query, dl, COLLECTION).getModifiedCount() == 1;
    }

    Update release =
        requeue(now)
            .set("dueAt", Date.from(now.plusSeconds(5)))
            .inc("attempts", -1)
            .inc("preSendInterruptions", 1);
    if (claimed.get("scheduledAt") == null && claimed.get("dueAt") instanceof Date origDue) {
      release.set("scheduledAt", origDue);
    }
    mongoTemplate.updateFirst(query, release, COLLECTION);
    return false;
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

  /**
   * Returns the SLA outcome ({@code "met"}, {@code "missed"}, or {@code "excluded"}) if the most
   * recent atomic queue transition on {@code claimed} was the one that transitioned {@code
   * slaOutcome} from absent.
   */
  public static String recordedSlaOutcome(Document claimed) {
    return claimed != null && claimed.get("_slaRecorded") instanceof String s ? s : null;
  }

  /**
   * Returns the resulting reminder status written by the most recent {@link #finishAttempt} or
   * {@link #finishUnknownAttempt} on {@code claimed}, or {@code null} when unknown.
   */
  public static String recordedFinalStatus(Document claimed) {
    return claimed != null && claimed.get("_finalStatus") instanceof String s ? s : null;
  }

  private boolean updateOwnedWithAtomicSla(
      Document claimed,
      Instant slaAt,
      String targetSlaOutcome,
      java.util.function.Supplier<Update> updateFactory) {
    claimed.remove("_slaRecorded");
    Instant now = clock.instant();
    if (targetSlaOutcome != null) {
      Query withNoSla = ownedClaim(claimed, now);
      withNoSla.addCriteria(Criteria.where("slaOutcome").exists(false));
      Update withSla =
          updateFactory
              .get()
              .set("slaOutcome", targetSlaOutcome)
              .set("slaEvaluatedAt", Date.from(slaAt));
      if (mongoTemplate.updateFirst(withNoSla, withSla, COLLECTION).getModifiedCount() == 1) {
        claimed.put("_slaRecorded", targetSlaOutcome);
        return true;
      }
    }
    return mongoTemplate
            .updateFirst(ownedClaim(claimed, now), updateFactory.get(), COLLECTION)
            .getModifiedCount()
        == 1;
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

    // Check whether the appointment was cancelled while this provider transmission was in flight.
    Document current = mongoTemplate.findOne(query, Document.class, COLLECTION);
    if (current == null) {
      return false;
    }
    boolean cancelRequested = current.get("cancelRequestedAt") != null;

    Date frozenScheduledAt = null;
    if (current.get("scheduledAt") == null) {
      frozenScheduledAt =
          current.get("dueAt") instanceof Date due
              ? due
              : (current.get("createdAt") instanceof Date created
                  ? created
                  : Date.from(finishedAt));
      claimed.put("scheduledAt", frozenScheduledAt);
    }
    final Date scheduledToFreeze = frozenScheduledAt;

    boolean deadLettered =
        !sent
            && !cancelRequested
            && (permanentFailure
                || attempt == 5
                || (unknownOutcome && previousUnknown >= MAX_UNKNOWN_OUTCOMES - 1));

    String targetSla = null;
    if (sent) {
      Instant baseline = slaBaseline(claimed);
      targetSla =
          baseline == null || !finishedAt.isAfter(baseline.plus(SLA_WINDOW)) ? "met" : "missed";
      // Accepted late, but cancelled before the deadline: same outcome as the overdue sweep.
      if ("missed".equals(targetSla) && current.get("cancelRequestedAt") instanceof Date req) {
        targetSla = cancellationSla(baseline, req.toInstant());
      }
    } else if (cancelRequested) {
      Instant baseline = slaBaseline(claimed);
      if (baseline != null) {
        Instant cancelAt =
            current.get("cancelRequestedAt") instanceof Date req ? req.toInstant() : finishedAt;
        targetSla = cancelAt.isBefore(baseline.plus(SLA_WINDOW)) ? "excluded" : "missed";
      }
    } else if (deadLettered) {
      targetSla = "missed";
    }

    String finalStatus =
        sent
            ? "sent"
            : (cancelRequested ? "cancelled" : (deadLettered ? "dead-lettered" : "scheduled"));
    claimed.remove("_finalStatus");

    boolean updated =
        updateOwnedWithAtomicSla(
            claimed,
            finishedAt,
            targetSla,
            () -> {
              Update update =
                  new Update()
                      .set("updatedAt", Date.from(finishedAt))
                      .set("lockedUntil", null)
                      .set("sendStartedAt", null);

              if (scheduledToFreeze != null) {
                update.set("scheduledAt", scheduledToFreeze);
              }

              if (unknownOutcome) {
                update.inc("unknownOutcomes", 1);

                // An unknown outcome ends the claim, so it belongs to the last delivery.
                if (!deliveries.isEmpty()
                    && PUSH.equals(deliveries.get(deliveries.size() - 1).getString("channel"))) {
                  update.set("unknownChannel", PUSH);
                }
              }

              if (!deliveries.isEmpty()) {
                update.push("deliveries").slice(-MAX_DELIVERY_HISTORY).each(deliveries.toArray());
              }

              if (sent) {
                // Even if cancellation arrived mid-flight, the provider accepted the message:
                // record the truthful delivery outcome.
                update.set("status", "sent");
                update.set("completedAt", Date.from(finishedAt));
              } else if (cancelRequested) {
                // Provider did not accept and appointment is now closed: stop without retrying.
                update.set("status", "cancelled");
                update.set("completedAt", Date.from(finishedAt));
              } else if (deadLettered) {
                update.set("status", "dead-lettered");
                update.set("completedAt", Date.from(finishedAt));
              } else {
                long[] backoffMinutes = {1, 5, 15, 60};
                update.set("status", "scheduled");
                update.set(
                    "dueAt",
                    Date.from(finishedAt.plus(Duration.ofMinutes(backoffMinutes[attempt - 1]))));
              }
              return update;
            });
    if (updated) {
      claimed.put("_finalStatus", finalStatus);
    }
    return updated;
  }

  /**
   * Marks a claimed reminder as permanently undeliverable (e.g. missing email, contact 404,
   * disabled channel) without silent success or futile retries, atomically classifying SLA as
   * {@code missed} when not already recorded.
   */
  public boolean markNotDeliverable(Document claimed, String reason, Instant now) {
    return updateOwnedWithAtomicSla(
        claimed,
        now,
        "missed",
        () -> {
          Update update =
              new Update()
                  .set("status", "not-deliverable")
                  .set("undeliverableReason", reason)
                  .set("lockedUntil", null)
                  .set("sendStartedAt", null)
                  .set("updatedAt", Date.from(now))
                  .set("completedAt", Date.from(now));
          if (claimed.get("scheduledAt") == null && claimed.get("dueAt") instanceof Date origDue) {
            update.set("scheduledAt", origDue);
          }
          return update;
        });
  }

  /**
   * Cancels a claimed appointment reminder when revalidation finds the appointment is already
   * closed (cancelled or rescheduled). Classifies reminders using the time cancellation was
   * requested (persisting {@code cancelRequestedAt} when missing): before the 5-minute NFR-P8
   * deadline as {@code excluded} and at or past deadline as {@code missed} (once).
   */
  public boolean cancelClaimForClosedAppointment(Document claimed, String reason, Instant now) {
    Instant cancelAt = resolveCancelRequestedAt(claimed, now);
    Instant baseline = slaBaseline(claimed);
    String targetSla =
        baseline == null
            ? null
            : (cancelAt.isBefore(baseline.plus(SLA_WINDOW)) ? "excluded" : "missed");
    return updateOwnedWithAtomicSla(
        claimed,
        now,
        targetSla,
        () -> {
          Update update =
              new Update()
                  .set("status", "cancelled")
                  .set("cancelReason", reason)
                  .set("lockedUntil", null)
                  .set("sendStartedAt", null)
                  .set("updatedAt", Date.from(now))
                  .set("completedAt", Date.from(now));
          if (claimed.get("cancelRequestedAt") == null) {
            update.set("cancelRequestedAt", Date.from(cancelAt));
          }
          return update;
        });
  }

  private Instant resolveCancelRequestedAt(Document claimed, Instant fallback) {
    if (claimed.get("cancelRequestedAt") instanceof Date req) {
      return req.toInstant();
    }
    String subjectRef = claimed.getString("subjectRef");
    if (subjectRef != null && !subjectRef.isBlank()) {
      Document state =
          mongoTemplate.findById(subjectRef, Document.class, ReminderService.APPOINTMENT_STATES);
      if (state != null && state.get("updatedAt") instanceof Date closedAt) {
        return closedAt.toInstant();
      }
    }
    return fallback;
  }

  /**
   * Closes a claimed reminder whose appointment has already started or whose scheduled moment has
   * passed beyond the allowed lateness, atomically classifying SLA as {@code missed} when absent.
   */
  public boolean expireClaim(Document claimed, Instant expiredAt) {
    return updateOwnedWithAtomicSla(
        claimed,
        expiredAt,
        "missed",
        () ->
            new Update()
                .set("status", "cancelled")
                .set("cancelReason", "expired")
                .set("lockedUntil", null)
                .set("sendStartedAt", null)
                .set("updatedAt", Date.from(expiredAt))
                .set("completedAt", Date.from(expiredAt)));
  }

  /**
   * Defers a claimed reminder to a later send time (e.g. end of quiet hours) without consuming an
   * attempt. Preserves {@code scheduledAt} and sets {@code slaScheduledAt} only once when the
   * deferral comes from the original milestone falling in quiet hours; operational delays pushed
   * into quiet hours do not reset the SLA clock.
   */
  public boolean deferClaim(Document claimed, Instant newDueAt, Instant now) {
    return deferClaim(claimed, newDueAt, newDueAt, now);
  }

  public boolean deferClaim(
      Document claimed, Instant newDueAt, Instant legitimateSlaBaseline, Instant now) {
    Query query = ownedClaim(claimed, clock.instant());
    Update update =
        new Update()
            .set("status", "scheduled")
            .set("dueAt", Date.from(newDueAt))
            .set("lockedUntil", null)
            .set("sendStartedAt", null)
            .set("updatedAt", Date.from(now))
            .inc("attempts", -1)
            .inc("quietHoursDeferrals", 1);

    // Legacy documents without scheduledAt: preserve original dueAt before moving dueAt.
    if (claimed.get("scheduledAt") == null && claimed.get("dueAt") instanceof Date origDue) {
      update.set("scheduledAt", origDue);
    }

    // Only establish slaScheduledAt once, from the original quiet-hours-adjusted milestone.
    if (claimed.get("slaScheduledAt") == null && legitimateSlaBaseline != null) {
      update.set("slaScheduledAt", Date.from(legitimateSlaBaseline));
    }

    return mongoTemplate.updateFirst(query, update, COLLECTION).getModifiedCount() == 1;
  }
}
