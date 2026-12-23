package org.shp.notification.app;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Date;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import org.bson.Document;
import org.shp.notification.config.NotificationChannelSettings;
import org.shp.notification.config.NotificationProductionGuardConfig;
import org.shp.notification.domain.ReminderKind;
import org.shp.notification.infra.MongoReminderWorkQueue;
import org.shp.notification.infra.ReminderSlaMetrics;
import org.shp.notification.infra.SendRateLimiter;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Service;

/**
 * Handles one already-claimed reminder.
 *
 * <p>Contact information and message content are transient and are never stored in the reminder
 * document.
 *
 * <p>Delivery semantics: SMTP has no server-side idempotency key. If the mail server accepts a
 * message and this process dies before {@link MongoReminderWorkQueue#finishAttempt} completes,
 * claim recovery permits one automatic resend ({@code MAX_UNKNOWN_OUTCOMES = 2}). Delivery is
 * therefore <strong>at-least-once</strong>, never exactly-once.
 */
@Service
public class ReminderSender {

  private static final String PUSH = "push";
  private static final String EMAIL = "email";
  private static final String SMS = "sms";

  private static final Set<String> PERMANENT_ERRORS =
      Set.of("invalid-number", "invalid-recipient", "unregistered-token", "channel-disabled");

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
  private final ReminderSlaMetrics slaMetrics;
  private final SendRateLimiter rateLimiter;
  private final boolean allowSimulatedChannels;

  @Autowired
  public ReminderSender(
      MongoReminderWorkQueue queue,
      ObjectProvider<NotificationChannel> providers,
      MeterRegistry metrics,
      Clock clock,
      ReminderSlaMetrics slaMetrics,
      NotificationChannelSettings channelSettings,
      SendRateLimiter rateLimiter,
      Environment environment) {
    this(
        queue,
        filterEnabled(providers.orderedStream().toList(), channelSettings),
        metrics,
        clock,
        slaMetrics,
        rateLimiter,
        NotificationProductionGuardConfig.isLocalOrTestProfile(environment));
  }

  public ReminderSender(
      MongoReminderWorkQueue queue,
      List<NotificationChannel> channelAdapters,
      MeterRegistry metrics,
      Clock clock) {
    this(
        queue,
        channelAdapters,
        metrics,
        clock,
        new ReminderSlaMetrics(metrics),
        SendRateLimiter.unlimited(),
        true);
  }

  public ReminderSender(
      MongoReminderWorkQueue queue,
      List<NotificationChannel> channelAdapters,
      MeterRegistry metrics,
      Clock clock,
      ReminderSlaMetrics slaMetrics,
      SendRateLimiter rateLimiter,
      boolean allowSimulatedChannels) {

    this.queue = queue;
    this.metrics = metrics;
    this.clock = clock;
    this.slaMetrics = slaMetrics;
    this.rateLimiter = rateLimiter == null ? SendRateLimiter.unlimited() : rateLimiter;
    this.allowSimulatedChannels = allowSimulatedChannels;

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

  private static List<NotificationChannel> filterEnabled(
      List<NotificationChannel> all, NotificationChannelSettings settings) {
    if (settings == null) {
      return all;
    }
    return all.stream().filter(ch -> settings.isEnabled(ch.channelName())).toList();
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
   * @return true when the result was persisted by the current lock owner
   */
  public boolean sendClaimed(
      Document claimed,
      List<String> priority,
      Function<String, NotificationMessage> messageForChannel) {
    return sendClaimed(claimed, priority, messageForChannel, () -> true);
  }

  /**
   * Sends through priority-ordered channels, executing {@code preTransmitCheck} immediately before
   * contacting a provider so a just-cancelled appointment is not transmitted.
   */
  public boolean sendClaimed(
      Document claimed,
      List<String> priority,
      Function<String, NotificationMessage> messageForChannel,
      BooleanSupplier preTransmitCheck) {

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

      if (channel != null && channel.simulated() && !allowSimulatedChannels) {
        // Defense in depth: a fake adapter never counts as delivery outside local/test profiles.
        result = NotificationResult.definiteFailure("channel-disabled");
      } else {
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
            if (!rateLimiter.acquire()) {
              boolean wasInterrupted = Thread.interrupted();
              try {
                Instant now = clock.instant();
                if (queue.releaseClaimBeforeSend(claimed, now)
                    && queue.recordSlaOutcomeOnce(claimed.getString("_id"), "missed", now)
                    && slaMetrics != null) {
                  slaMetrics.recordSla(claimed.getString("kind"), "missed");
                }
              } finally {
                if (wasInterrupted) {
                  Thread.currentThread().interrupt();
                }
              }
              return false;
            }
            // Revalidate only after the permit wait, so a cancellation that arrives while this
            // worker is throttled is still seen before the message leaves.
            if (preTransmitCheck != null && !preTransmitCheck.getAsBoolean()) {
              return false;
            }
            // Persisted first: if this worker stops from here on, recovery knows the provider may
            // have accepted the message (at-least-once). A worker that lost its claim must not
            // send.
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
      }

      long latencyMs = Math.max(0, (System.nanoTime() - started) / 1_000_000);

      Instant attemptedAt = clock.instant();

      deliveries.add(
          new Document("attemptNo", attempt)
              .append("channel", channelName)
              .append("provider", channelName)
              .append("outcome", deliveryOutcome(result))
              .append("providerMessageId", result.providerMessageId())
              .append("errorCode", result.errorCode())
              .append("latencyMs", latencyMs)
              .append("attemptedAt", Date.from(attemptedAt)));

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
    Instant finishedAt = clock.instant();

    boolean persisted =
        unknownOutcome
            ? queue.finishUnknownAttempt(claimed, deliveries, finishedAt)
            : queue.finishAttempt(claimed, deliveries, finishedAt, sent, permanentFailure);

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

      String finalStatus = MongoReminderWorkQueue.recordedFinalStatus(claimed);
      boolean actuallyDeadLettered =
          finalStatus != null
              ? "dead-lettered".equals(finalStatus)
              : (!sent && (attempt == 5 || permanentFailure || unknownExhausted));
      if (actuallyDeadLettered) {
        metrics.counter("shp.notification.deadletter.total").increment();
        recordSendFailure(claimed, deliveries.get(deliveries.size() - 1));
      }

      if (sent) {
        metrics.counter("shp.notification.sent.total").increment();
        recordSendLatency(claimed, deliveries.get(deliveries.size() - 1), finishedAt);
      }

      String slaOutcome = MongoReminderWorkQueue.recordedSlaOutcome(claimed);
      if (("met".equals(slaOutcome) || "missed".equals(slaOutcome)) && slaMetrics != null) {
        slaMetrics.recordSla(claimed.getString("kind"), slaOutcome);
      }
    }

    return persisted;
  }

  private static String deliveryOutcome(NotificationResult result) {
    if (result.successful()) {
      return "accepted";
    }
    if (!result.outcomeUnknown()
        && result.errorCode() != null
        && PERMANENT_ERRORS.contains(result.errorCode())) {
      return "failed-permanent";
    }
    return "failed-transient";
  }

  /**
   * Records a temporary contact lookup failure as a retryable attempt without contacting any
   * delivery channel, scheduling a retry with normal backoff (Finding 7).
   */
  public boolean recordContactUnavailable(Document claimed, String channelName) {
    return recordTransientFailure(claimed, channelName, "contact-unavailable");
  }

  /**
   * Records a temporary dependency failure (e.g. clinical contact lookup or scheduling status
   * revalidation unavailable) as a retryable attempt without contacting any delivery channel,
   * scheduling a retry with normal backoff within expiry.
   */
  public boolean recordTransientFailure(Document claimed, String channelName, String errorCode) {
    int attempt = ((Number) claimed.get("attempts")).intValue();
    Instant now = clock.instant();
    Document delivery =
        new Document("attemptNo", attempt)
            .append("channel", channelName)
            .append("provider", channelName)
            .append("outcome", "failed-transient")
            .append("providerMessageId", null)
            .append("errorCode", errorCode)
            .append("latencyMs", 0L)
            .append("attemptedAt", Date.from(now));

    boolean persisted = queue.finishAttempt(claimed, List.of(delivery), now, false, false);
    if (persisted) {
      metrics
          .counter(
              "shp.notification.delivery.attempts",
              "channel",
              channelName,
              "outcome",
              "failed-transient")
          .increment();
      String finalStatus = MongoReminderWorkQueue.recordedFinalStatus(claimed);
      boolean actuallyDeadLettered =
          finalStatus != null ? "dead-lettered".equals(finalStatus) : (attempt == 5);
      if (actuallyDeadLettered) {
        metrics.counter("shp.notification.deadletter.total").increment();
        recordSendFailure(claimed, delivery);
      }
      String slaOutcome = MongoReminderWorkQueue.recordedSlaOutcome(claimed);
      if (("met".equals(slaOutcome) || "missed".equals(slaOutcome)) && slaMetrics != null) {
        slaMetrics.recordSla(claimed.getString("kind"), slaOutcome);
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
   * Records the time from the SLA baseline (quiet-hours baseline or original {@code scheduledAt})
   * to the accepted send (NFR-P8). Tags are the channel and the reminder kind only; no PII.
   */
  private void recordSendLatency(Document claimed, Document delivery, Instant finishedAt) {
    Instant baseline = MongoReminderWorkQueue.slaBaseline(claimed);
    String kind = claimed.getString("kind");

    if (baseline == null || kind == null) {
      return;
    }

    Duration latency = Duration.between(baseline, finishedAt);

    latencyTimer(delivery.getString("channel"), kind)
        .record(latency.isNegative() ? Duration.ZERO : latency);
  }

  private Timer latencyTimer(String channel, String kind) {
    return Timer.builder(SEND_LATENCY_METRIC)
        .description("Time from the reminder's original scheduled time to the accepted send")
        .tags("channel", channel, "kind", kind)
        .publishPercentileHistogram()
        .serviceLevelObjectives(
            Duration.ofSeconds(30),
            Duration.ofMinutes(1),
            Duration.ofMinutes(5),
            Duration.ofMinutes(15))
        .minimumExpectedValue(Duration.ofSeconds(1))
        .maximumExpectedValue(Duration.ofHours(1))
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
}
