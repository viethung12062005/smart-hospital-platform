package org.shp.notification.infra;

import static org.assertj.core.api.Assertions.assertThat;

import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Date;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import org.bson.Document;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.shp.notification.app.DpoAlertSender;
import org.shp.notification.app.DpoAlertWorkLoop;
import org.shp.notification.app.DpoContactResolver;
import org.shp.notification.app.NotificationChannel;
import org.shp.notification.app.NotificationMessage;
import org.shp.notification.app.NotificationResult;
import org.shp.notification.config.NotificationChannelSettings;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.testcontainers.mongodb.MongoDBContainer;
import org.testcontainers.utility.DockerImageName;

class DpoAlertWorkLoopIntegrationTest {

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
      new MongoTemplate(CLIENT, "notification_dpo_worker_test");

  private static final String COLLECTION = MongoDpoAlertQueue.COLLECTION;

  private MongoDpoAlertQueue queue;

  private final AtomicInteger emailCalls = new AtomicInteger();

  private final AtomicInteger pushCalls = new AtomicInteger();

  private final AtomicInteger pushFailures = new AtomicInteger();

  private DpoAlertWorkLoop worker;

  private final DpoContactResolver resolver =
      (recipientRef, channel) ->
          Optional.of("email".equals(channel) ? "dpo@example.test" : "synthetic-push-token");

  @BeforeEach
  void reset() {

    mongo.dropCollection(COLLECTION);

    var bothChannels = new NotificationChannelSettings(List.of("email", "push"));
    queue = new MongoDpoAlertQueue(mongo, CLOCK, bothChannels);
    queue.ensureCollections();

    emailCalls.set(0);
    pushCalls.set(0);
    pushFailures.set(0);

    NotificationChannel email =
        new NotificationChannel() {

          @Override
          public String channelName() {
            return "email";
          }

          @Override
          public NotificationResult send(NotificationMessage message) {

            emailCalls.incrementAndGet();

            return NotificationResult.success(null);
          }
        };

    NotificationChannel push =
        new NotificationChannel() {

          @Override
          public String channelName() {
            return "push";
          }

          @Override
          public NotificationResult send(NotificationMessage message) {

            pushCalls.incrementAndGet();

            if (pushFailures.getAndUpdate(value -> Math.max(0, value - 1)) > 0) {

              return NotificationResult.definiteFailure("provider-error");
            }

            return NotificationResult.success(null);
          }
        };

    var sender = new DpoAlertSender(List.of(email, push), bothChannels, true);

    worker = new DpoAlertWorkLoop(queue, sender, bothChannels, null);
  }

  private void enqueue() {

    queue.enqueue("review-1", "dpo-ref-1", NOW);
  }

  private Document delivery(String channel) {

    return mongo.findOne(
        Query.query(Criteria.where("channel").is(channel)), Document.class, COLLECTION);
  }

  private void makeDue(String channel) {

    mongo.updateFirst(
        Query.query(Criteria.where("channel").is(channel)),
        new Update().set("dueAt", Date.from(NOW)),
        COLLECTION);
  }

  @Test
  void sendsBothEmailAndPush() {

    enqueue();

    assertThat(worker.runBatch(resolver)).isEqualTo(2);

    assertThat(emailCalls.get()).isEqualTo(1);
    assertThat(pushCalls.get()).isEqualTo(1);

    assertThat(delivery("email").getString("status")).isEqualTo("sent");

    assertThat(delivery("push").getString("status")).isEqualTo("sent");
  }

  @Test
  void failedPushRetriesWithoutResendingEmail() {

    pushFailures.set(1);

    enqueue();

    worker.runBatch(resolver);

    assertThat(delivery("email").getString("status")).isEqualTo("sent");

    assertThat(delivery("push").getString("status")).isEqualTo("scheduled");

    makeDue("push");

    assertThat(worker.runBatch(resolver)).isEqualTo(1);

    assertThat(emailCalls.get()).isEqualTo(1);
    assertThat(pushCalls.get()).isEqualTo(2);

    assertThat(delivery("push").getString("status")).isEqualTo("sent");
  }

  @Test
  void duplicateAlertDoesNotResendCompletedJobs() {

    enqueue();
    worker.runBatch(resolver);

    enqueue();

    assertThat(worker.runBatch(resolver)).isZero();

    assertThat(emailCalls.get()).isEqualTo(1);
    assertThat(pushCalls.get()).isEqualTo(1);
  }

  @Test
  void missingContactDoesNotCallProvider() {

    enqueue();

    worker.runBatch((recipient, channel) -> Optional.empty());

    assertThat(emailCalls.get()).isZero();
    assertThat(pushCalls.get()).isZero();

    assertThat(delivery("email").getString("status")).isEqualTo("scheduled");

    assertThat(delivery("push").getString("status")).isEqualTo("scheduled");
  }

  @Test
  void contactLookupFailureIsRetryable() {

    enqueue();

    worker.runBatch((recipient, channel) -> {
      throw new IllegalStateException("private-contact-data");
    });

    assertThat(emailCalls.get()).isZero();
    assertThat(pushCalls.get()).isZero();

    var email = delivery("email");

    assertThat(email.getString("status")).isEqualTo("scheduled");

    assertThat(email.getList("deliveries", Document.class).getFirst().getString("errorCode"))
        .isEqualTo("contact-unavailable");

    assertThat(email.toJson()).doesNotContain("private-contact-data");
  }

  @Test
  void staleWorkerCannotTransmit() {

    enqueue();

    var claimed = queue.claimNext().orElseThrow();

    mongo.updateFirst(
        Query.query(Criteria.where("_id").is(claimed.get("_id"))),
        new Update().set("lockedUntil", Date.from(NOW.minusSeconds(1))),
        COLLECTION);

    assertThat(worker.recoverStuckDeliveries()).isEqualTo(1);

    assertThat(worker.process(claimed, resolver)).isFalse();

    assertThat(emailCalls.get()).isZero();
    assertThat(pushCalls.get()).isZero();
  }

  @Test
  void recoveredJobCanBeProcessed() {

    enqueue();

    var claimed = queue.claimNext().orElseThrow();

    mongo.updateFirst(
        Query.query(Criteria.where("_id").is(claimed.get("_id"))),
        new Update().set("lockedUntil", Date.from(NOW.minusSeconds(1))),
        COLLECTION);

    worker.recoverStuckDeliveries();
    worker.runBatch(resolver);

    assertThat(emailCalls.get()).isEqualTo(1);
    assertThat(pushCalls.get()).isEqualTo(1);

    assertThat(delivery("email").getString("status")).isEqualTo("sent");

    assertThat(delivery("push").getString("status")).isEqualTo("sent");
  }

  @Test
  void bothChannelsMeetSimulatedSla() {

    enqueue();

    worker.runBatch(resolver);

    assertThat(delivery("email").getBoolean("withinSla")).isTrue();

    assertThat(delivery("push").getBoolean("withinSla")).isTrue();
  }

  @Test
  void privateContactAndMessageAreNotPersisted() {

    enqueue();

    worker.runBatch(resolver);

    for (Document document : mongo.findAll(Document.class, COLLECTION)) {

      assertThat(document.toJson())
          .doesNotContain(
              "dpo@example.test",
              "synthetic-push-token",
              "Emergency access has been activated",
              "Patient/",
              "Practitioner/");
    }
  }

  @Test
  void emptyQueueDoesNotCallProviders() {

    assertThat(worker.runBatch(resolver)).isZero();

    assertThat(emailCalls.get()).isZero();
    assertThat(pushCalls.get()).isZero();
  }

  @Test
  void alertServiceCreatesBothChannelsForAllRecipients() {

    var factory =
        new org.springframework.data.mongodb.core.SimpleMongoClientDatabaseFactory(
            CLIENT, "notification_dpo_worker_test");

    var transactionalMongo = new MongoTemplate(factory);

    var tx =
        new org.springframework.transaction.support.TransactionTemplate(
            new org.springframework.data.mongodb.MongoTransactionManager(factory));

    var transactionalQueue =
        new MongoDpoAlertQueue(
            transactionalMongo, CLOCK, new NotificationChannelSettings(List.of("email", "push")));

    var service = new org.shp.notification.app.DpoAlertService(transactionalQueue, tx);

    String reviewId = "0192f8a4-6c1e-7b2a-9f00-1a2b3c4d5e01";

    service.enqueueAlert(reviewId, NOW, () -> List.of("dpo-1", "dpo-2"));

    service.enqueueAlert(reviewId, NOW, () -> List.of("dpo-1", "dpo-2"));

    assertThat(mongo.count(new Query(), COLLECTION)).isEqualTo(4);

    worker.runBatch(resolver);

    assertThat(emailCalls.get()).isEqualTo(2);
    assertThat(pushCalls.get()).isEqualTo(2);

    assertThat(mongo.findAll(Document.class, COLLECTION))
        .allSatisfy(job -> assertThat(job.getString("status")).isEqualTo("sent"));
  }

  @Test
  void enqueueFailureRollsBackEveryDeliveryJob() {

    var factory =
        new org.springframework.data.mongodb.core.SimpleMongoClientDatabaseFactory(
            CLIENT, "notification_dpo_worker_test");

    var transactionalMongo = new MongoTemplate(factory);

    var tx =
        new org.springframework.transaction.support.TransactionTemplate(
            new org.springframework.data.mongodb.MongoTransactionManager(factory));

    var failingQueue =
        new MongoDpoAlertQueue(transactionalMongo, CLOCK) {
          @Override
          public void enqueue(String reviewId, String recipientRef, Instant occurredAt) {

            if ("dpo-2".equals(recipientRef)) {
              throw new IllegalStateException("Synthetic enqueue failure");
            }

            super.enqueue(reviewId, recipientRef, occurredAt);
          }
        };

    var service = new org.shp.notification.app.DpoAlertService(failingQueue, tx);

    org.assertj.core.api.Assertions.assertThatThrownBy(() ->
            service.enqueueAlert(
                "0192f8a4-6c1e-7b2a-9f00-1a2b3c4d5e01", NOW, () -> List.of("dpo-1", "dpo-2")))
        .isInstanceOf(IllegalStateException.class);

    assertThat(mongo.count(new Query(), COLLECTION)).isZero();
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
