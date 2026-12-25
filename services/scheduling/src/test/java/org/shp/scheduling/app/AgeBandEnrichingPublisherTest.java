package org.shp.scheduling.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.shp.events.CloudEvent;
import org.shp.events.CloudEvents;
import org.shp.events.EventPublisher;
import org.shp.events.StoredEvent;
import org.shp.scheduling.domain.AgeBandClient;

/** SCH-23 (US-015): the relay adds {@code ageBand} to appointment-booked, without blocking it. */
class AgeBandEnrichingPublisherTest {
  private static final UUID PATIENT = UUID.fromString("0192f8a4-0000-7000-8000-000000000001");

  private final List<CloudEvent> published = new ArrayList<>();
  private final AtomicInteger lookups = new AtomicInteger();
  private Function<UUID, Optional<String>> answer;
  private Instant now;
  private AgeBandEnrichingPublisher publisher;

  @BeforeEach
  void setUp() {
    now = Instant.parse("2026-12-01T00:00:00Z");
    answer = id -> Optional.of("40-49");
    AgeBandClient client =
        id -> {
          lookups.incrementAndGet();
          return answer.apply(id);
        };
    Clock clock =
        new Clock() {
          @Override
          public ZoneId getZone() {
            return ZoneOffset.UTC;
          }

          @Override
          public Clock withZone(ZoneId zone) {
            return this;
          }

          @Override
          public Instant instant() {
            return now;
          }
        };
    publisher = new AgeBandEnrichingPublisher(published::add, client, clock);
  }

  private CloudEvent event(String type) {
    return CloudEvents.create(
        "scheduling",
        type,
        "Appointment/1",
        Map.of("appointmentId", "a1", "patientId", PATIENT.toString()),
        Clock.fixed(now, ZoneOffset.UTC),
        null);
  }

  private String band(int index) {
    return published.get(index).data().path("ageBand").asString();
  }

  @Test
  @DisplayName("appointment-booked gets the band from clinical")
  void addsTheBand() {
    publisher.publish(event(AgeBandEnrichingPublisher.BOOKED));

    assertThat(band(0)).isEqualTo("40-49");
    assertThat(published.get(0).data().path("appointmentId").asString()).isEqualTo("a1");
  }

  @Test
  @DisplayName("the band is cached for 24 hours, then looked up again")
  void cachesForADay() {
    publisher.publish(event(AgeBandEnrichingPublisher.BOOKED));
    publisher.publish(event(AgeBandEnrichingPublisher.BOOKED));
    assertThat(lookups).hasValue(1);

    now = now.plus(Duration.ofHours(24)).plusSeconds(1);
    answer = id -> Optional.of("50-59");
    publisher.publish(event(AgeBandEnrichingPublisher.BOOKED));

    assertThat(lookups).hasValue(2);
    assertThat(band(2)).isEqualTo("50-59");
  }

  @Test
  @DisplayName("a clinical error does not block publishing: ageBand is unknown and not cached")
  void clinicalErrorGivesUnknown() {
    answer =
        id -> {
          throw new IllegalStateException("clinical down");
        };
    publisher.publish(event(AgeBandEnrichingPublisher.BOOKED));
    assertThat(published).hasSize(1);
    assertThat(band(0)).isEqualTo("unknown");

    answer = id -> Optional.of("30-39");
    publisher.publish(event(AgeBandEnrichingPublisher.BOOKED));
    assertThat(band(1)).isEqualTo("30-39");
  }

  @Test
  @DisplayName("an unknown patient gives ageBand unknown")
  void unknownPatient() {
    answer = id -> Optional.empty();
    publisher.publish(event(AgeBandEnrichingPublisher.BOOKED));
    assertThat(band(0)).isEqualTo("unknown");
  }

  @Test
  @DisplayName("other events pass through untouched and cause no lookup")
  void otherEventsAreUntouched() {
    CloudEvent cancelled = event("shp.scheduling.appointment-cancelled.v1");
    publisher.publish(cancelled);

    assertThat(published).containsExactly(cancelled);
    assertThat(lookups).hasValue(0);
  }

  @Test
  void aBatchRewritesOnlyTheBookedEvent() {
    var forwarded = new ArrayList<StoredEvent>();
    EventPublisher delegate =
        new EventPublisher() {
          @Override
          public void publish(CloudEvent e) {
            throw new AssertionError("batch expected");
          }

          @Override
          public List<RuntimeException> publishBatch(List<StoredEvent> events) {
            forwarded.addAll(events);
            return java.util.Collections.nCopies(events.size(), null);
          }
        };
    AgeBandClient client = id -> Optional.of("40-49");
    var batching = new AgeBandEnrichingPublisher(delegate, client, Clock.systemUTC());
    var other = stored(event("shp.scheduling.appointment-cancelled.v1"));
    var booked = stored(event(AgeBandEnrichingPublisher.BOOKED));

    assertThat(batching.publishBatch(List.of(other, booked))).containsExactly(null, null);

    assertThat(forwarded.get(0)).isSameAs(other);
    assertThat(forwarded.get(1).toCloudEvent().data().path("ageBand").asString())
        .isEqualTo("40-49");
  }

  @Test
  void slowLookupsStopAtTheBatchBudgetAndTheRestIsNotAttempted() {
    var now = new java.util.concurrent.atomic.AtomicReference<>(Instant.EPOCH);
    Clock ticking =
        new Clock() {
          @Override
          public java.time.ZoneId getZone() {
            return ZoneOffset.UTC;
          }

          @Override
          public Clock withZone(java.time.ZoneId zone) {
            return this;
          }

          @Override
          public Instant instant() {
            return now.get();
          }
        };
    AgeBandClient slow =
        id -> {
          now.set(now.get().plusSeconds(6));
          return Optional.of("40-49");
        };
    EventPublisher delegate =
        new EventPublisher() {
          @Override
          public void publish(CloudEvent e) {
            throw new AssertionError("batch expected");
          }

          @Override
          public List<RuntimeException> publishBatch(List<StoredEvent> events) {
            return java.util.Collections.nCopies(events.size(), null);
          }
        };
    var events =
        java.util.stream.IntStream.range(0, 5)
            .mapToObj(n ->
                stored(
                    CloudEvents.create(
                        "scheduling",
                        AgeBandEnrichingPublisher.BOOKED,
                        "Appointment/" + n,
                        Map.of("patientId", java.util.UUID.randomUUID().toString()))))
            .toList();

    // two look-ups of 6 s pass the 10 s budget: the other three rows wait for the next round
    assertThat(new AgeBandEnrichingPublisher(delegate, slow, ticking).publishBatch(events))
        .hasSize(2);
  }

  private static StoredEvent stored(CloudEvent e) {
    return new StoredEvent(e.id(), e.type(), e.subject(), CloudEvents.toJson(e));
  }
}
