package org.shp.audit.messaging;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;
import java.util.function.Consumer;
import org.bson.Document;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.shp.audit.AuditEvents;
import org.shp.audit.AuditTestContainers;
import org.shp.audit.infra.AuditSpool;
import org.shp.audit.infra.MongoBreakGlassReviewStore;
import org.shp.data.mongo.MongoMessaging;
import org.shp.events.CloudEvent;
import org.shp.events.CloudEvents;
import org.shp.events.EventSchemas;
import org.shp.events.audit.AuditRecord;
import org.shp.messaging.PoisonEventException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.messaging.Message;
import org.springframework.messaging.support.MessageBuilder;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mongodb.MongoDBContainer;

@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {
      "shp.auth.authority=https://idp.test/realms/shp",
      "shp.auth.audience=shp-api",
      "shp.audit-blob.instance=bg-it"
    })
@Testcontainers
class BreakGlassReviewIntegrationTest {

  @Container @ServiceConnection static final MongoDBContainer DB = AuditTestContainers.mongo();

  private static final Instant NOW = Instant.parse("2026-12-12T15:00:00Z");

  private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);

  private static final UUID PATIENT = UUID.fromString("0192f8a4-6c1e-7b2a-9f00-1a2b3c4d5e02");

  private static final String REASON = "Emergency access required for synthetic patient.";

  @Autowired
  @Qualifier("auditEvents")
  Consumer<Message<byte[]>> consumer;

  @Autowired MongoTemplate mongo;
  @Autowired MongoBreakGlassReviewStore reviews;
  @Autowired AuditSpool spool;

  @BeforeEach
  void cleanCollections() {
    mongo.remove(new Query(), MongoBreakGlassReviewStore.COLLECTION);

    mongo.remove(new Query(), AuditSpool.SPOOL);

    mongo.remove(new Query(), MongoMessaging.OUTBOX);
  }

  @Test
  void successfulBreakGlassCreatesReviewAndAuditRecord() {
    UUID id = UUID.randomUUID();

    deliver(event(id, "success"));

    var review = reviews.find(id.toString()).orElseThrow();

    assertThat(review.status()).isEqualTo("new");
    assertThat(review.patientId()).isEqualTo(PATIENT.toString());
    assertThat(review.actorSubject()).isEqualTo("doctor-demo");
    assertThat(review.practitionerRef()).isEqualTo("Practitioner/doctor-demo");
    assertThat(review.reason()).isEqualTo(REASON);
    assertThat(review.occurredAt()).isEqualTo(NOW);

    assertThat(spool.count("bg-it")).isEqualTo(1);

    var alerts = outboxAlerts();
    assertThat(alerts).hasSize(1);
    Document outboxRow = alerts.getFirst();
    assertThat(outboxRow.getString("eventType"))
        .isEqualTo(OutboxBreakGlassAlertPublisher.EVENT_TYPE);
    assertThat(outboxRow.getString("subject")).isEqualTo("BreakGlassReview/" + id);
    CloudEvent alertEvent = CloudEvents.parse(outboxRow.get("payload", Document.class).toJson());
    assertThat(EventSchemas.validate(alertEvent)).isEmpty();
    assertThat(alertEvent.data().path("reviewId").asString("")).isEqualTo(id.toString());
    assertThat(Instant.parse(alertEvent.data().path("occurredAt").asString(""))).isEqualTo(NOW);
    assertThat(outboxRow.toJson()).doesNotContain(REASON, PATIENT.toString(), "doctor-demo");
  }

  @Test
  void deniedBreakGlassIsAuditedButDoesNotCreateReview() {
    UUID id = UUID.randomUUID();

    deliver(event(id, "denied"));

    assertThat(reviews.find(id.toString())).isEmpty();
    assertThat(spool.count("bg-it")).isEqualTo(1);
    assertThat(outboxAlerts()).isEmpty();
  }

  @Test
  void failedBreakGlassIsAuditedButDoesNotCreateReview() {
    UUID id = UUID.randomUUID();

    deliver(event(id, "error"));

    assertThat(reviews.find(id.toString())).isEmpty();
    assertThat(spool.count("bg-it")).isEqualTo(1);
    assertThat(outboxAlerts()).isEmpty();
  }

  @Test
  void ordinaryAuditEventDoesNotCreateReview() {
    UUID id = UUID.randomUUID();

    deliver(AuditEvents.json(id));

    assertThat(reviews.find(id.toString())).isEmpty();
    assertThat(spool.count("bg-it")).isEqualTo(1);
    assertThat(outboxAlerts()).isEmpty();
  }

  @Test
  void repeatedDeliveryCreatesOnlyOneReview() {
    UUID id = UUID.randomUUID();

    String event = event(id, "success");

    deliver(event);
    deliver(event);
    deliver(event);

    assertThat(reviews.pending(100)).hasSize(1);
    assertThat(spool.count("bg-it")).isEqualTo(1);
    assertThat(outboxAlerts()).hasSize(1);
  }

  @Test
  void redeliveryAfterInboxRemovalDoesNotResetReview() {
    UUID id = UUID.randomUUID();

    String event = event(id, "success");

    deliver(event);

    var acknowledged =
        reviews.acknowledge(
            id.toString(), "justified", "Reviewed", "dpo-demo", NOW.plusSeconds(60));

    assertThat(acknowledged).isPresent();

    // Simulate expiry of this event's inbox deduplication marker.
    var removed =
        mongo.remove(Query.query(Criteria.where("_id").is("audit|" + id)), MongoMessaging.INBOX);

    assertThat(removed.getDeletedCount()).isEqualTo(1);

    deliver(event);

    assertThat(reviews.find(id.toString())).isEqualTo(acknowledged);

    assertThat(reviews.pending(100)).isEmpty();

    assertThat(mongo.count(new Query(), MongoBreakGlassReviewStore.COLLECTION)).isEqualTo(1);
    assertThat(outboxAlerts()).hasSize(1);
  }

  @Test
  void invalidEventDoesNotCreateReviewOrAuditRecord() {
    UUID id = UUID.randomUUID();

    String invalid =
        event(id, "success").replace("\"outcome\":\"success\"", "\"outcome\":\"invalid\"");

    assertThat(invalid).isNotEqualTo(event(id, "success"));

    assertThatThrownBy(() -> deliver(invalid)).isInstanceOf(PoisonEventException.class);

    assertThat(reviews.find(id.toString())).isEmpty();
    assertThat(spool.count("bg-it")).isZero();
    assertThat(outboxAlerts()).isEmpty();
  }

  private java.util.List<Document> outboxAlerts() {
    return mongo.find(
        Query.query(Criteria.where("eventType").is(OutboxBreakGlassAlertPublisher.EVENT_TYPE)),
        Document.class,
        MongoMessaging.OUTBOX);
  }

  private void deliver(String json) {
    consumer.accept(MessageBuilder.withPayload(json.getBytes(StandardCharsets.UTF_8)).build());
  }

  private static String event(UUID id, String outcome) {
    AuditRecord record =
        new AuditRecord(
            id,
            NOW,
            "clinical",
            "break-glass-start",
            outcome,
            new AuditRecord.Actor("doctor-demo", "doctor", "Practitioner/doctor-demo"),
            null,
            null,
            PATIENT,
            "BreakGlass",
            "ETREAT",
            REASON,
            null,
            new AuditRecord.Client("10.1.2.x", "test-agent"));

    return CloudEvents.toJson(record.toCloudEvent(CLOCK));
  }
}
