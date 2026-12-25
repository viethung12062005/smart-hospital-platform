package org.shp.notification.messaging;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import org.bson.Document;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.shp.data.mongo.MongoInbox;
import org.shp.data.mongo.MongoMessaging;
import org.shp.events.CloudEvent;
import org.shp.events.CloudEvents;
import org.shp.events.EventSchemas;
import org.shp.events.Uuids;
import org.shp.messaging.PoisonEventException;
import org.shp.notification.app.DpoAlertSender;
import org.shp.notification.app.DpoAlertService;
import org.shp.notification.app.DpoAlertWorkLoop;
import org.shp.notification.app.DpoContactResolver;
import org.shp.notification.app.DpoRecipientDirectory;
import org.shp.notification.app.NotificationChannel;
import org.shp.notification.app.NotificationMessage;
import org.shp.notification.app.NotificationResult;
import org.shp.notification.config.DpoAlertProperties;
import org.shp.notification.config.DpoAlertScheduling;
import org.shp.notification.config.NotificationChannelSettings;
import org.shp.notification.infra.MongoDpoAlertQueue;
import org.springframework.data.mongodb.MongoTransactionManager;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.SimpleMongoClientDatabaseFactory;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.messaging.Message;
import org.springframework.messaging.support.MessageBuilder;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.mongodb.MongoDBContainer;
import org.testcontainers.utility.DockerImageName;

class DpoAlertConsumerIntegrationTest {

  private static final Instant NOW = Instant.parse("2026-12-13T06:00:00Z");
  private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);

  private static final MongoDBContainer MONGO =
      new MongoDBContainer(
              DockerImageName.parse(System.getenv().getOrDefault("SHP_TEST_MONGO_IMAGE", "mongo:8"))
                  .asCompatibleSubstituteFor("mongo"))
          .withEnv("GLIBC_TUNABLES", "glibc.pthread.rseq=1")
          .withReplicaSet();

  private static final MongoClient CLIENT;
  private static final MongoTemplate DB;
  private static final TransactionTemplate TX;

  static {
    MONGO.start();
    CLIENT = MongoClients.create(MONGO.getReplicaSetUrl("notification-dpo-consumer-test"));
    var factory = new SimpleMongoClientDatabaseFactory(CLIENT, "notification-dpo-consumer-test");
    DB = new MongoTemplate(factory);
    TX = new TransactionTemplate(new MongoTransactionManager(factory));
    DB.createCollection(MongoMessaging.INBOX);
    MongoMessaging.ensureIndexes(DB, MongoMessaging.Store.INBOX);
  }

  private MongoDpoAlertQueue queue;
  private MongoInbox inbox;
  private DpoAlertService alertService;
  private DpoAlertConsumerConfig consumerConfig;
  private final AtomicInteger emailCalls = new AtomicInteger();
  private final AtomicInteger pushCalls = new AtomicInteger();
  private DpoAlertWorkLoop workLoop;

  @BeforeEach
  void reset() {
    DB.getCollection(MongoMessaging.INBOX).deleteMany(new Document());
    if (DB.collectionExists(MongoDpoAlertQueue.COLLECTION)) {
      DB.dropCollection(MongoDpoAlertQueue.COLLECTION);
    }
    var bothChannels = new NotificationChannelSettings(List.of("email", "push"));
    queue = new MongoDpoAlertQueue(DB, CLOCK, bothChannels);
    queue.ensureCollections();
    inbox = new MongoInbox(DB, TX, CLOCK);
    alertService = new DpoAlertService(queue, TX);
    consumerConfig = new DpoAlertConsumerConfig();

    emailCalls.set(0);
    pushCalls.set(0);

    NotificationChannel email =
        new NotificationChannel() {
          @Override
          public String channelName() {
            return DpoAlertSender.EMAIL;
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
            return DpoAlertSender.PUSH;
          }

          @Override
          public NotificationResult send(NotificationMessage message) {
            pushCalls.incrementAndGet();
            return NotificationResult.success(null);
          }
        };

    workLoop =
        new DpoAlertWorkLoop(
            queue,
            new DpoAlertSender(List.of(email, push), bothChannels, true),
            bothChannels,
            null);
  }

  @Test
  void idempotentConsumerEnqueuesAndScheduledWorkerDeliversEmailAndPush() {
    DpoAlertProperties props = propertiesWith("dpo-primary", "dpo@example.test", "fcm-dpo-token");
    DpoRecipientDirectory directory = consumerConfig.dpoRecipientDirectory(props);
    DpoContactResolver resolver = consumerConfig.dpoContactResolver(props);
    Consumer<Message<byte[]>> consumer =
        consumerConfig.breakGlassAlertEvents(
            io.opentelemetry.api.OpenTelemetry.noop(), inbox, alertService, directory);
    DpoAlertScheduling scheduling = new DpoAlertScheduling(workLoop, resolver);

    UUID reviewId = Uuids.v7(CLOCK);
    CloudEvent alert = breakGlassAlert(reviewId);
    assertThat(EventSchemas.validate(alert)).isEmpty();

    Message<byte[]> msg = message(alert);
    consumer.accept(msg);
    consumer.accept(msg);

    assertThat(DB.count(new Query(), MongoDpoAlertQueue.COLLECTION)).isEqualTo(2);

    scheduling.processDueAlerts();

    assertThat(emailCalls.get()).isEqualTo(1);
    assertThat(pushCalls.get()).isEqualTo(1);
    assertThat(delivery("email").getString("status")).isEqualTo("sent");
    assertThat(delivery("push").getString("status")).isEqualTo("sent");
  }

  @Test
  void missingRecipientDirectoryLogsSafelyWithoutEnqueuingOrFailing() {
    DpoAlertProperties emptyProps = new DpoAlertProperties();
    DpoRecipientDirectory directory = consumerConfig.dpoRecipientDirectory(emptyProps);
    Consumer<Message<byte[]>> consumer =
        consumerConfig.breakGlassAlertEvents(
            io.opentelemetry.api.OpenTelemetry.noop(), inbox, alertService, directory);

    CloudEvent alert = breakGlassAlert(Uuids.v7(CLOCK));
    consumer.accept(message(alert));

    assertThat(DB.count(new Query(), MongoDpoAlertQueue.COLLECTION)).isZero();
    assertThat(emailCalls.get()).isZero();
    assertThat(pushCalls.get()).isZero();
  }

  @Test
  void missingPushContactDeliversEmailAndRetriesPushWithoutCallingPushProvider() {
    DpoAlertProperties props = propertiesWith("dpo-primary", "dpo@example.test", "   ");
    DpoRecipientDirectory directory = consumerConfig.dpoRecipientDirectory(props);
    DpoContactResolver resolver = consumerConfig.dpoContactResolver(props);
    Consumer<Message<byte[]>> consumer =
        consumerConfig.breakGlassAlertEvents(
            io.opentelemetry.api.OpenTelemetry.noop(), inbox, alertService, directory);
    DpoAlertScheduling scheduling = new DpoAlertScheduling(workLoop, resolver);

    consumer.accept(message(breakGlassAlert(Uuids.v7(CLOCK))));
    scheduling.processDueAlerts();

    assertThat(emailCalls.get()).isEqualTo(1);
    assertThat(pushCalls.get()).isZero();
    assertThat(delivery("email").getString("status")).isEqualTo("sent");
    Document push = delivery("push");
    assertThat(push.getString("status")).isEqualTo("scheduled");
    assertThat(push.getList("deliveries", Document.class).getFirst().getString("errorCode"))
        .isEqualTo("recipient-unavailable");
  }

  @Test
  void invalidPayloadThrowsPoisonEventAndDoesNotEnqueue() {
    DpoAlertProperties props = propertiesWith("dpo-primary", "dpo@example.test", "fcm-dpo-token");
    Consumer<Message<byte[]>> consumer =
        consumerConfig.breakGlassAlertEvents(
            io.opentelemetry.api.OpenTelemetry.noop(),
            inbox,
            alertService,
            consumerConfig.dpoRecipientDirectory(props));

    CloudEvent invalid =
        CloudEvents.create(
            "audit",
            DpoAlertConsumerConfig.BREAK_GLASS_ALERT_TYPE,
            "BreakGlassReview/" + Uuids.v7(CLOCK),
            Map.of("reviewId", "not-a-uuid", "occurredAt", NOW.toString()),
            CLOCK,
            Uuids.v7(CLOCK));

    assertThatThrownBy(() -> consumer.accept(message(invalid)))
        .isInstanceOf(PoisonEventException.class);
    assertThat(DB.count(new Query(), MongoDpoAlertQueue.COLLECTION)).isZero();
  }

  private Document delivery(String channel) {
    return DB.findOne(
        Query.query(Criteria.where("channel").is(channel)),
        Document.class,
        MongoDpoAlertQueue.COLLECTION);
  }

  private static DpoAlertProperties propertiesWith(String ref, String email, String pushToken) {
    DpoAlertProperties props = new DpoAlertProperties();
    DpoAlertProperties.RecipientContact contact = new DpoAlertProperties.RecipientContact();
    contact.setEmail(email);
    contact.setPushToken(pushToken);
    props.setRecipients(Map.of(ref, contact));
    return props;
  }

  private static CloudEvent breakGlassAlert(UUID reviewId) {
    return CloudEvents.create(
        "audit",
        DpoAlertConsumerConfig.BREAK_GLASS_ALERT_TYPE,
        "BreakGlassReview/" + reviewId,
        Map.of("reviewId", reviewId.toString(), "occurredAt", NOW.toString()),
        CLOCK,
        Uuids.v7(CLOCK));
  }

  private static Message<byte[]> message(CloudEvent event) {
    return MessageBuilder.withPayload(CloudEvents.toJson(event).getBytes(StandardCharsets.UTF_8))
        .build();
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
