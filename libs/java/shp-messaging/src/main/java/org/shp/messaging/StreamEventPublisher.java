package org.shp.messaging;

import com.rabbitmq.client.BlockedListener;
import com.rabbitmq.client.ShutdownSignalException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.jspecify.annotations.Nullable;
import org.shp.events.CloudEvent;
import org.shp.events.CloudEvents;
import org.shp.events.EventPublisher;
import org.shp.events.EventRejectedException;
import org.shp.events.StoredEvent;
import org.springframework.amqp.rabbit.connection.Connection;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.amqp.rabbit.connection.ConnectionListener;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.support.AmqpHeaders;
import org.springframework.cloud.stream.function.StreamBridge;
import org.springframework.messaging.Message;
import org.springframework.messaging.MessageHeaders;
import org.springframework.messaging.support.MessageBuilder;

/**
 * Publish CloudEvents to the {@code shp-events} topic via Spring Cloud Stream (13-events §1.1). The
 * {@code type} header is used as the RabbitMQ routing key. When RabbitMQ publisher confirms are
 * enabled, each publish awaits the broker's correlated ack before returning so the outbox relay
 * never marks an unconfirmed row sent.
 */
public final class StreamEventPublisher implements EventPublisher {
  /** Publishing binding; destination set in {@code META-INF/shp/messaging.properties}. */
  public static final String BINDING = "shp-events-out-0";

  public static final String TYPE_HEADER = "type";

  /**
   * The body is still a full (structured) CloudEvent but declares {@code application/json}: with
   * {@code application/cloudevents+json}, Spring Cloud Function unwraps the envelope into headers
   * automatically.
   */
  static final String CONTENT_TYPE = "application/json";

  private static final long CONFIRM_TIMEOUT_NANOS = TimeUnit.SECONDS.toNanos(10);

  private static final long SEND_BUDGET_NANOS = TimeUnit.SECONDS.toNanos(10);
  private static final int MAX_SEND_FAILURES = 3;

  private final StreamBridge bridge;
  private final @Nullable ConnectionFactory connectionFactory;
  private volatile @Nullable String blockedReason;

  public StreamEventPublisher(StreamBridge bridge) {
    this(bridge, null);
  }

  public StreamEventPublisher(StreamBridge bridge, @Nullable ConnectionFactory connectionFactory) {
    this.bridge = bridge;
    this.connectionFactory = connectionFactory;
    if (connectionFactory != null) {
      ConnectionFactory publisherFactory = connectionFactory.getPublisherConnectionFactory();
      registerBlockedListener(publisherFactory != null ? publisherFactory : connectionFactory);
    }
  }

  private void registerBlockedListener(ConnectionFactory factory) {
    BlockedListener blockedListener =
        new BlockedListener() {
          @Override
          public void handleBlocked(String reason) {
            blockedReason = (reason != null && !reason.isBlank()) ? reason : "broker alarm";
          }

          @Override
          public void handleUnblocked() {
            blockedReason = null;
          }
        };
    factory.addConnectionListener(
        new ConnectionListener() {
          @Override
          public void onCreate(Connection connection) {
            blockedReason = null;
            connection.addBlockedListener(blockedListener);
          }

          @Override
          public void onClose(Connection connection) {
            blockedReason = null;
          }

          @Override
          public void onShutDown(ShutdownSignalException signal) {
            blockedReason = null;
          }
        });
  }

  @Override
  public void publish(CloudEvent event) {
    String blocked = blockedReason;
    if (blocked != null) {
      throw new IllegalStateException("Broker connection is blocked: " + blocked);
    }
    CorrelationData correlation = correlation(event.id());
    send(event.id(), toMessage(event, correlation));
    if (correlation != null) {
      awaitConfirm(event.id(), correlation, System.nanoTime() + CONFIRM_TIMEOUT_NANOS);
    }
  }

  /**
   * Sends every event first, then waits for each confirm under one shared deadline. Without
   * correlated publisher confirms nothing is sent: a row must not be marked as published just
   * because the channel took it. While the RabbitMQ connection is known to be blocked (memory or
   * disk alarm), nothing is sent so the relay backs off instead of blocking inside {@code
   * bridge.send}. A send that fails does not stop the others; after {@value #MAX_SEND_FAILURES}
   * failures in a row the bus is taken as down and the rest is not attempted.
   */
  @Override
  public List<@Nullable RuntimeException> publishBatch(List<StoredEvent> events) {
    if (events.isEmpty()) {
      return List.of();
    }
    if (!publisherConfirmsEnabled()) {
      return List.of(
          new IllegalStateException(
              "Outbox batch needs RabbitMQ with spring.rabbitmq.publisher-confirm-type=correlated"));
    }
    String blocked = blockedReason;
    if (blocked != null) {
      return List.of(new IllegalStateException("Broker connection is blocked: " + blocked));
    }
    long sendDeadline = System.nanoTime() + SEND_BUDGET_NANOS;
    var correlations = new ArrayList<CorrelationData>(events.size());
    var sendFailures = new ArrayList<@Nullable RuntimeException>(events.size());
    int failedInRow = 0;
    for (StoredEvent event : events) {
      if (failedInRow == MAX_SEND_FAILURES
          || System.nanoTime() > sendDeadline
          || blockedReason != null) {
        break;
      }
      var correlation = new CorrelationData(event.id());
      correlations.add(correlation);
      try {
        byte[] body = event.json().getBytes(StandardCharsets.UTF_8);
        send(event.id(), toMessage(body, event.type(), correlation));
        sendFailures.add(null);
        failedInRow = 0;
      } catch (RuntimeException e) {
        sendFailures.add(e);
        failedInRow++;
      }
    }
    long deadline = System.nanoTime() + CONFIRM_TIMEOUT_NANOS;
    var results = new ArrayList<@Nullable RuntimeException>(correlations.size());
    for (int i = 0; i < correlations.size(); i++) {
      RuntimeException failure = sendFailures.get(i);
      if (failure == null) {
        try {
          awaitConfirm(events.get(i).id(), correlations.get(i), deadline);
          requireRouted(events.get(i).id(), correlations.get(i));
        } catch (RuntimeException e) {
          failure = e;
        }
      }
      results.add(failure);
    }
    return results;
  }

  private @Nullable CorrelationData correlation(String eventId) {
    return publisherConfirmsEnabled() ? new CorrelationData(eventId) : null;
  }

  private void send(String eventId, Message<byte[]> message) {
    if (!bridge.send(BINDING, message)) {
      throw new IllegalStateException("Bus did not accept event " + eventId);
    }
  }

  private boolean publisherConfirmsEnabled() {
    return connectionFactory != null && connectionFactory.isPublisherConfirms();
  }

  /**
   * A mandatory message that no queue takes is returned AND acked. Only the batch path (the
   * PostgreSQL relay) keeps it waiting: {@code publish} is also used for types that no service
   * consumes yet, which must not block their outbox.
   */
  private static void requireRouted(String eventId, CorrelationData correlation) {
    var returned = correlation.getReturned();
    if (returned != null) {
      throw new EventRejectedException(
          "Broker returned event " + eventId + ": " + returned.getReplyText());
    }
  }

  private static void awaitConfirm(String eventId, CorrelationData correlation, long deadline) {
    CorrelationData.Confirm confirm;
    try {
      confirm =
          correlation
              .getFuture()
              .get(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("Interrupted awaiting broker confirm for " + eventId, e);
    } catch (ExecutionException | TimeoutException e) {
      throw new IllegalStateException("Broker did not confirm event " + eventId, e);
    }
    if (confirm == null) {
      throw new IllegalStateException("Broker did not confirm event " + eventId + ": no confirm");
    }
    if (!confirm.ack()) {
      String reason = confirm.reason();
      throw new EventRejectedException(
          "Broker nacked event " + eventId + (reason != null ? ": " + reason : ""));
    }
  }

  static Message<byte[]> toMessage(CloudEvent event) {
    return toMessage(event, null);
  }

  static Message<byte[]> toMessage(CloudEvent event, @Nullable CorrelationData correlation) {
    return toMessage(
        CloudEvents.toJson(event).getBytes(StandardCharsets.UTF_8), event.type(), correlation);
  }

  private static Message<byte[]> toMessage(
      byte[] body, String type, @Nullable CorrelationData correlation) {
    MessageBuilder<byte[]> builder =
        MessageBuilder.withPayload(body)
            .setHeader(MessageHeaders.CONTENT_TYPE, CONTENT_TYPE)
            .setHeader(TYPE_HEADER, type);
    if (correlation != null) {
      builder.setHeader(AmqpHeaders.PUBLISH_CONFIRM_CORRELATION, correlation);
    }
    return builder.build();
  }
}
