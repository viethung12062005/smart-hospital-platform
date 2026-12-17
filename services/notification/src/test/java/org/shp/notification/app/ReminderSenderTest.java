package org.shp.notification.app;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Date;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.bson.Document;
import org.junit.jupiter.api.Test;
import org.shp.notification.infra.MongoReminderWorkQueue;

class ReminderSenderTest {

  private static final Instant NOW = Instant.parse("2026-11-18T12:00:00Z");

  private static Document claimed(int attempt) {
    return new Document("_id", "reminder-1")
        .append("status", "sending")
        .append("attempts", attempt)
        .append("lockedUntil", Date.from(NOW.plusSeconds(120)));
  }

  private static MongoReminderWorkQueue ownedQueue() {
    MongoReminderWorkQueue queue = mock(MongoReminderWorkQueue.class);
    when(queue.beginSend(any(), any())).thenReturn(true);
    when(queue.endSend(any())).thenReturn(true);
    return queue;
  }

  private static NotificationMessage message(String channel) {
    return new NotificationMessage("fake-recipient", "Reminder", "Appointment reminder");
  }

  private static NotificationChannel channel(
      String name, NotificationResult result, AtomicInteger calls) {
    return new NotificationChannel() {
      @Override
      public String channelName() {
        return name;
      }

      @Override
      public NotificationResult send(NotificationMessage message) {
        calls.incrementAndGet();
        return result;
      }
    };
  }

  @Test
  void primaryFailureFallsBackAndStopsAfterSuccess() {
    MongoReminderWorkQueue queue = ownedQueue();
    when(queue.finishAttempt(any(), anyList(), any(), eq(true), eq(false))).thenReturn(true);

    AtomicInteger pushCalls = new AtomicInteger();
    AtomicInteger emailCalls = new AtomicInteger();
    AtomicInteger smsCalls = new AtomicInteger();

    ReminderSender sender =
        new ReminderSender(
            queue,
            List.of(
                channel("push", NotificationResult.definiteFailure("provider-rejected"), pushCalls),
                channel("email", NotificationResult.success("email-123"), emailCalls),
                channel("sms", NotificationResult.success("sms-123"), smsCalls)),
            new SimpleMeterRegistry(),
            Clock.fixed(NOW, ZoneOffset.UTC));

    assertTrue(
        sender.sendClaimed(
            claimed(1), List.of("push", "email", "sms"), ReminderSenderTest::message));

    assertEquals(1, pushCalls.get());
    assertEquals(1, emailCalls.get());
    assertEquals(0, smsCalls.get());

    verify(queue)
        .finishAttempt(any(), argThat(list -> list.size() == 2), any(), eq(true), eq(false));
  }

  @Test
  void fifthFailureFinishesAsDeadLetter() {
    MongoReminderWorkQueue queue = ownedQueue();
    when(queue.finishAttempt(any(), anyList(), any(), eq(false), eq(false))).thenReturn(true);

    ReminderSender sender =
        new ReminderSender(
            queue,
            List.of(
                channel(
                    "push",
                    NotificationResult.definiteFailure("provider-rejected"),
                    new AtomicInteger())),
            new SimpleMeterRegistry(),
            Clock.fixed(NOW, ZoneOffset.UTC));

    assertTrue(sender.sendClaimed(claimed(5), List.of("push"), ReminderSenderTest::message));

    verify(queue)
        .finishAttempt(
            argThat(doc -> doc.getInteger("attempts") == 5),
            argThat(list -> list.size() == 1 && list.get(0).getInteger("attemptNo") == 5),
            any(),
            eq(false),
            eq(false));
  }

  @Test
  void rejectedStaleWorkerDoesNotReportSuccess() {
    MongoReminderWorkQueue queue = ownedQueue();

    ReminderSender sender =
        new ReminderSender(
            queue,
            List.of(channel("push", NotificationResult.success(null), new AtomicInteger())),
            new SimpleMeterRegistry(),
            Clock.fixed(NOW, ZoneOffset.UTC));

    assertFalse(sender.sendClaimed(claimed(2), List.of("push"), ReminderSenderTest::message));
  }

  @Test
  void aWorkerThatLostItsClaimDoesNotCallTheProvider() {
    MongoReminderWorkQueue queue = mock(MongoReminderWorkQueue.class);
    AtomicInteger providerCalls = new AtomicInteger();

    ReminderSender sender =
        new ReminderSender(
            queue,
            List.of(channel("push", NotificationResult.success(null), providerCalls)),
            new SimpleMeterRegistry(),
            Clock.fixed(NOW, ZoneOffset.UTC));

    assertFalse(sender.sendClaimed(claimed(1), List.of("push"), ReminderSenderTest::message));

    assertEquals(0, providerCalls.get());
    verify(queue, never()).finishAttempt(any(), anyList(), any(), anyBoolean(), anyBoolean());
  }

  @Test
  void messagePreparationFailureIsNotTreatedAsProviderFailure() {
    MongoReminderWorkQueue queue = ownedQueue();
    AtomicInteger providerCalls = new AtomicInteger();

    ReminderSender sender =
        new ReminderSender(
            queue,
            List.of(channel("push", NotificationResult.success(null), providerCalls)),
            new SimpleMeterRegistry(),
            Clock.fixed(NOW, ZoneOffset.UTC));

    assertThrows(
        IllegalStateException.class,
        () ->
            sender.sendClaimed(
                claimed(1),
                List.of("push"),
                channelName -> {
                  throw new IllegalStateException("Contact unavailable");
                }));

    assertEquals(0, providerCalls.get());
    verify(queue, never()).finishAttempt(any(), anyList(), any(), anyBoolean(), anyBoolean());
  }

  @Test
  void recordsLatencyFromDueAtToSentTaggedByChannelAndKind() {
    MongoReminderWorkQueue queue = ownedQueue();
    when(queue.finishAttempt(any(), anyList(), any(), eq(true), eq(false))).thenReturn(true);
    SimpleMeterRegistry registry = new SimpleMeterRegistry();

    ReminderSender sender =
        new ReminderSender(
            queue,
            List.of(channel("push", NotificationResult.success("push-1"), new AtomicInteger())),
            registry,
            Clock.fixed(NOW, ZoneOffset.UTC));

    Document doc =
        claimed(1).append("kind", "t-6h").append("dueAt", Date.from(NOW.minusSeconds(90)));

    assertTrue(sender.sendClaimed(doc, List.of("push"), ReminderSenderTest::message));

    io.micrometer.core.instrument.Timer timer =
        registry
            .get("shp.notification.send.latency")
            .tags("channel", "push", "kind", "t-6h")
            .timer();
    assertEquals(1, timer.count());
    assertEquals(90.0, timer.totalTime(java.util.concurrent.TimeUnit.SECONDS), 0.001);
    assertEquals(
        2,
        registry
            .get("shp.notification.send.latency")
            .meters()
            .iterator()
            .next()
            .getId()
            .getTags()
            .size());
  }

  @Test
  void doesNotRecordLatencyWhenSendFails() {
    MongoReminderWorkQueue queue = ownedQueue();
    when(queue.finishAttempt(any(), anyList(), any(), eq(false), anyBoolean())).thenReturn(true);
    SimpleMeterRegistry registry = new SimpleMeterRegistry();

    ReminderSender sender =
        new ReminderSender(
            queue,
            List.of(
                channel(
                    "push",
                    NotificationResult.definiteFailure("provider-rejected"),
                    new AtomicInteger())),
            registry,
            Clock.fixed(NOW, ZoneOffset.UTC));

    Document doc =
        claimed(1).append("kind", "t-6h").append("dueAt", Date.from(NOW.minusSeconds(90)));
    sender.sendClaimed(doc, List.of("push"), ReminderSenderTest::message);

    assertNoLatencyRecorded(registry);
  }

  @Test
  void aRetriedReminderIsMeasuredFromItsOriginalScheduledTime() {
    MongoReminderWorkQueue queue = ownedQueue();
    when(queue.finishAttempt(any(), anyList(), any(), eq(true), eq(false))).thenReturn(true);
    SimpleMeterRegistry registry = new SimpleMeterRegistry();

    ReminderSender sender =
        new ReminderSender(
            queue,
            List.of(channel("push", NotificationResult.success("push-2"), new AtomicInteger())),
            registry,
            Clock.fixed(NOW, ZoneOffset.UTC));

    // Due at 11:44, failed twice; the backoff moved dueAt to just before the third attempt.
    Document doc =
        claimed(3)
            .append("kind", "t-24h")
            .append("scheduledAt", Date.from(NOW.minusSeconds(16 * 60)))
            .append("dueAt", Date.from(NOW.minusSeconds(1)));

    assertTrue(sender.sendClaimed(doc, List.of("push"), ReminderSenderTest::message));

    io.micrometer.core.instrument.Timer timer =
        registry
            .get("shp.notification.send.latency")
            .tags("channel", "push", "kind", "t-24h")
            .timer();
    assertEquals(1, timer.count());
    assertEquals(960.0, timer.totalTime(java.util.concurrent.TimeUnit.SECONDS), 0.001);
  }

  @Test
  void aDeadLetteredReminderIsCountedAsAFailedSend() {
    MongoReminderWorkQueue queue = ownedQueue();
    when(queue.finishAttempt(any(), anyList(), any(), eq(false), anyBoolean())).thenReturn(true);
    SimpleMeterRegistry registry = new SimpleMeterRegistry();

    ReminderSender sender =
        new ReminderSender(
            queue,
            List.of(
                channel(
                    "sms",
                    NotificationResult.definiteFailure("provider-rejected"),
                    new AtomicInteger())),
            registry,
            Clock.fixed(NOW, ZoneOffset.UTC));

    Document doc =
        claimed(5).append("kind", "t-2h").append("dueAt", Date.from(NOW.minusSeconds(90)));
    assertTrue(sender.sendClaimed(doc, List.of("sms"), ReminderSenderTest::message));

    var failed =
        registry
            .get("shp.notification.send.failed")
            .tags("channel", "sms", "kind", "t-2h")
            .counter();
    assertEquals(1.0, failed.count(), 0.0);
    assertEquals("sms", failed.getId().getTag("channel"));
    assertEquals("t-2h", failed.getId().getTag("kind"));
    assertEquals(2, failed.getId().getTags().size());
    assertNoLatencyRecorded(registry);
  }

  @Test
  void aPermanentErrorIsCountedAsAFailedSendButATransientRetryIsNot() {
    MongoReminderWorkQueue queue = ownedQueue();
    when(queue.finishAttempt(any(), anyList(), any(), eq(false), anyBoolean())).thenReturn(true);
    SimpleMeterRegistry registry = new SimpleMeterRegistry();

    ReminderSender transientSender =
        new ReminderSender(
            queue,
            List.of(
                channel(
                    "push",
                    NotificationResult.definiteFailure("provider-rejected"),
                    new AtomicInteger())),
            registry,
            Clock.fixed(NOW, ZoneOffset.UTC));
    transientSender.sendClaimed(
        claimed(1).append("kind", "t-24h"), List.of("push"), ReminderSenderTest::message);
    assertNoFailureRecorded(registry);

    ReminderSender permanentSender =
        new ReminderSender(
            queue,
            List.of(
                channel(
                    "push",
                    NotificationResult.definiteFailure("unregistered-token"),
                    new AtomicInteger())),
            registry,
            Clock.fixed(NOW, ZoneOffset.UTC));
    permanentSender.sendClaimed(
        claimed(1).append("kind", "t-24h"), List.of("push"), ReminderSenderTest::message);
    assertEquals(
        1.0,
        registry
            .get("shp.notification.send.failed")
            .tags("channel", "push", "kind", "t-24h")
            .counter()
            .count(),
        0.0);
  }

  @Test
  void appointmentReminderSeriesExistAtZeroBeforeAnySend() {
    SimpleMeterRegistry registry = new SimpleMeterRegistry();

    new ReminderSender(ownedQueue(), List.of(), registry, Clock.fixed(NOW, ZoneOffset.UTC));

    for (String kind : List.of("t-24h", "t-6h-risk", "t-2h")) {
      for (String channel : List.of("push", "email", "sms")) {
        String[] tags = {"channel", channel, "kind", kind};
        assertEquals(0, registry.get("shp.notification.send.latency").tags(tags).timer().count());
        assertEquals(
            0.0, registry.get("shp.notification.send.failed").tags(tags).counter().count(), 0.0);
      }
    }
  }

  private static void assertNoLatencyRecorded(SimpleMeterRegistry registry) {
    assertTrue(
        registry.find("shp.notification.send.latency").timers().stream()
            .allMatch(timer -> timer.count() == 0));
  }

  private static void assertNoFailureRecorded(SimpleMeterRegistry registry) {
    assertTrue(
        registry.find("shp.notification.send.failed").counters().stream()
            .allMatch(counter -> counter.count() == 0));
  }
}
