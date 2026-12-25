package org.shp.audit.messaging;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.bson.Document;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.shp.audit.AuditEvents;
import org.shp.audit.AuditTestContainers;
import org.springframework.amqp.core.MessageBuilder;
import org.springframework.amqp.rabbit.connection.CachingConnectionFactory;
import org.springframework.amqp.rabbit.core.RabbitAdmin;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.Bean;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.SimpleMongoClientDatabaseFactory;
import org.springframework.data.mongodb.core.index.IndexInfo;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mongodb.MongoDBContainer;

/** MongoDB outage, start order and shutdown of the batch listener, on a real quorum queue. */
@SpringBootTest(
    properties = {
      "shp.auth.authority=https://idp.test/realms/shp",
      "shp.auth.audience=shp-api",
      "shp.audit-blob.instance=outage-0"
    })
@Testcontainers
@DirtiesContext
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class AuditBatchOutageTest {

  private static final String QUEUE = "shp-events.audit";

  @Container static final MongoDBContainer MONGO = AuditTestContainers.mongo();

  // Pinned: up to 4.2 a requeue counts against the delivery limit (20); newer brokers no longer
  // count basic.nack, so they would not show the failure.
  @Container
  static final GenericContainer<?> RABBIT =
      new GenericContainer<>("mirror.gcr.io/library/rabbitmq:4.1").withExposedPorts(5672);

  private static final Proxy PROXY = new Proxy();

  @DynamicPropertySource
  static void properties(DynamicPropertyRegistry registry) {
    // Short driver timeouts: an attempt against a restarting server fails fast.
    registry.add(
        "spring.mongodb.uri",
        () ->
            "mongodb://127.0.0.1:"
                + PROXY.start(MONGO.getHost(), MONGO.getMappedPort(27017))
                + "/?directConnection=true&serverSelectionTimeoutMS=200&connectTimeoutMS=500");
    registry.add("spring.rabbitmq.host", RABBIT::getHost);
    registry.add("spring.rabbitmq.port", () -> RABBIT.getMappedPort(5672));
    registry.add("spring.rabbitmq.username", () -> "guest");
    registry.add("spring.rabbitmq.password", () -> "guest");
  }

  /** Notes the spool indexes at the moment the first lifecycle bean starts. */
  @TestConfiguration
  static class StartProbe {
    static final List<String> INDEXES = new ArrayList<>();

    @Bean
    SmartLifecycle spoolIndexProbe(MongoTemplate mongo) {
      return new SmartLifecycle() {
        private boolean running;

        @Override
        public void start() {
          // Only the first start: the test framework restarts the context after the shutdown test.
          if (INDEXES.isEmpty()) {
            mongo.indexOps("audit_spool").getIndexInfo().stream()
                .map(IndexInfo::getName)
                .forEach(INDEXES::add);
          }
          running = true;
        }

        @Override
        public void stop() {
          running = false;
        }

        @Override
        public boolean isRunning() {
          return running;
        }

        @Override
        public int getPhase() {
          return Integer.MIN_VALUE;
        }
      };
    }
  }

  @Autowired RabbitTemplate rabbit;
  @Autowired MongoTemplate mongo;
  @Autowired ConfigurableApplicationContext context;
  @MockitoSpyBean AuditBatchConsumer consumer;

  @Test
  @Order(1)
  void theSpoolIndexExistsBeforeAnythingStarts() {
    assertThat(StartProbe.INDEXES).contains("ix_spool_instance_seq");
  }

  @Test
  @Order(2)
  void aMongoRestartDeadLettersNothingAndStoresEveryRecordOnceInOrder() throws Exception {
    var admin = new RabbitAdmin(rabbit);
    List<UUID> ids = ids(100);
    PROXY.down();
    publish(ids);
    // A MongoDB restart. It outlasts 20 deliveries when every failure requeues the batch.
    Thread.sleep(Duration.ofSeconds(60));
    PROXY.up();

    // Read directly: the application's own client is still finding its way back through the proxy.
    var direct =
        new MongoTemplate(new SimpleMongoClientDatabaseFactory(MONGO.getReplicaSetUrl("audit")));
    long deadline = System.nanoTime() + Duration.ofSeconds(60).toNanos();
    while (count(direct, "audit_spool") < 100 && dead(admin) == 0 && System.nanoTime() < deadline) {
      Thread.sleep(200);
    }
    Thread.sleep(1000);

    assertThat(dead(admin)).isZero();
    List<String> spooled = new ArrayList<>();
    direct
        .getCollection("audit_spool")
        .find()
        .sort(new Document("seq", 1))
        .forEach(d -> spooled.add(d.getString("_id")));
    assertThat(spooled).containsExactlyElementsOf(ids.stream().map(UUID::toString).toList());
    assertThat(count(direct, "inbox")).isEqualTo(100);
    assertThat(admin.getQueueInfo(QUEUE).getMessageCount()).isZero();
  }

  @Test
  @Order(3)
  void theFrameworkDoesNotRepeatABatchThatThrows() throws Exception {
    reset(consumer);
    doThrow(new UncheckedIOException(new IOException("channel lost")))
        .when(consumer)
        .receive(any());

    publish(ids(1));
    // The default five attempts would repeat after 1 s and 2 s.
    Thread.sleep(Duration.ofSeconds(5));

    verify(consumer, times(1)).receive(any());
    reset(consumer);
    new RabbitAdmin(rabbit).purgeQueue(QUEUE + ".dlq");
  }

  @Test
  @Order(4)
  void shutdownDuringTheBackoffReturnsAtOnceAndKeepsTheDeliveries() throws Exception {
    var own = new CachingConnectionFactory(RABBIT.getHost(), RABBIT.getMappedPort(5672));
    try {
      var admin = new RabbitAdmin(own);
      admin.purgeQueue(QUEUE + ".dlq");
      long before = admin.getQueueInfo(QUEUE).getMessageCount();
      PROXY.down();
      publish(ids(5));
      // Pauses of 1, 2, 4 and 8 s: at 9 s the consumer is well inside the fourth one.
      Thread.sleep(Duration.ofSeconds(9));

      long start = System.nanoTime();
      // What close() does, without closing the context the test framework still uses.
      context.publishEvent(new ContextClosedEvent(context));
      context.stop();
      Duration elapsed = Duration.ofNanos(System.nanoTime() - start);

      assertThat(elapsed).isLessThan(Duration.ofSeconds(4));
      Thread.sleep(1000);
      // Unacknowledged deliveries are back in the queue, none dead-lettered.
      assertThat(admin.getQueueInfo(QUEUE).getMessageCount()).isGreaterThanOrEqualTo(before + 5);
      assertThat(dead(admin)).isZero();
    } finally {
      own.destroy();
      PROXY.up();
    }
  }

  private void publish(List<UUID> ids) {
    // On one channel: the broker keeps the order only of what one channel published.
    rabbit.invoke(channel -> {
      for (UUID id : ids) {
        channel.send(
            "shp-events",
            "shp.audit.recorded.v1",
            MessageBuilder.withBody(AuditEvents.bytes(id))
                .setContentType("application/json")
                .build());
      }
      return null;
    });
  }

  private static long dead(RabbitAdmin admin) {
    return admin.getQueueInfo(QUEUE + ".dlq").getMessageCount();
  }

  private static long count(MongoTemplate mongo, String collection) {
    return mongo.getCollection(collection).countDocuments();
  }

  private static List<UUID> ids(int n) {
    List<UUID> ids = new ArrayList<>();
    for (int i = 0; i < n; i++) {
      ids.add(UUID.randomUUID());
    }
    return ids;
  }

  /**
   * TCP pass-through to MongoDB; while down it drops every connection, like a restarting server.
   */
  private static final class Proxy {
    private final Set<Socket> open = ConcurrentHashMap.newKeySet();
    private volatile boolean down;
    private ServerSocket server;

    synchronized int start(String host, int port) {
      if (server == null) {
        try {
          server = new ServerSocket(0, 200, InetAddress.getByName("127.0.0.1"));
        } catch (IOException e) {
          throw new UncheckedIOException(e);
        }
        Thread.ofPlatform().daemon().start(() -> accept(host, port));
      }
      return server.getLocalPort();
    }

    private void accept(String host, int port) {
      while (!server.isClosed()) {
        try {
          Socket in = server.accept();
          if (down) {
            in.close();
            continue;
          }
          Socket out = new Socket(host, port);
          open.add(in);
          open.add(out);
          pipe(in, out);
          pipe(out, in);
        } catch (IOException e) {
          // One connection failed; keep accepting.
        }
      }
    }

    private void pipe(Socket from, Socket to) {
      Thread.ofPlatform()
          .daemon()
          .start(() -> {
            try (from;
                to) {
              from.getInputStream().transferTo(to.getOutputStream());
            } catch (IOException e) {
              // Closed by either side or by down().
            }
          });
    }

    void down() {
      down = true;
      for (Socket socket : open) {
        try {
          socket.close();
        } catch (IOException e) {
          // Already closed.
        }
      }
      open.clear();
    }

    void up() {
      down = false;
    }
  }
}
