package org.shp.notification.app;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import org.bson.Document;
import org.shp.notification.domain.ReminderKind;
import org.shp.notification.infra.MongoReminderWorkQueue;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/**
 * Handles one already-claimed reminder.
 *
 * <p>Contact information and message content are transient and are never stored in the reminder
 * document.
 */
@Service
public class ReminderSender {

  private static final String PUSH = "push";
  private static final String EMAIL = "email";
  private static final String SMS = "sms";

  private static final Set<String> PERMANENT_ERRORS =
      Set.of("invalid-number", "invalid-recipient", "unregistered-token");

  /** Histogram base name; exported as shp_notification_send_latency_seconds_bucket. */
  static final String SEND_LATENCY_METRIC = "shp.notification.send.latency";

  /**
   * Terminal failures (dead-lettered after the last attempt or a permanent error), tagged like the
   * latency histogram so the NFR-P8 compliance ratio can count them as misses.
   */
  static final String SEND_FAILED_METRIC = "shp.notification.send.failed";

  private final MongoReminderWorkQueue queue;
  private final Map<String, NotificationChannel> channels;
  private final MeterRegistry metrics;
  private final Clock clock;

  @Autowired
  public ReminderSender(
      MongoReminderWorkQueue queue,
      ObjectProvider<NotificationChannel> providers,
      MeterRegistry metrics,
      Clock clock) {
    this(queue, providers.orderedStream().toList(), metrics, clock);
  }

  public ReminderSender(
      MongoReminderWorkQueue queue,
      List<NotificationChannel> channelAdapters,
      MeterRegistry metrics,
      Clock clock) {

    this.queue = queue;
    this.metrics = metrics;
    this.clock = clock;

    Map<String, NotificationChannel> registered = new HashMap<>();

    for (NotificationChannel channel : channelAdapters) {
      if (registered.putIfAbsent(channel.channelName(), channel) != null) {
        throw new IllegalArgumentException(
            "Duplicate notification channel: " + channel.channelName());
      }
    }

    this.channels = Map.copyOf(registered);
    registerZeroSeries();
  }

  /**
   * Creates the NFR-P8 series of every appointment reminder at zero. Prometheus {@code increase()}
   * does not see the first event of a series that is born with it, so a first failure after a pod
   * start would be missed.
   */
  private void registerZeroSeries() {
    Set<String> names = new HashSet<>(channels.keySet());
    names.add(PUSH);
    names.add(EMAIL);
    names.add(SMS);

    for (ReminderKind kind :
        List.of(ReminderKind.T_24H, ReminderKind.T_6H_RISK, ReminderKind.T_2H)) {
      for (String channel : names) {
        latencyTimer(channel, kind.value());
        failedCounter(channel, kind.value());
      }
    }
  }

  /**
   * Sends through priority-ordered channels.
   *
   * <p>messageForChannel resolves a temporary message for that particular channel, or returns null
   * when the patient has no address for it. Its recipient/content must not be written to MongoDB or
   * logs.
   *
   * <p>{@code priority} holds the channels the patient's preferences allow. After an unknown push
   * outcome the one remaining possibly-accepted send goes to email when email is usable: in the
   * same claim, or in the next one after an interruption or an explicit email rejection. Without a
   * usable email the push is retried. A second unknown outcome dead-letters the reminder.
   *
   * @return true when the result was persisted by the current lock owner
   */
  public boolean sendClaimed(
      Document claimed,
      List<String> priority,
      Function<String, NotificationMessage> messageForChannel) {

    if (claimed == null || !"sending".equals(claimed.getString("status"))) {
      throw new IllegalArgumentException("Reminder must already be claimed");
    }

    int attempt = ((Number) claimed.get("attempts")).intValue();

    if (attempt < 1 || attempt > 5) {
      throw new IllegalArgumentException("Invalid attempt number");
    }

    if (priority == null
        || priority.isEmpty()
        || new HashSet<>(priority).size() != priority.size()) {
      throw new IllegalArgumentException("Invalid channel priority");
    }

    // Each channel's message is resolved at most once per claim.
    Map<String, NotificationMessage> messages = new HashMap<>();
    Function<String, NotificationMessage> prepare =
        name -> {
          if (!messages.containsKey(name)) {
            messages.put(name, messageForChannel.apply(name));
          }
          return messages.get(name);
        };

    boolean afterUnknownPush =
        MongoReminderWorkQueue.unknownOutcomes(claimed) > 0
            && PUSH.equals(claimed.getString("unknownChannel"))
            && emailUsable(claimed, priority, prepare);

    Deque<String> pending = new ArrayDeque<>(afterUnknownPush ? emailRoute(priority) : priority);
    List<Document> deliveries = new ArrayList<>();
    boolean sent = false;
    boolean retryableFailure = false;
    boolean unknownOutcome = false;

    while (!pending.isEmpty()) {
      String channelName = pending.removeFirst();
      NotificationChannel channel = channels.get(channelName);
      NotificationResult result;
      boolean called = false;

      long started = System.nanoTime();

      // Message preparation errors are not provider failures.
      NotificationMessage message = channel == null ? null : prepare.apply(channelName);

      if (message == null) {
        result = NotificationResult.definiteFailure("channel-unavailable");
      } else {
        // Nothing here can reach the provider, so an interruption is not yet a resend risk.
        NotificationChannel.Preparation preparation = prepareSend(channel, message);

        if (preparation.failure() != null) {
          result = preparation.failure();
        } else {
          // Persisted first: if this worker stops from here on, recovery knows the provider may
          // have accepted the message. A worker that lost its claim must not send.
          if (!queue.beginSend(claimed, channelName)) {
            return false;
          }

          called = true;

          try {
            result = preparation.transmission().get();
            if (result == null) {
              result = NotificationResult.failure("provider-error");
            }
          } catch (RuntimeException exception) {
            // Provider exception messages may contain PII: do not log or persist them.
            result = NotificationResult.failure("provider-error");
          }
        }
      }

      long latencyMs = Math.max(0, (System.nanoTime() - started) / 1_000_000);

      Instant attemptedAt = clock.instant();

      deliveries.add(
          new Document("attemptNo", attempt)
              .append("channel", channelName)
              .append("provider", channelName)
              .append("outcome", result.successful() ? "accepted" : "failed")
              .append("providerMessageId", result.providerMessageId())
              .append("errorCode", result.errorCode())
              .append("latencyMs", latencyMs)
              .append("attemptedAt", java.util.Date.from(attemptedAt)));

      if (result.successful()) {
        sent = true;
        break;
      }

      if (result.outcomeUnknown()) {
        boolean emailFallback =
            PUSH.equals(channelName)
                && MongoReminderWorkQueue.unknownOutcomes(claimed) == 0
                && deliveries.stream().noneMatch(d -> EMAIL.equals(d.getString("channel")))
                && emailUsable(claimed, priority, prepare);

        if (!emailFallback) {
          unknownOutcome = true;
          break;
        }

        if (!queue.recordUnknownPush(claimed)) {
          return false;
        }

        afterUnknownPush = true;
        pending = new ArrayDeque<>(emailRoute(priority));
        continue;
      }

      if (!PERMANENT_ERRORS.contains(result.errorCode())) {
        retryableFailure = true;
      }

      // The failure is a known outcome: an interruption before the next send is not a resend risk.
      if (called && !queue.endSend(claimed)) {
        return false;
      }
    }

    // After an unknown push, a permanently rejected email leaves the push to retry.
    boolean permanentFailure = !sent && !unknownOutcome && !retryableFailure && !afterUnknownPush;
    int previousUnknown = MongoReminderWorkQueue.unknownOutcomes(claimed);
    boolean unknownExhausted = unknownOutcome && previousUnknown >= 1;

    boolean persisted =
        unknownOutcome
            ? queue.finishUnknownAttempt(claimed, deliveries, clock.instant())
            : queue.finishAttempt(claimed, deliveries, clock.instant(), sent, permanentFailure);

    if (persisted) {
      for (Document delivery : deliveries) {
        metrics
            .counter(
                "shp.notification.delivery.attempts",
                "channel",
                delivery.getString("channel"),
                "outcome",
                delivery.getString("outcome"))
            .increment();
      }

      if (!sent && (attempt == 5 || permanentFailure || unknownExhausted)) {
        metrics.counter("shp.notification.deadletter.total").increment();
        recordSendFailure(claimed, deliveries.get(deliveries.size() - 1));
      }

      if (sent) {
        metrics.counter("shp.notification.sent.total").increment();
        recordSendLatency(claimed, deliveries.get(deliveries.size() - 1));
      }
    }

    return persisted;
  }

  private static NotificationChannel.Preparation prepareSend(
      NotificationChannel channel, NotificationMessage message) {
    try {
      return channel.prepare(message);
    } catch (RuntimeException exception) {
      // Nothing was sent. Exception messages may contain PII: do not log or persist them.
      return NotificationChannel.Preparation.failed("provider-error");
    }
  }

  /**
   * Email is a usable fallback when preferences allow it, an adapter is registered, the patient has
   * an address and no earlier delivery rejected that address permanently.
   */
  private boolean emailUsable(
      Document claimed, List<String> priority, Function<String, NotificationMessage> prepare) {
    if (!priority.contains(EMAIL) || !channels.containsKey(EMAIL)) {
      return false;
    }

    List<Document> history = claimed.getList("deliveries", Document.class, List.of());
    boolean rejectedForGood =
        history.stream()
            .anyMatch(d ->
                EMAIL.equals(d.getString("channel"))
                    && d.getString("errorCode") != null
                    && PERMANENT_ERRORS.contains(d.getString("errorCode")));

    return !rejectedForGood && prepare.apply(EMAIL) != null;
  }

  /** Email first, then the channels that follow it in the priority; never push again. */
  private static List<String> emailRoute(List<String> priority) {
    return priority.subList(priority.indexOf(EMAIL), priority.size()).stream()
        .filter(name -> !PUSH.equals(name))
        .toList();
  }

  /**
   * Records the time from the original scheduled send time to the accepted send (NFR-P8). Tags are
   * the channel and the reminder kind only; no patient or contact data. Retries move {@code dueAt}
   * forward, so the latency is measured from {@code scheduledAt}, which is set once when the
   * reminder is created; a document written before that field existed falls back to {@code dueAt}.
   */
  private void recordSendLatency(Document claimed, Document delivery) {
    java.util.Date scheduled = scheduledAt(claimed);
    String kind = claimed.getString("kind");

    if (scheduled == null || kind == null) {
      return;
    }

    java.time.Duration latency = java.time.Duration.between(scheduled.toInstant(), clock.instant());

    latencyTimer(delivery.getString("channel"), kind)
        .record(latency.isNegative() ? java.time.Duration.ZERO : latency);
  }

  private Timer latencyTimer(String channel, String kind) {
    return Timer.builder(SEND_LATENCY_METRIC)
        .description("Time from the reminder's original scheduled time to the accepted send")
        .tags("channel", channel, "kind", kind)
        .publishPercentileHistogram()
        .serviceLevelObjectives(
            java.time.Duration.ofSeconds(30),
            java.time.Duration.ofMinutes(1),
            java.time.Duration.ofMinutes(5),
            java.time.Duration.ofMinutes(15))
        .minimumExpectedValue(java.time.Duration.ofSeconds(1))
        .maximumExpectedValue(java.time.Duration.ofHours(1))
        .register(metrics);
  }

  /** Counts a terminal failure; tags are the last channel tried and the kind only (no PII). */
  private void recordSendFailure(Document claimed, Document lastDelivery) {
    String kind = claimed.getString("kind");
    failedCounter(lastDelivery.getString("channel"), kind == null ? "unknown" : kind).increment();
  }

  private Counter failedCounter(String channel, String kind) {
    return metrics.counter(SEND_FAILED_METRIC, "channel", channel, "kind", kind);
  }

  private static java.util.Date scheduledAt(Document claimed) {
    if (claimed.get("scheduledAt") instanceof java.util.Date scheduled) {
      return scheduled;
    }
    return claimed.get("dueAt") instanceof java.util.Date due ? due : null;
  }
}
