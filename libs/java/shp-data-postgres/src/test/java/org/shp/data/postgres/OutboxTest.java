package org.shp.data.postgres;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.shp.events.CloudEvent;
import org.shp.events.CloudEvents;
import org.shp.events.EventPublisher;
import org.shp.events.EventRejectedException;
import org.shp.events.EventSchemas;
import org.shp.events.StoredEvent;
import org.shp.events.Uuids;

class OutboxTest extends PostgresTestBase {
  static final Instant T0 = Instant.parse("2026-11-20T02:00:00Z");
  final PostgresOutbox outbox = new PostgresOutbox(JDBC);

  static CloudEvent evt(int n) {
    return CloudEvents.create(
        "scheduling",
        "shp.scheduling.appointment-checked-in.v1",
        "Appointment/0192f8a4-6c1e-7b2a-9f00-1a2b3c4d5e%02d".formatted(n),
        Map.of(
            "appointmentId",
            Uuids.v7(),
            "version",
            n,
            "patientId",
            Uuids.v7(),
            "practitionerId",
            Uuids.v7(),
            "specialty",
            "cardiology",
            "checkedInAt",
            "2026-12-03T01:15:00Z"),
        Clock.fixed(T0.plusSeconds(n), ZoneOffset.UTC),
        null);
  }

  static final class Recording implements EventPublisher {
    final ConcurrentLinkedQueue<CloudEvent> published = new ConcurrentLinkedQueue<>();
    volatile Integer failOnVersion;
    volatile String failMessage = "bus down";
    volatile long delayMs;

    @Override
    public void publish(CloudEvent e) {
      if (failOnVersion != null && e.data().get("version").asInt() == failOnVersion) {
        throw new IllegalStateException(failMessage);
      }
      if (delayMs > 0) {
        try {
          Thread.sleep(delayMs);
        } catch (InterruptedException ex) {
          Thread.currentThread().interrupt();
        }
      }
      published.add(e);
    }

    List<Integer> versions() {
      return published.stream().map(e -> e.data().get("version").asInt()).toList();
    }
  }

  OutboxRelay relay(EventPublisher p, int batch) {
    return new OutboxRelay(JDBC, TX, p, Clock.systemUTC(), batch, Duration.ofSeconds(1));
  }

  OutboxRelay relayAt(EventPublisher p, Instant now) {
    return new OutboxRelay(JDBC, TX, p, new MutableClock(now), 100, Duration.ofSeconds(1));
  }

  void add(CloudEvent... events) {
    TX.executeWithoutResult(s -> List.of(events).forEach(outbox::add));
  }

  @Test
  void dataChangeAndEventCommitOrRollBackTogether() {
    TX.executeWithoutResult(s -> {
      insertThing("a");
      outbox.add(evt(1));
      s.setRollbackOnly();
    });
    assertThat(count("SELECT count(*) FROM thing")).isZero();
    assertThat(count("SELECT count(*) FROM outbox")).isZero();
    add(evt(1));
    assertThat(count("SELECT count(*) FROM outbox WHERE published_at IS NULL")).isEqualTo(1);
  }

  @Test
  void addOutsideATransactionIsRefused() {
    assertThatThrownBy(() -> outbox.add(evt(1))).isInstanceOf(IllegalStateException.class);
  }

  @Test
  void relayPublishesInTimeOrderAndMarksPublished() {
    var pub = new Recording();
    add(evt(3), evt(1), evt(2));
    assertThat(relay(pub, 100).relayOnce()).isEqualTo(3);
    assertThat(pub.versions()).containsExactly(1, 2, 3);
    assertThat(relay(pub, 100).relayOnce()).isZero();
    assertThat(count("SELECT count(*) FROM outbox WHERE published_at IS NOT NULL")).isEqualTo(3);
  }

  @Test
  void publishedEventIsTheSameCloudEventThatWasStored() {
    var pub = new Recording();
    var original = evt(1);
    add(original);
    relay(pub, 100).relayOnce();
    var got = pub.published.peek();
    assertThat(got).isEqualTo(original);
    assertThat(EventSchemas.validate(got)).isEmpty();
  }

  /** Confirms everything except the listed versions, like a bus that nacks single messages. */
  static final class Nacking implements EventPublisher {
    final List<List<Integer>> batches = new java.util.concurrent.CopyOnWriteArrayList<>();
    final Set<Integer> nack = new HashSet<>();

    @Override
    public void publish(CloudEvent event) {
      throw new AssertionError("the relay publishes in batches");
    }

    @Override
    public List<RuntimeException> publishBatch(List<StoredEvent> events) {
      var versions = new ArrayList<Integer>();
      var results = new ArrayList<RuntimeException>();
      for (StoredEvent e : events) {
        int version = e.toCloudEvent().data().get("version").asInt();
        versions.add(version);
        results.add(nack.contains(version) ? new EventRejectedException("nack") : null);
      }
      batches.add(versions);
      return results;
    }
  }

  static CloudEvent sameSubject(CloudEvent e, String subject) {
    return new CloudEvent(
        e.specVersion(),
        e.id(),
        e.source(),
        e.type(),
        subject,
        e.time(),
        e.dataContentType(),
        e.dataSchema(),
        e.traceParent(),
        e.data());
  }

  @Test
  void onlyConfirmedRowsAreMarkedAndALaterEventOfTheSameSubjectWaits() {
    var pub = new Nacking();
    pub.nack.add(2);
    add(evt(1), sameSubject(evt(2), "Appointment/x"), evt(3), sameSubject(evt(4), "Appointment/x"));
    assertThatThrownBy(() -> relay(pub, 100).relayOnce())
        .isInstanceOfSatisfying(
            OutboxRelay.OutboxPublishException.class,
            e -> assertThat(e).hasRootCauseMessage("nack"));
    assertThat(pub.batches).containsExactly(List.of(1, 2, 3));
    assertThat(count("SELECT count(*) FROM outbox WHERE published_at IS NOT NULL")).isEqualTo(2);
    assertThat(count("SELECT count(*) FROM outbox WHERE published_at IS NULL AND attempts = 1"))
        .isEqualTo(1);
    assertThat(count("SELECT count(*) FROM outbox WHERE published_at IS NULL AND attempts = 0"))
        .isEqualTo(1);
    pub.nack.clear();
    pub.batches.clear();
    var next = relayAt(pub, Instant.now().plusSeconds(2));
    assertThat(next.relayOnce()).isEqualTo(1);
    assertThat(next.relayOnce()).isEqualTo(1);
    assertThat(pub.batches).containsExactly(List.of(2), List.of(4));
  }

  @Test
  void versionTwoNeverOvertakesALockedVersionOne() throws Exception {
    add(sameSubject(evt(1), "Appointment/x"), sameSubject(evt(2), "Appointment/x"), evt(3));
    var locked = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var other = new Nacking();
    try (var pool = Executors.newSingleThreadExecutor()) {
      var a =
          pool.submit(() ->
              TX.executeWithoutResult(s -> {
                JDBC.sql("SELECT id FROM outbox ORDER BY occurred_at LIMIT 1 FOR UPDATE")
                    .query(String.class)
                    .single();
                locked.countDown();
                try {
                  release.await(20, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                  throw new IllegalStateException(e);
                }
              }));
      assertThat(locked.await(20, TimeUnit.SECONDS)).isTrue();
      assertThat(relay(other, 100).relayOnce()).isEqualTo(1);
      assertThat(other.batches).containsExactly(List.of(3));
      release.countDown();
      a.get();
    }
  }

  @Test
  void oneUnroutableRowDoesNotHoldBackTheOthers() {
    var pub = new Nacking();
    pub.nack.add(1);
    var clock = new MutableClock(T0);
    add(IntStream.rangeClosed(1, 151).mapToObj(OutboxTest::evt).toArray(CloudEvent[]::new));
    add(sameSubject(evt(152), evt(1).subject()));
    var relay = new OutboxRelay(JDBC, TX, pub, clock, 100, Duration.ofSeconds(1));
    assertThatThrownBy(relay::relayOnce).isInstanceOf(OutboxRelay.OutboxPublishException.class);
    assertThat(relay.relayOnce()).isEqualTo(51); // the failed row and its successor wait
    assertThat(count("SELECT count(*) FROM outbox WHERE published_at IS NULL")).isEqualTo(2);
    // backoff grows exponentially and caps at 30 s while never running early
    clock.now = clock.now.plusSeconds(1);
    assertThatThrownBy(relay::relayOnce).isInstanceOf(OutboxRelay.OutboxPublishException.class);
    clock.now = clock.now.plusSeconds(1); // still within 2 s backoff
    assertThat(relay.relayOnce()).isZero();
    for (int step = 0; step < 6; step++) {
      clock.now = clock.now.plusSeconds(31);
      assertThatThrownBy(relay::relayOnce).isInstanceOf(OutboxRelay.OutboxPublishException.class);
    }
    clock.now = clock.now.plusSeconds(29); // capped at 30 s
    assertThat(relay.relayOnce()).isZero();
    pub.nack.clear();
    clock.now = clock.now.plusSeconds(1);
    assertThat(relay.relayOnce()).isEqualTo(1);
    assertThat(relay.relayOnce()).isEqualTo(1);
    assertThat(count("SELECT count(*) FROM outbox WHERE published_at IS NULL")).isZero();
  }

  @Test
  void attemptsStopAtTheColumnMaximumAndConfirmedRowsStayMarked() {
    var pub = new Nacking();
    pub.nack.add(1);
    add(evt(1), evt(2));
    JDBC.sql("UPDATE outbox SET attempts = 32767").update();
    assertThatThrownBy(() -> relay(pub, 100).relayOnce())
        .isInstanceOf(OutboxRelay.OutboxPublishException.class);
    assertThat(count("SELECT count(*) FROM outbox WHERE published_at IS NOT NULL")).isEqualTo(1);
    assertThat(count("SELECT max(attempts) FROM outbox WHERE published_at IS NULL"))
        .isEqualTo(32767);
  }

  @Test
  void storedJsonIsRewrittenOnlyForForeignFieldsOrTheSizeLimit() {
    var sent = new ArrayList<String>();
    EventPublisher pub =
        new EventPublisher() {
          @Override
          public void publish(CloudEvent event) {
            throw new AssertionError("the relay publishes in batches");
          }

          @Override
          public List<RuntimeException> publishBatch(List<StoredEvent> events) {
            events.forEach(e -> sent.add(e.json()));
            return new ArrayList<>(java.util.Collections.nCopies(events.size(), null));
          }
        };
    // about 56 KiB compact, over 64 KiB once jsonb adds a space after every comma
    var numbers = IntStream.range(0, 28_000).map(i -> 1).boxed().toList();
    var big =
        CloudEvents.create(
            "scheduling", "shp.scheduling.appointment-cancelled.v1", "A/big", Map.of("n", numbers));
    add(big);
    add(evt(2));
    JDBC.sql("UPDATE outbox SET payload = payload || '{\"extra\": \"x\"}' WHERE subject <> 'A/big'")
        .update();
    add(evt(3));

    relay(pub, 100).relayOnce();

    assertThat(sent).hasSize(3).noneMatch(json -> json.contains("extra"));
    assertThat(sent).allMatch(json -> json.getBytes(UTF_8).length <= CloudEvents.MAX_BYTES);
    assertThat(sent).contains(CloudEvents.toJson(big));
    assertThat(sent).anyMatch(json -> json.contains("\": ")); // untouched: the jsonb text form
  }

  @Test
  void crashBetweenPublishAndMarkLeavesEveryRowWaiting() {
    var pub = new Recording();
    EventPublisher crashing =
        e -> {
          if (!pub.published.isEmpty()) {
            throw new AssertionError("process dies");
          }
          pub.publish(e);
        };
    add(evt(1), evt(2));
    assertThatThrownBy(() -> relay(crashing, 100).relayOnce()).isInstanceOf(AssertionError.class);
    assertThat(count("SELECT count(*) FROM outbox WHERE published_at IS NULL")).isEqualTo(2);
    assertThat(relay(pub, 100).relayOnce()).isEqualTo(2);
    assertThat(pub.versions()).containsExactly(1, 1, 2);
  }

  @Test
  void busOutageLosesNothingAndRecoversInOrder() {
    var pub = new Recording();
    pub.failOnVersion = 2;
    add(evt(1), evt(2), evt(3));
    assertThatThrownBy(() -> relay(pub, 100).relayOnce())
        .isInstanceOfSatisfying(
            OutboxRelay.OutboxPublishException.class,
            e -> assertThat(e.publishedBeforeFailure()).isEqualTo(1));
    assertThat(pub.versions()).containsExactly(1);
    assertThat(
            JDBC.sql("SELECT attempts FROM outbox WHERE subject LIKE '%e02'")
                .query(Integer.class)
                .single())
        .isEqualTo(1);
    assertThat(
            JDBC.sql("SELECT attempts FROM outbox WHERE subject LIKE '%e03'")
                .query(Integer.class)
                .single())
        .isZero();
    pub.failOnVersion = null; // bus is back
    assertThat(relayAt(pub, Instant.now().plusSeconds(2)).relayOnce()).isEqualTo(2);
    // another subject's row that was already waiting its turn goes before the retry
    assertThat(pub.versions()).containsExactly(1, 3, 2);
  }

  @Test
  void lastErrorNeverContainsThePayload() {
    var pub = new Recording();
    pub.failOnVersion = 1;
    pub.failMessage = "broker refused";
    add(evt(1));
    assertThatThrownBy(() -> relay(pub, 100).relayOnce())
        .isInstanceOf(OutboxRelay.OutboxPublishException.class);
    String err = JDBC.sql("SELECT last_error FROM outbox").query(String.class).single();
    assertThat(err).contains("broker refused").doesNotContain("patientId");
  }

  @Test
  void severalReplicasNeverPublishAnEventTwice() throws Exception {
    var pub = new Recording();
    pub.delayMs = 3;
    add(IntStream.rangeClosed(1, 60).mapToObj(OutboxTest::evt).toArray(CloudEvent[]::new));
    try (var pool = Executors.newFixedThreadPool(4)) {
      List<Future<Integer>> futures = new ArrayList<>();
      for (int i = 0; i < 4; i++) {
        var r = relay(pub, 10);
        futures.add(
            pool.submit(() -> {
              int total = 0;
              int sent;
              do {
                sent = r.relayOnce();
                total += sent;
              } while (sent > 0);
              return total;
            }));
      }
      int sum = 0;
      for (var f : futures) {
        sum += f.get();
      }
      assertThat(sum).isEqualTo(60);
    }
    assertThat(pub.published).hasSize(60);
    assertThat(pub.published.stream().map(CloudEvent::id).distinct().count()).isEqualTo(60);
    assertThat(count("SELECT count(*) FROM outbox WHERE published_at IS NULL")).isZero();
  }

  @Test
  void validateFlagRejectsAnEventThatBreaksItsSchema() {
    var bad =
        CloudEvents.create(
            "scheduling",
            "shp.scheduling.appointment-booked.v1",
            "Appointment/0192f8a4-6c1e-7b2a-9f00-1a2b3c4d5e70",
            Map.of("appointmentId", "x"));
    assertThatThrownBy(() -> TX.executeWithoutResult(s -> outbox.add(bad, true)))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void backgroundLoopPublishesWithoutBeingAsked() throws Exception {
    var pub = new Recording();
    add(evt(1));
    var r = new OutboxRelay(JDBC, TX, pub, Clock.systemUTC(), 100, Duration.ofMillis(50));
    r.start();
    try {
      long deadline = System.currentTimeMillis() + 5000;
      while (pub.published.isEmpty() && System.currentTimeMillis() < deadline) {
        Thread.sleep(20);
      }
      assertThat(pub.published).hasSize(1);
      assertThat(r.isRunning()).isTrue();
    } finally {
      r.stop();
    }
    assertThat(r.isRunning()).isFalse();
  }

  @Test
  void loopAdvancesPastMoreThanOneBatchOfUnroutableSubjectsWithoutBusyLooping() throws Exception {
    var pub = new Nacking();
    for (int i = 1; i <= 105; i++) {
      pub.nack.add(i);
    }
    add(IntStream.rangeClosed(1, 106).mapToObj(OutboxTest::evt).toArray(CloudEvent[]::new));
    // pollInterval=1s: if loop() backed off after the first 100 failed, their 1s backoff would
    // already expire during the 2s sleep and row 106 would starve forever.
    var r = new OutboxRelay(JDBC, TX, pub, Clock.systemUTC(), 100, Duration.ofSeconds(1));
    r.start();
    try {
      long deadline = System.currentTimeMillis() + 3000;
      while (count("SELECT count(*) FROM outbox WHERE published_at IS NOT NULL") == 0
          && System.currentTimeMillis() < deadline) {
        Thread.sleep(20);
      }
      assertThat(count("SELECT count(*) FROM outbox WHERE published_at IS NOT NULL")).isEqualTo(1);
      assertThat(count("SELECT count(*) FROM outbox WHERE published_at IS NULL")).isEqualTo(105);
      // All 105 remaining rows are waiting: the loop must sleep pollInterval rather than spin.
      int batchesAfterGoodRow = pub.batches.size();
      Thread.sleep(250);
      assertThat(pub.batches.size()).isEqualTo(batchesAfterGoodRow);
      assertThat(batchesAfterGoodRow).isEqualTo(2);
    } finally {
      r.stop();
    }
  }

  @Test
  void aWaitingHeadKeepsItsSubjectInOrderWithoutHidingOtherRows() {
    var pub = new Nacking();
    pub.nack.add(1);
    var clock = new MutableClock(T0.plusSeconds(10_000));
    var relay = new OutboxRelay(JDBC, TX, pub, clock, 2, Duration.ofSeconds(1));
    add(evt(1));
    // more later events of the failed subject than the candidate window holds
    add(
        IntStream.rangeClosed(2, 1101)
            .mapToObj(i -> sameSubject(evt(i), evt(1).subject()))
            .toArray(CloudEvent[]::new));
    assertThatThrownBy(relay::relayOnce).isInstanceOf(OutboxRelay.OutboxPublishException.class);
    add(evt(1102));
    assertThat(relay.relayOnce()).isEqualTo(1);
    assertThat(pub.batches).containsExactly(List.of(1), List.of(1102));
    assertThat(relay.relayOnce()).isZero();
    // the route is back: the head goes first, although all later events are older than its retry
    pub.nack.clear();
    pub.batches.clear();
    clock.now = clock.now.plusSeconds(1);
    for (int i = 0; i < 3; i++) {
      assertThat(relay.relayOnce()).isEqualTo(1);
    }
    assertThat(pub.batches).containsExactly(List.of(1), List.of(2), List.of(3));
  }

  @Test
  void anOlderEventCommittedAfterALaterOneFailedIsNotStuck() {
    var pub = new Nacking();
    pub.nack.add(2);
    var clock = new MutableClock(T0.plusSeconds(10_000));
    var relay = new OutboxRelay(JDBC, TX, pub, clock, 10, Duration.ofSeconds(1));
    add(sameSubject(evt(2), "Appointment/x"));
    assertThatThrownBy(relay::relayOnce).isInstanceOf(OutboxRelay.OutboxPublishException.class);
    add(sameSubject(evt(1), "Appointment/x"));
    pub.nack.clear();
    pub.batches.clear();
    assertThat(relay.relayOnce()).isEqualTo(1);
    clock.now = clock.now.plusSeconds(1);
    assertThat(relay.relayOnce()).isEqualTo(1);
    assertThat(pub.batches).containsExactly(List.of(1), List.of(2));
  }

  @Test
  void aRestartedRelayKeepsTheRetryTime() {
    var pub = new Nacking();
    pub.nack.add(1);
    Instant now = T0.plusSeconds(10_000);
    add(evt(1));
    assertThatThrownBy(() -> relayAt(pub, now).relayOnce())
        .isInstanceOf(OutboxRelay.OutboxPublishException.class);
    assertThat(count("SELECT extract(epoch FROM next_attempt_at)::bigint FROM outbox"))
        .isEqualTo(now.getEpochSecond() + 1);
    pub.nack.clear();
    assertThat(relayAt(pub, now.plusMillis(999)).relayOnce()).isZero();
    assertThat(relayAt(pub, now.plusSeconds(1)).relayOnce()).isEqualTo(1);
  }

  @Test
  void twoRelaysShareTheRetryTimesAndTryARefusedRowOnce() throws Exception {
    var pub = new Nacking();
    IntStream.rangeClosed(1, 100).forEach(pub.nack::add);
    add(IntStream.rangeClosed(1, 200).mapToObj(OutboxTest::evt).toArray(CloudEvent[]::new));
    var clock = new MutableClock(T0.plusSeconds(10_000));
    try (var pool = Executors.newFixedThreadPool(2)) {
      List<Future<?>> futures = new ArrayList<>();
      for (int i = 0; i < 2; i++) {
        var relay = new OutboxRelay(JDBC, TX, pub, clock, 10, Duration.ofSeconds(1));
        futures.add(
            pool.submit(() -> {
              for (int round = 0; round < 40; round++) {
                try {
                  relay.relayOnce();
                } catch (OutboxRelay.OutboxPublishException e) {
                  // the refused rows
                }
              }
            }));
      }
      for (var f : futures) {
        f.get();
      }
    }
    assertThat(pub.batches.stream().flatMap(List::stream).toList())
        .hasSize(200)
        .doesNotHaveDuplicates();
    assertThat(count("SELECT count(*) FROM outbox WHERE published_at IS NOT NULL")).isEqualTo(100);
    assertThat(count("SELECT count(*) FROM outbox WHERE published_at IS NULL AND attempts = 1"))
        .isEqualTo(100);
  }

  @Test
  void dueRetriesBlockedByAnOlderEventDoNotFillTheRetryWindow() {
    // 1,000 subjects whose v2 failed and is due, each behind a late v1 that was refused and is
    // still waiting. The batch size of 10 gives a window of 1,000: one retry is queued behind them.
    var now = T0.plusSeconds(10_000);
    JDBC.sql(
            """
            INSERT INTO outbox (id, event_type, subject, payload, occurred_at, next_attempt_at)
            SELECT gen_random_uuid(), 'shp.test.v1', 'S/' || n, '{}'::jsonb,
                CAST(:occurred AS timestamptz) + make_interval(secs => v),
                CAST(:now AS timestamptz)
                    + make_interval(secs => CASE v WHEN 1 THEN 3600 ELSE -10 END)
            FROM generate_series(1, 1000) n, generate_series(1, 2) v\
            """)
        .param("occurred", Timestamp.from(T0))
        .param("now", Timestamp.from(now))
        .update();
    var good = evt(1);
    add(good);
    JDBC.sql("UPDATE outbox SET next_attempt_at = ? WHERE id = ?")
        .params(Timestamp.from(now.minusSeconds(1)), UUID.fromString(good.id()))
        .update();
    var sent = new ArrayList<String>();
    var relay =
        new OutboxRelay(
            JDBC, TX, e -> sent.add(e.id()), new MutableClock(now), 10, Duration.ofSeconds(1));

    assertThat(relay.relayOnce()).isEqualTo(1);
    assertThat(sent).containsExactly(good.id());
  }

  @Test
  void manyMoreRefusedRowsThanTheWindowDoNotStarveTheRowBehindThem() {
    var pub = new Nacking();
    IntStream.rangeClosed(1, 3000).forEach(pub.nack::add);
    add(IntStream.rangeClosed(1, 3001).mapToObj(OutboxTest::evt).toArray(CloudEvent[]::new));
    // a slow relay: the first backoffs have expired long before it reaches the last row
    var clock = new MutableClock(T0.plusSeconds(10_000));
    var relay = new OutboxRelay(JDBC, TX, pub, clock, 10, Duration.ofSeconds(1));
    int sent = 0;
    for (int round = 0; round < 320 && sent == 0; round++) {
      try {
        sent = relay.relayOnce();
      } catch (OutboxRelay.OutboxPublishException e) {
        sent = e.publishedBeforeFailure();
      }
      clock.now = clock.now.plusSeconds(1);
    }
    assertThat(sent).isEqualTo(1);
    assertThat(count("SELECT count(*) FROM outbox WHERE published_at IS NOT NULL")).isEqualTo(1);
  }

  @Test
  void busDownFailuresBackOffInsteadOfContinuingImmediately() {
    EventPublisher down =
        new EventPublisher() {
          @Override
          public void publish(CloudEvent event) {
            throw new AssertionError("the relay publishes in batches");
          }

          @Override
          public List<RuntimeException> publishBatch(List<StoredEvent> events) {
            return List.of(new IllegalStateException("broker unreachable"));
          }
        };
    add(evt(1), evt(2));
    assertThatThrownBy(() -> relay(down, 100).relayOnce())
        .isInstanceOfSatisfying(
            OutboxRelay.OutboxPublishException.class,
            e -> {
              assertThat(e.publishedBeforeFailure()).isZero();
              assertThat(e.continueImmediately()).isFalse();
            });
  }
}
