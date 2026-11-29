package org.shp.scheduling.messaging;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.shp.data.postgres.PostgresOutbox;
import org.shp.events.CloudEvent;
import org.shp.events.CloudEvents;
import org.shp.events.EventPublisher;
import org.shp.scheduling.domain.AgeBandClient;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.rabbitmq.RabbitMQContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * SCH-23 (US-015): the REAL outbox relay bean publishes rows written to the outbox through the age
 * band decorator. The bus publisher and the clinical lookup are test doubles; the relay, the outbox
 * and the bean post-processor are the production ones.
 */
@SpringBootTest(
    properties = {
      "shp.auth.authority=https://idp.test/realms/shp",
      "shp.auth.audience=shp-api",
    })
@Testcontainers
class AgeBandRelayWiringTest {
  private static final UUID KNOWN = UUID.fromString("0192f8a4-0000-7000-8000-0000000000a1");
  private static final UUID FAILING = UUID.fromString("0192f8a4-0000-7000-8000-0000000000a2");
  private static final String BOOKED = "shp.scheduling.appointment-booked.v1";
  private static final String CHANGED = "shp.scheduling.appointment-status-changed.v1";

  @Container @ServiceConnection
  static final PostgreSQLContainer DB =
      new PostgreSQLContainer(
          DockerImageName.parse(
                  System.getenv().getOrDefault("SHP_TEST_POSTGRES_IMAGE", "postgres:16-alpine"))
              .asCompatibleSubstituteFor("postgres"));

  @Container @ServiceConnection
  static final RabbitMQContainer BUS =
      new RabbitMQContainer(
          DockerImageName.parse(
                  System.getenv().getOrDefault("SHP_TEST_RABBITMQ_IMAGE", "rabbitmq:4-management"))
              .asCompatibleSubstituteFor("rabbitmq"));

  static final List<CloudEvent> BUS_EVENTS = new CopyOnWriteArrayList<>();

  @TestConfiguration
  static class Doubles {
    @Bean
    EventPublisher busPublisher() {
      return BUS_EVENTS::add;
    }

    @Bean
    @Primary
    AgeBandClient fakeAgeBandClient() {
      return id -> {
        if (FAILING.equals(id)) {
          throw new IllegalStateException("clinical is down");
        }
        return Optional.of("40-49");
      };
    }
  }

  @Autowired PostgresOutbox outbox;
  @Autowired TransactionTemplate tx;
  @Autowired JdbcClient jdbc;
  @Autowired Clock clock;

  @BeforeEach
  void reset() {
    jdbc.sql("TRUNCATE scheduling.outbox").update();
    BUS_EVENTS.clear();
  }

  private void write(String type, UUID patient) {
    CloudEvent event =
        CloudEvents.create(
            "scheduling",
            type,
            "Appointment/1",
            Map.of("appointmentId", UUID.randomUUID().toString(), "patientId", patient.toString()),
            clock,
            null);
    tx.executeWithoutResult(s -> outbox.add(event));
  }

  private CloudEvent awaitBus(String type) {
    await().atMost(Duration.ofSeconds(20)).until(() -> find(type) != null);
    return find(type);
  }

  private CloudEvent find(String type) {
    return BUS_EVENTS.stream().filter(e -> type.equals(e.type())).findFirst().orElse(null);
  }

  @Test
  @DisplayName("the relay publishes appointment-booked with the band from clinical")
  void relayEnrichesBooked() {
    write(BOOKED, KNOWN);
    assertThat(awaitBus(BOOKED).data().path("ageBand").asString()).isEqualTo("40-49");
  }

  @Test
  @DisplayName("a clinical error gives ageBand unknown and the relay keeps going")
  void clinicalErrorDoesNotStopTheRelay() {
    write(BOOKED, FAILING);
    write(BOOKED, KNOWN);
    await().atMost(Duration.ofSeconds(20)).until(() -> BUS_EVENTS.size() == 2);
    assertThat(BUS_EVENTS.get(0).data().path("ageBand").asString()).isEqualTo("unknown");
    assertThat(BUS_EVENTS.get(1).data().path("ageBand").asString()).isEqualTo("40-49");
    await()
        .atMost(Duration.ofSeconds(10))
        .until(() ->
            jdbc.sql("SELECT count(*) FROM scheduling.outbox WHERE published_at IS NULL")
                    .query(Long.class)
                    .single()
                == 0L);
  }

  @Test
  @DisplayName("another event type passes through unchanged")
  void otherTypesPassThrough() {
    write(CHANGED, KNOWN);
    CloudEvent out = awaitBus(CHANGED);
    assertThat(out.data().has("ageBand")).isFalse();
    assertThat(out.data().path("patientId").asString()).isEqualTo(KNOWN.toString());
  }
}
