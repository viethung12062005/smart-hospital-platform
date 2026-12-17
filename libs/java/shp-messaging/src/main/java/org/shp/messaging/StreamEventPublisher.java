package org.shp.messaging;

import com.azure.spring.messaging.servicebus.support.ServiceBusMessageHeaders;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.jspecify.annotations.Nullable;
import org.shp.events.CloudEvent;
import org.shp.events.CloudEvents;
import org.shp.events.EventPublisher;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.support.AmqpHeaders;
import org.springframework.cloud.stream.function.StreamBridge;
import org.springframework.messaging.Message;
import org.springframework.messaging.MessageHeaders;
import org.springframework.messaging.support.MessageBuilder;

/**
 * Publish CloudEvents to the {@code shp-events} topic via Spring Cloud Stream (13-events §1.1). The
 * {@code type} header is used for the subscription filter (Service Bus) and routing key (RabbitMQ);
 * Service Bus uses {@code id} as MessageId (deduplication) and {@code subject} as SessionId
 * (ordering). When RabbitMQ publisher confirms are enabled, each publish awaits the broker's
 * correlated ack before returning so the outbox relay never marks an unconfirmed row sent.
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

  private static final long CONFIRM_TIMEOUT_SECONDS = 10L;

  private final StreamBridge bridge;
  private final @Nullable ConnectionFactory connectionFactory;

  public StreamEventPublisher(StreamBridge bridge) {
    this(bridge, null);
  }

  public StreamEventPublisher(StreamBridge bridge, @Nullable ConnectionFactory connectionFactory) {
    this.bridge = bridge;
    this.connectionFactory = connectionFactory;
  }

  @Override
  public void publish(CloudEvent event) {
    CorrelationData correlation =
        publisherConfirmsEnabled() ? new CorrelationData(event.id()) : null;
    if (!bridge.send(BINDING, toMessage(event, correlation))) {
      throw new IllegalStateException("Bus did not accept event " + event.id());
    }
    if (correlation != null) {
      awaitConfirm(event, correlation);
    }
  }

  private boolean publisherConfirmsEnabled() {
    return connectionFactory != null && connectionFactory.isPublisherConfirms();
  }

  private static void awaitConfirm(CloudEvent event, CorrelationData correlation) {
    CorrelationData.Confirm confirm;
    try {
      confirm = correlation.getFuture().get(CONFIRM_TIMEOUT_SECONDS, TimeUnit.SECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("Interrupted awaiting broker confirm for " + event.id(), e);
    } catch (ExecutionException | TimeoutException e) {
      throw new IllegalStateException("Broker did not confirm event " + event.id(), e);
    }
    if (confirm == null || !confirm.ack()) {
      String reason = confirm != null ? confirm.reason() : "no confirm";
      throw new IllegalStateException(
          "Broker nacked event " + event.id() + (reason != null ? ": " + reason : ""));
    }
  }

  static Message<byte[]> toMessage(CloudEvent event) {
    return toMessage(event, null);
  }

  static Message<byte[]> toMessage(CloudEvent event, @Nullable CorrelationData correlation) {
    String session = event.subject() != null ? event.subject() : event.id();
    MessageBuilder<byte[]> builder =
        MessageBuilder.withPayload(CloudEvents.toJson(event).getBytes(StandardCharsets.UTF_8))
            .setHeader(MessageHeaders.CONTENT_TYPE, CONTENT_TYPE)
            .setHeader(TYPE_HEADER, event.type())
            .setHeader(ServiceBusMessageHeaders.MESSAGE_ID, event.id())
            .setHeader(ServiceBusMessageHeaders.SESSION_ID, session);
    if (correlation != null) {
      builder.setHeader(AmqpHeaders.PUBLISH_CONFIRM_CORRELATION, correlation);
    }
    return builder.build();
  }
}
