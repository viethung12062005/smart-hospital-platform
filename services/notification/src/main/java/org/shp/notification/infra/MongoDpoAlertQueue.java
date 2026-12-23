package org.shp.notification.infra;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.bson.Document;
import org.shp.notification.app.NotificationResult;
import org.shp.notification.config.NotificationChannelSettings;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.FindAndModifyOptions;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.index.Index;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.stereotype.Repository;

@Repository
public class MongoDpoAlertQueue {

  public static final String COLLECTION = "dpo_alert_deliveries";

  private static final int MAX_ATTEMPTS = 5;

  private static final int MAX_UNKNOWN_OUTCOMES = 2;

  private static final Duration LOCK_DURATION = Duration.ofMinutes(2);

  private static final long[] BACKOFF_SECONDS = {15, 30, 60, 120};

  private static final Set<String> CHANNELS = Set.of("email", "push");

  private static final Set<String> PERMANENT_ERRORS =
      Set.of("invalid-recipient", "unregistered-token", "channel-disabled");

  private final MongoTemplate mongo;
  private final Clock clock;
  private final NotificationChannelSettings channelSettings;

  public MongoDpoAlertQueue(MongoTemplate mongo, Clock clock) {
    this(mongo, clock, NotificationChannelSettings.emailOnly());
  }

  @Autowired
  public MongoDpoAlertQueue(
      MongoTemplate mongo, Clock clock, NotificationChannelSettings channelSettings) {
    this.mongo = mongo;
    this.clock = clock;
    this.channelSettings =
        channelSettings == null ? NotificationChannelSettings.emailOnly() : channelSettings;
  }

  public void ensureCollections() {
    if (!mongo.collectionExists(COLLECTION)) {
      mongo.createCollection(COLLECTION);
    }

    mongo
        .indexOps(COLLECTION)
        .createIndex(
            new Index()
                .on("status", Sort.Direction.ASC)
                .on("dueAt", Sort.Direction.ASC)
                .named("ix_dpo_alert_due"));

    mongo
        .indexOps(COLLECTION)
        .createIndex(
            new Index()
                .on("status", Sort.Direction.ASC)
                .on("lockedUntil", Sort.Direction.ASC)
                .named("ix_dpo_alert_recovery"));
  }

  /**
   * Idempotently schedules an independent job for each required channel.
   *
   * <p>recipientRef is an authorized, opaque recipient reference, not an email address or device
   * token.
   */
  public void enqueue(String reviewId, String recipientRef, Instant occurredAt) {

    if (reviewId == null
        || reviewId.isBlank()
        || recipientRef == null
        || recipientRef.isBlank()
        || occurredAt == null) {
      throw new IllegalArgumentException("Invalid DPO alert");
    }

    List<String> channels = channelSettings.enabledDpoChannels();
    if (channels.isEmpty()) {
      throw new IllegalStateException("No enabled DPO alert channel is configured");
    }

    for (String channel : channels) {
      enqueueChannel(reviewId, recipientRef, occurredAt, channel);
    }
  }

  private void enqueueChannel(
      String reviewId, String recipientRef, Instant occurredAt, String channel) {

    Instant now = clock.instant();

    String identity =
        reviewId.length()
            + ":"
            + reviewId
            + recipientRef.length()
            + ":"
            + recipientRef
            + ":"
            + channel;

    String id =
        UUID.nameUUIDFromBytes(identity.getBytes(java.nio.charset.StandardCharsets.UTF_8))
            .toString();

    Query query = Query.query(Criteria.where("_id").is(id));

    Update update =
        new Update()
            .setOnInsert("reviewId", reviewId)
            .setOnInsert("recipientRef", recipientRef)
            .setOnInsert("channel", channel)
            .setOnInsert("status", "scheduled")
            .setOnInsert("attempts", 0)
            .setOnInsert("unknownOutcomes", 0)
            .setOnInsert("occurredAt", Date.from(occurredAt))
            .setOnInsert("deadlineAt", Date.from(occurredAt.plusSeconds(300)))
            .setOnInsert("dueAt", Date.from(now))
            .setOnInsert("createdAt", Date.from(now))
            .setOnInsert("updatedAt", Date.from(now))
            .setOnInsert("deliveries", List.of());

    mongo.upsert(query, update, COLLECTION);
  }

  /** Atomically claims one due delivery. */
  public Optional<Document> claimNext() {

    Instant now = clock.instant();

    Query query =
        Query.query(
            Criteria.where("status")
                .is("scheduled")
                .and("dueAt")
                .lte(Date.from(now))
                .and("attempts")
                .lt(MAX_ATTEMPTS));

    query.with(Sort.by(Sort.Order.asc("dueAt"), Sort.Order.asc("_id")));

    Update update =
        new Update()
            .set("status", "sending")
            .set("claimId", UUID.randomUUID().toString())
            .set("lockedUntil", Date.from(now.plus(LOCK_DURATION)))
            .set("updatedAt", Date.from(now))
            .unset("sendStartedAt")
            .inc("attempts", 1);

    return Optional.ofNullable(
        mongo.findAndModify(
            query,
            update,
            FindAndModifyOptions.options().returnNew(true),
            Document.class,
            COLLECTION));
  }

  /** Persist the send marker before contacting the provider. */
  public boolean beginSend(Document claimed) {

    Instant now = clock.instant();

    Query query = ownedClaim(claimed, now);
    query.addCriteria(Criteria.where("sendStartedAt").exists(false));

    return mongo
            .updateFirst(
                query,
                new Update().set("sendStartedAt", Date.from(now)).set("updatedAt", Date.from(now)),
                COLLECTION)
            .getMatchedCount()
        == 1;
  }

  /** Marks a claimed DPO alert delivery as permanently not deliverable (e.g. disabled channel). */
  public boolean markNotDeliverable(Document claimed, String reason) {
    Instant now = clock.instant();
    Update update =
        new Update()
            .set("status", "not-deliverable")
            .set("undeliverableReason", reason)
            .set("completedAt", Date.from(now))
            .set("withinSla", false)
            .set("updatedAt", Date.from(now))
            .unset("lockedUntil")
            .unset("claimId")
            .unset("sendStartedAt");
    return mongo.updateFirst(ownedClaim(claimed, now), update, COLLECTION).getMatchedCount() == 1;
  }

  /** Persist the result only for the current claim. */
  public boolean finish(Document claimed, NotificationResult result) {

    Instant now = clock.instant();

    int attempt = ((Number) claimed.get("attempts")).intValue();

    int unknown = ((Number) claimed.getOrDefault("unknownOutcomes", 0)).intValue();

    String channel = claimed.getString("channel");

    if (!CHANNELS.contains(channel) || attempt < 1 || attempt > MAX_ATTEMPTS) {
      throw new IllegalArgumentException("Invalid alert claim");
    }

    Document delivery =
        new Document("attemptNo", attempt)
            .append("channel", channel)
            .append("outcome", result.successful() ? "accepted" : "failed")
            .append("errorCode", result.errorCode())
            .append("outcomeUnknown", result.outcomeUnknown())
            .append("attemptedAt", Date.from(now));

    Update update =
        new Update()
            .set("updatedAt", Date.from(now))
            .unset("lockedUntil")
            .unset("claimId")
            .unset("sendStartedAt");
    update.push("deliveries").slice(-MongoReminderWorkQueue.MAX_DELIVERY_HISTORY).each(delivery);

    if (result.outcomeUnknown()) {
      update.inc("unknownOutcomes", 1);
    }

    boolean terminalFailure =
        attempt >= MAX_ATTEMPTS
            || (result.errorCode() != null && PERMANENT_ERRORS.contains(result.errorCode()))
            || (result.outcomeUnknown() && unknown + 1 >= MAX_UNKNOWN_OUTCOMES);

    if (result.successful()) {

      update.set("status", "sent");
      update.set("completedAt", Date.from(now));

      Date deadline = claimed.getDate("deadlineAt");

      update.set("withinSla", deadline != null && !now.isAfter(deadline.toInstant()));

    } else if (terminalFailure) {

      update.set("status", "dead-lettered");
      update.set("completedAt", Date.from(now));
      update.set("withinSla", false);

    } else {

      update.set("status", "scheduled");
      update.set("dueAt", Date.from(now.plusSeconds(BACKOFF_SECONDS[attempt - 1])));
    }

    return mongo.updateFirst(ownedClaim(claimed, now), update, COLLECTION).getMatchedCount() == 1;
  }

  /**
   * Recover interrupted workers. A claim interrupted after beginSend has an ambiguous provider
   * outcome.
   */
  public long recoverExpiredClaims() {

    Instant now = clock.instant();

    Query unknownExhausted =
        expired(
            now,
            Criteria.where("sendStartedAt")
                .exists(true)
                .and("unknownOutcomes")
                .gte(MAX_UNKNOWN_OUTCOMES - 1));

    long recovered =
        mongo
            .updateMulti(
                unknownExhausted, terminalRecovery(now).inc("unknownOutcomes", 1), COLLECTION)
            .getModifiedCount();

    Query attemptsExhausted = expired(now, Criteria.where("attempts").gte(MAX_ATTEMPTS));

    recovered +=
        mongo.updateMulti(attemptsExhausted, terminalRecovery(now), COLLECTION).getModifiedCount();

    Query interruptedSend = expired(now, Criteria.where("sendStartedAt").exists(true));

    recovered +=
        mongo
            .updateMulti(interruptedSend, release(now).inc("unknownOutcomes", 1), COLLECTION)
            .getModifiedCount();

    Query interruptedBeforeSend = expired(now, Criteria.where("sendStartedAt").exists(false));

    recovered +=
        mongo.updateMulti(interruptedBeforeSend, release(now), COLLECTION).getModifiedCount();

    return recovered;
  }

  private static Query ownedClaim(Document claimed, Instant now) {

    return Query.query(
        Criteria.where("_id")
            .is(claimed.get("_id"))
            .and("status")
            .is("sending")
            .and("claimId")
            .is(claimed.getString("claimId"))
            .and("lockedUntil")
            .gt(Date.from(now)));
  }

  private static Query expired(Instant now, Criteria additional) {

    return Query.query(
        new Criteria()
            .andOperator(
                Criteria.where("status").is("sending").and("lockedUntil").lte(Date.from(now)),
                additional));
  }

  private static Update clearClaim(Instant now) {

    return new Update()
        .unset("claimId")
        .unset("lockedUntil")
        .unset("sendStartedAt")
        .set("updatedAt", Date.from(now));
  }

  private static Update release(Instant now) {

    return clearClaim(now).set("status", "scheduled").set("dueAt", Date.from(now));
  }

  private static Update terminalRecovery(Instant now) {

    return clearClaim(now)
        .set("status", "dead-lettered")
        .set("completedAt", Date.from(now))
        .set("withinSla", false);
  }
}
