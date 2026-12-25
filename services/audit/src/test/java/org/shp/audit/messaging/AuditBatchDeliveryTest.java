package org.shp.audit.messaging;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;

import com.rabbitmq.client.Channel;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.bson.Document;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.shp.audit.AuditEvents;
import org.shp.audit.AuditTestContainers;
import org.shp.audit.app.AuditIntake;
import org.shp.events.CloudEvent;
import org.springframework.amqp.core.MessageBuilder;
import org.springframework.amqp.rabbit.core.RabbitAdmin;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.amqp.support.AmqpHeaders;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.messaging.Message;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mongodb.MongoDBContainer;

/** Batched audit intake on a real broker and MongoDB replica set. */
@SpringBootTest(
    properties = {
      "shp.auth.authority=https://idp.test/realms/shp",
      "shp.auth.audience=shp-api",
      "shp.audit-blob.instance=batch-0",
      "spring.cloud.stream.default.consumer.max-attempts=2"
    })
@Testcontainers
class AuditBatchDeliveryTest {

  private static final String QUEUE = "shp-events.audit";

  @Container @ServiceConnection static final MongoDBContainer MONGO = AuditTestContainers.mongo();

  @Container
  static final GenericContainer<?> RABBIT =
      new GenericContainer<>("rabbitmq:4-management").withExposedPorts(5672);

  @DynamicPropertySource
  static void rabbit(DynamicPropertyRegistry registry) {
    registry.add("spring.rabbitmq.host", RABBIT::getHost);
    registry.add("spring.rabbitmq.port", () -> RABBIT.getMappedPort(5672));
    registry.add("spring.rabbitmq.username", () -> "guest");
    registry.add("spring.rabbitmq.password", () -> "guest");
  }

  @Autowired RabbitTemplate rabbit;
  @Autowired MongoTemplate mongo;
  @Autowired AuditBatchConsumer consumer;
  @MockitoSpyBean AuditIntake intake;

  @BeforeEach
  void clean() {
    for (String name : List.of("inbox", "audit_spool", "patient_access_log")) {
      mongo.remove(new Query(), name);
    }
  }

  @Test
  void onlyTheBadMessageOfABatchIsDeadLettered() throws Exception {
    List<UUID> ids = ids(20);
    // On one channel: the broker keeps the order only of what one channel published.
    rabbit.invoke(channel -> {
      for (int i = 0; i < ids.size(); i++) {
        byte[] body =
            i == 7 ? "not json".getBytes(StandardCharsets.UTF_8) : AuditEvents.bytes(ids.get(i));
        channel.send(
            "shp-events",
            "shp.audit.recorded.v1",
            MessageBuilder.withBody(body).setContentType("application/json").build());
      }
      return null;
    });

    var admin = new RabbitAdmin(rabbit);
    long deadline = System.nanoTime() + 60_000_000_000L;
    while ((count("audit_spool") < 19 || admin.getQueueInfo(QUEUE + ".dlq").getMessageCount() < 1)
        && System.nanoTime() < deadline) {
      Thread.sleep(100);
    }
    Thread.sleep(500);

    List<String> expected = new ArrayList<>(ids.stream().map(UUID::toString).toList());
    expected.remove(7);
    assertThat(spooledInOrder()).containsExactlyElementsOf(expected);
    assertThat(count("inbox")).isEqualTo(19);
    assertThat(count("patient_access_log")).isEqualTo(19);
    assertThat(admin.getQueueInfo(QUEUE + ".dlq").getMessageCount()).isEqualTo(1);
    assertThat(admin.getQueueInfo(QUEUE).getMessageCount()).isZero();
  }

  @Test
  void aCrashBetweenWriteAndAckLosesAndRepeatsNothing() throws Exception {
    List<UUID> ids = ids(5);
    Channel dying = mock(Channel.class);
    doThrow(new IOException("connection lost")).when(dying).basicAck(anyLong(), anyBoolean());

    assertThatThrownBy(() -> consumer.receive(batch(dying, ids))).isNotNull();
    assertThat(count("audit_spool")).isEqualTo(5);
    verify(dying, never()).basicNack(anyLong(), anyBoolean(), anyBoolean());

    Channel channel = mock(Channel.class);
    consumer.receive(batch(channel, ids)); // the broker delivers them again

    assertThat(count("audit_spool")).isEqualTo(5);
    assertThat(count("inbox")).isEqualTo(5);
    for (long tag = 0; tag < 5; tag++) {
      verify(channel).basicAck(tag, false);
    }
  }

  @Test
  void nothingIsAcknowledgedBeforeTheCommitAndADuplicateIsWrittenOnce() throws Exception {
    UUID id = UUID.randomUUID();
    Channel channel = mock(Channel.class);
    List<Long> spooledAtAck = new ArrayList<>();
    doAnswer(i -> spooledAtAck.add(count("audit_spool")))
        .when(channel)
        .basicAck(anyLong(), anyBoolean());

    consumer.receive(batch(channel, List.of(id, id)));

    assertThat(count("audit_spool")).isEqualTo(1);
    assertThat(spooledAtAck).containsExactly(1L, 1L);
  }

  @Test
  void anEventThatCannotBeWrittenIsDeadLetteredAloneAfterTheAttempts() throws Exception {
    List<UUID> ids = ids(3);
    String bad = ids.get(1).toString();
    doAnswer(
            i -> {
              List<CloudEvent> events = i.getArgument(0);
              if (events.stream().anyMatch(e -> e.id().equals(bad))) {
                throw new IllegalStateException("cannot be written");
              }
              return i.callRealMethod();
            })
        .when(intake)
        .recordAll(anyList());
    Channel channel = mock(Channel.class);

    consumer.receive(batch(channel, ids));

    verify(channel).basicAck(0, false);
    verify(channel).basicNack(1, false, false);
    verify(channel).basicAck(2, false);
    // Nothing is requeued, so healthy messages do not use up the quorum queue delivery limit.
    verifyNoMoreInteractions(channel);
    // The failed transaction left no inbox marker behind.
    assertThat(mongo.findById("audit|" + bad, Document.class, "inbox")).isNull();
    assertThat(count("inbox")).isEqualTo(2);
  }

  @Test
  void theSameEventIdWithOtherDataDoesNotReplaceTheStoredRecord() throws Exception {
    UUID id = UUID.randomUUID();
    byte[] first = AuditEvents.bytes(id);
    byte[] other =
        new String(first, StandardCharsets.UTF_8)
            .replace("\"success\"", "\"denied\"")
            .getBytes(StandardCharsets.UTF_8);
    assertThat(other).isNotEqualTo(first);
    Channel channel = mock(Channel.class);

    consumer.receive(batchOf(channel, List.of(first, other))); // in one batch
    consumer.receive(batchOf(channel, List.of(other))); // and in a later one

    assertThat(count("audit_spool")).isEqualTo(1);
    assertThat(mongo.findById(id.toString(), Document.class, "audit_spool").getString("line"))
        .contains("\"success\"")
        .doesNotContain("\"denied\"");
  }

  @Test
  void shutdownInTheMiddleOfABatchLeavesTheRestUnacknowledged() throws Exception {
    List<UUID> ids = ids(3);
    String bad = ids.get(1).toString();
    doAnswer(
            i -> {
              List<CloudEvent> events = i.getArgument(0);
              if (events.stream().anyMatch(e -> e.id().equals(bad))) {
                if (events.size() == 1) {
                  Thread.currentThread().interrupt();
                }
                throw new IllegalStateException("cannot be written");
              }
              return i.callRealMethod();
            })
        .when(intake)
        .recordAll(anyList());
    Channel channel = mock(Channel.class);

    try {
      consumer.receive(batch(channel, ids));
    } finally {
      Thread.interrupted();
    }

    // Only the committed one: the broker delivers the other two again.
    verify(channel).basicAck(0, false);
    verifyNoMoreInteractions(channel);
    assertThat(count("inbox")).isEqualTo(1);
  }

  private static Message<Object> batch(Channel channel, List<UUID> ids) {
    return batchOf(channel, ids.stream().map(AuditEvents::bytes).toList());
  }

  private static Message<Object> batchOf(Channel channel, List<byte[]> bodies) {
    List<Object> payloads = new ArrayList<>();
    List<Map<String, Object>> headers = new ArrayList<>();
    for (int i = 0; i < bodies.size(); i++) {
      payloads.add(bodies.get(i));
      headers.add(Map.of(AmqpHeaders.DELIVERY_TAG, (long) i));
    }
    return org.springframework.messaging.support.MessageBuilder.<Object>withPayload(payloads)
        .setHeader(AmqpHeaders.CHANNEL, channel)
        .setHeader("amqp_batchedHeaders", headers)
        .build();
  }

  private static List<UUID> ids(int n) {
    List<UUID> ids = new ArrayList<>();
    for (int i = 0; i < n; i++) {
      ids.add(UUID.randomUUID());
    }
    return ids;
  }

  private long count(String collection) {
    return mongo.getCollection(collection).countDocuments();
  }

  private List<String> spooledInOrder() {
    List<String> ids = new ArrayList<>();
    mongo
        .getCollection("audit_spool")
        .find()
        .sort(new Document("seq", 1).append("receivedAt", 1).append("_id", 1))
        .forEach(d -> ids.add(d.getString("_id")));
    return ids;
  }
}
