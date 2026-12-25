package org.shp.notification.infra;

import static org.assertj.core.api.Assertions.assertThat;

import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Date;
import java.util.List;
import org.bson.Document;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.shp.notification.app.NotificationResult;
import org.shp.notification.config.NotificationChannelSettings;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.testcontainers.mongodb.MongoDBContainer;
import org.testcontainers.utility.DockerImageName;

class MongoDpoAlertQueueTest {

  private static final Instant NOW = Instant.parse("2026-12-13T06:00:00Z");

  private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);

  private static final MongoDBContainer MONGO =
      new MongoDBContainer(
              DockerImageName.parse(System.getenv().getOrDefault("SHP_TEST_MONGO_IMAGE", "mongo:8"))
                  .asCompatibleSubstituteFor("mongo"))
          .withEnv("GLIBC_TUNABLES", "glibc.pthread.rseq=1")
          .withReplicaSet();

  static {
    MONGO.start();
  }

  private static final MongoClient CLIENT = MongoClients.create(MONGO.getReplicaSetUrl());

  private static final MongoTemplate mongo =
      new MongoTemplate(CLIENT, "notification_dpo_alert_test");

  private static final String COLLECTION = MongoDpoAlertQueue.COLLECTION;

  private MongoDpoAlertQueue queue;

  @BeforeEach
  void reset() {
    mongo.dropCollection(COLLECTION);

    queue =
        new MongoDpoAlertQueue(
            mongo, CLOCK, new NotificationChannelSettings(List.of("email", "push")));
    queue.ensureCollections();
  }

  private void enqueue() {
    queue.enqueue("review-1", "dpo-ref-1", NOW);
  }

  private long count() {
    return mongo.count(new Query(), COLLECTION);
  }

  private Document stored(Document claim) {
    return mongo.findById(claim.get("_id"), Document.class, COLLECTION);
  }

  private void makeDue(Document claim) {
    mongo.updateFirst(
        Query.query(Criteria.where("_id").is(claim.get("_id"))),
        new Update().set("dueAt", Date.from(NOW)),
        COLLECTION);
  }

  private void expire(Document claim) {
    mongo.updateFirst(
        Query.query(Criteria.where("_id").is(claim.get("_id"))),
        new Update().set("lockedUntil", Date.from(NOW.minusSeconds(1))),
        COLLECTION);
  }

  @Test
  void createsTwoIndependentChannelJobs() {

    enqueue();

    assertThat(count()).isEqualTo(2);

    assertThat(mongo.findAll(Document.class, COLLECTION))
        .extracting(d -> d.getString("channel"))
        .containsExactlyInAnyOrder("email", "push");
  }

  @Test
  void duplicateAlertDoesNotCreateDuplicateJobs() {

    enqueue();
    enqueue();
    enqueue();

    assertThat(count()).isEqualTo(2);
  }

  @Test
  void differentRecipientsHaveIndependentJobs() {

    enqueue();

    queue.enqueue("review-1", "dpo-ref-2", NOW);

    assertThat(count()).isEqualTo(4);
  }

  @Test
  void duplicateAlertDoesNotResetCompletedDelivery() {

    enqueue();

    var claim = queue.claimNext().orElseThrow();

    assertThat(queue.beginSend(claim)).isTrue();

    assertThat(queue.finish(claim, NotificationResult.success(null))).isTrue();

    enqueue();

    assertThat(stored(claim).getString("status")).isEqualTo("sent");

    assertThat(stored(claim).getInteger("attempts")).isEqualTo(1);
  }

  @Test
  void claimIsExclusive() {

    enqueue();

    var first = queue.claimNext().orElseThrow();
    var second = queue.claimNext().orElseThrow();

    assertThat(first.get("_id")).isNotEqualTo(second.get("_id"));

    assertThat(queue.claimNext()).isEmpty();
  }

  @Test
  void beginSendCannotBeRecordedTwice() {

    enqueue();

    var claim = queue.claimNext().orElseThrow();

    assertThat(queue.beginSend(claim)).isTrue();
    assertThat(queue.beginSend(claim)).isFalse();
  }

  @Test
  void completedJobCannotBeClaimedAgain() {

    enqueue();

    for (int i = 0; i < 2; i++) {
      var claim = queue.claimNext().orElseThrow();

      assertThat(queue.beginSend(claim)).isTrue();

      assertThat(queue.finish(claim, NotificationResult.success(null))).isTrue();
    }

    assertThat(queue.claimNext()).isEmpty();
  }

  @Test
  void failedChannelRetriesWithoutResendingOtherChannel() {

    enqueue();

    var first = queue.claimNext().orElseThrow();
    var second = queue.claimNext().orElseThrow();

    queue.beginSend(first);
    queue.beginSend(second);

    assertThat(queue.finish(first, NotificationResult.success(null))).isTrue();

    assertThat(queue.finish(second, NotificationResult.definiteFailure("provider-error"))).isTrue();

    makeDue(second);

    var retry = queue.claimNext().orElseThrow();

    assertThat(retry.get("_id")).isEqualTo(second.get("_id"));

    assertThat(retry.getInteger("attempts")).isEqualTo(2);

    assertThat(stored(first).getString("status")).isEqualTo("sent");
  }

  @Test
  void firstFailureUsesFifteenSecondBackoff() {

    enqueue();

    var claim = queue.claimNext().orElseThrow();

    queue.beginSend(claim);

    queue.finish(claim, NotificationResult.definiteFailure("provider-error"));

    assertThat(stored(claim).getDate("dueAt").toInstant()).isEqualTo(NOW.plusSeconds(15));
  }

  @Test
  void fifthFailureDeadLettersDelivery() {

    enqueue();

    var other = queue.claimNext().orElseThrow();
    queue.beginSend(other);
    queue.finish(other, NotificationResult.success(null));

    for (int attempt = 1; attempt <= 5; attempt++) {

      var claim = queue.claimNext().orElseThrow();

      assertThat(claim.getInteger("attempts")).isEqualTo(attempt);

      queue.beginSend(claim);

      assertThat(queue.finish(claim, NotificationResult.definiteFailure("provider-error")))
          .isTrue();

      if (attempt < 5) {
        makeDue(claim);
      } else {
        assertThat(stored(claim).getString("status")).isEqualTo("dead-lettered");
      }
    }

    assertThat(queue.claimNext()).isEmpty();
  }

  @Test
  void permanentFailureIsDeadLetteredImmediately() {

    enqueue();

    var claim = queue.claimNext().orElseThrow();

    queue.finish(claim, NotificationResult.definiteFailure("invalid-recipient"));

    assertThat(stored(claim).getString("status")).isEqualTo("dead-lettered");
  }

  @Test
  void expiredClaimCanBeRecovered() {

    enqueue();

    var claim = queue.claimNext().orElseThrow();

    expire(claim);

    assertThat(queue.recoverExpiredClaims()).isEqualTo(1);

    assertThat(stored(claim).getString("status")).isEqualTo("scheduled");

    assertThat(stored(claim).get("claimId")).isNull();
  }

  @Test
  void staleWorkerCannotFinishAfterRecovery() {

    enqueue();

    var old = queue.claimNext().orElseThrow();

    expire(old);
    queue.recoverExpiredClaims();

    assertThat(queue.finish(old, NotificationResult.success(null))).isFalse();

    assertThat(queue.beginSend(old)).isFalse();
  }

  @Test
  void interruptedProviderCallCountsAsUnknownOutcome() {

    enqueue();

    var claim = queue.claimNext().orElseThrow();

    queue.beginSend(claim);
    expire(claim);

    queue.recoverExpiredClaims();

    assertThat(stored(claim).getInteger("unknownOutcomes")).isEqualTo(1);

    assertThat(stored(claim).getString("status")).isEqualTo("scheduled");
  }

  @Test
  void secondUnknownOutcomeDeadLettersDelivery() {

    enqueue();

    var other = queue.claimNext().orElseThrow();
    queue.beginSend(other);
    queue.finish(other, NotificationResult.success(null));

    var first = queue.claimNext().orElseThrow();

    queue.beginSend(first);
    queue.finish(first, NotificationResult.failure("provider-error"));

    makeDue(first);

    var retry = queue.claimNext().orElseThrow();

    queue.beginSend(retry);
    queue.finish(retry, NotificationResult.failure("provider-error"));

    assertThat(stored(retry).getInteger("unknownOutcomes")).isEqualTo(2);

    assertThat(stored(retry).getString("status")).isEqualTo("dead-lettered");
  }

  @Test
  void successfulDeliveryRecordsSlaResult() {

    enqueue();

    var claim = queue.claimNext().orElseThrow();

    queue.beginSend(claim);
    queue.finish(claim, NotificationResult.success(null));

    assertThat(stored(claim).getBoolean("withinSla")).isTrue();

    assertThat(stored(claim).getDate("completedAt").toInstant()).isEqualTo(NOW);
  }

  @Test
  void lateDeliveryIsSentButDoesNotMeetSla() {

    queue.enqueue("late-review", "dpo-ref-1", NOW.minusSeconds(301));

    var claim = queue.claimNext().orElseThrow();

    queue.beginSend(claim);
    queue.finish(claim, NotificationResult.success(null));

    assertThat(stored(claim).getString("status")).isEqualTo("sent");

    assertThat(stored(claim).getBoolean("withinSla")).isFalse();
  }

  @AfterAll
  static void closeResources() {
    try {
      CLIENT.close();
    } finally {
      MONGO.stop();
    }
  }
}
