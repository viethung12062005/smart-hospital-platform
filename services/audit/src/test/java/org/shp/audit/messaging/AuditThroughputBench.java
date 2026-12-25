package org.shp.audit.messaging;

import com.mongodb.event.CommandListener;
import com.mongodb.event.CommandSucceededEvent;
import java.lang.management.ManagementFactory;
import java.util.LongSummaryStatistics;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.shp.audit.AuditEvents;
import org.shp.audit.AuditTestContainers;
import org.springframework.amqp.core.MessageBuilder;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.mongodb.autoconfigure.MongoClientSettingsBuilderCustomizer;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mongodb.MongoDBContainer;

/**
 * Manual benchmark of audit intake on a real broker and MongoDB replica set. Not part of the build:
 * run with {@code -Dtest=AuditThroughputBench -Daudit.bench=true}.
 */
@SpringBootTest(
    properties = {
      "shp.auth.authority=https://idp.test/realms/shp",
      "shp.auth.audience=shp-api",
      "shp.audit-blob.instance=bench-0",
      "logging.level.root=WARN"
    })
@Testcontainers
@EnabledIfSystemProperty(named = "audit.bench", matches = "true")
class AuditThroughputBench {

  private static final int MESSAGES = Integer.getInteger("audit.bench.messages", 3000);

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

  /** Count and total time of every MongoDB command the application sends. */
  static final Map<String, LongSummaryStatistics> COMMANDS = new ConcurrentHashMap<>();

  @TestConfiguration
  static class Timing {
    @Bean
    MongoClientSettingsBuilderCustomizer commandTiming() {
      return settings ->
          settings.addCommandListener(
              new CommandListener() {
                @Override
                public void commandSucceeded(CommandSucceededEvent e) {
                  var stats =
                      COMMANDS.computeIfAbsent(
                          e.getCommandName(), k -> new LongSummaryStatistics());
                  synchronized (stats) {
                    stats.accept(e.getElapsedTime(TimeUnit.MICROSECONDS));
                  }
                }
              });
    }
  }

  @Autowired RabbitTemplate rabbit;
  @Autowired MongoTemplate mongo;

  @Test
  void drainsABacklog() throws Exception {
    publish(500);
    awaitInbox(500); // warm-up

    long mongoCpu = mongoCpuMicros();
    long appCpu = appCpuNanos();
    COMMANDS.clear();
    long[] sync = journalSyncs();
    long start = System.nanoTime();
    publish(MESSAGES);
    awaitInbox(500 + MESSAGES);
    double seconds = (System.nanoTime() - start) / 1e9;

    long[] after = journalSyncs();
    System.out.printf(
        "BENCH journalSyncs/msg=%.2f syncMs=%.1f%n",
        (after[0] - sync[0]) / (double) MESSAGES,
        (after[1] - sync[1]) / 1e3 / Math.max(1, after[0] - sync[0]));
    System.out.printf(
        "BENCH messages=%d seconds=%.1f rate=%.0f/s mongoCpuMs/msg=%.3f appCpuMs/msg=%.3f"
            + " spool=%d accessLog=%d pending=%d%n",
        MESSAGES,
        seconds,
        MESSAGES / seconds,
        (mongoCpuMicros() - mongoCpu) / 1e3 / MESSAGES,
        (appCpuNanos() - appCpu) / 1e6 / MESSAGES,
        count("audit_spool"),
        count("patient_access_log"),
        count("patient_access_log_pending"));
    COMMANDS.forEach((name, v) ->
        System.out.printf("BENCH %s n=%d avgMs=%.2f%n", name, v.getCount(), v.getAverage() / 1e3));
  }

  private void publish(int n) {
    // audit.bench.rate (messages per second) paces the publisher; 0 publishes a backlog at once.
    int rate = Integer.getInteger("audit.bench.rate", 0);
    long start = System.nanoTime();
    for (int i = 0; i < n; i++) {
      while (rate > 0 && System.nanoTime() - start < i * 1_000_000_000L / rate) {
        java.util.concurrent.locks.LockSupport.parkNanos(500_000);
      }
      rabbit.send(
          "shp-events",
          "shp.audit.recorded.v1",
          MessageBuilder.withBody(AuditEvents.bytes(UUID.randomUUID()))
              .setContentType("application/json")
              .setDeliveryMode(MessageDeliveryMode.PERSISTENT)
              .build());
    }
  }

  private long[] journalSyncs() {
    var log =
        mongo
            .executeCommand("{serverStatus: 1}")
            .get("wiredTiger", org.bson.Document.class)
            .get("log", org.bson.Document.class);
    return new long[] {
      ((Number) log.get("log sync operations")).longValue(),
      ((Number) log.get("log sync time duration (usecs)")).longValue()
    };
  }

  private long count(String collection) {
    return mongo.getCollection(collection).countDocuments();
  }

  private void awaitInbox(int expected) throws InterruptedException {
    long deadline = System.nanoTime() + 600_000_000_000L;
    while (count("inbox") < expected) {
      if (System.nanoTime() > deadline) {
        throw new AssertionError("only " + count("inbox") + " of " + expected);
      }
      Thread.sleep(100);
    }
  }

  private static long mongoCpuMicros() throws Exception {
    String stat = MONGO.execInContainer("cat", "/sys/fs/cgroup/cpu.stat").getStdout();
    return Long.parseLong(stat.lines().findFirst().orElseThrow().split(" ")[1]);
  }

  private static long appCpuNanos() {
    return ((com.sun.management.OperatingSystemMXBean) ManagementFactory.getOperatingSystemMXBean())
        .getProcessCpuTime();
  }
}
