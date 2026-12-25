package org.shp.messaging;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.rabbitmq.client.BlockedListener;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.shp.events.CloudEvent;
import org.shp.events.CloudEvents;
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

class StreamEventPublisherTest {
  @Test
  void messageCarriesTypeHeaderAndCloudEventPayload() {
    CloudEvent evt =
        CloudEvents.create(
            "scheduling", "shp.scheduling.appointment-booked.v1", "Appointment/a1", Map.of());

    var msg = StreamEventPublisher.toMessage(evt);

    assertThat(msg.getHeaders().get(MessageHeaders.CONTENT_TYPE))
        .isEqualTo(StreamEventPublisher.CONTENT_TYPE);
    assertThat(msg.getHeaders().get(StreamEventPublisher.TYPE_HEADER)).isEqualTo(evt.type());
    assertThat(CloudEvents.parse(new String(msg.getPayload(), StandardCharsets.UTF_8)).id())
        .isEqualTo(evt.id());
  }

  @Test
  void publishBatchSendsAllThenReportsEachConfirmSeparately() {
    var bridge = mock(StreamBridge.class);
    var factory = mock(ConnectionFactory.class);
    when(factory.isPublisherConfirms()).thenReturn(true);
    var sent = new CopyOnWriteArrayList<Message<byte[]>>();
    when(bridge.send(eq(StreamEventPublisher.BINDING), any(Object.class)))
        .thenAnswer(call -> {
          Message<byte[]> message = call.getArgument(1);
          sent.add(message);
          return true;
        });
    var events = new ArrayList<StoredEvent>();
    for (String id : List.of("ack", "nack", "silent")) {
      events.add(new StoredEvent(id, "shp.a.b.v1", "A/" + id, "{\"id\": \"" + id + "\"}"));
    }
    var publisher = new StreamEventPublisher(bridge, factory);
    var confirmer =
        Thread.ofVirtual()
            .start(() -> {
              await().until(() -> sent.size() == 3);
              confirm(sent.get(0), true);
              confirm(sent.get(1), false);
            });

    var results = publisher.publishBatch(events);

    assertThat(results).hasSize(3);
    assertThat(results.get(0)).isNull();
    assertThat(results.get(1))
        .isInstanceOf(EventRejectedException.class)
        .hasMessageContaining("nacked");
    assertThat(results.get(2))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("did not confirm");
    assertThat(sent.get(0).getPayload())
        .isEqualTo(events.get(0).json().getBytes(StandardCharsets.UTF_8));
    assertThat(confirmer.isAlive()).isFalse();
  }

  @Test
  void aFailedSendDoesNotStopTheOthersButADeadBusIsNotTriedForEveryEvent() {
    var bridge = mock(StreamBridge.class);
    var factory = mock(ConnectionFactory.class);
    when(factory.isPublisherConfirms()).thenReturn(true);
    var calls = new AtomicInteger();
    when(bridge.send(eq(StreamEventPublisher.BINDING), any(Object.class)))
        .thenAnswer(call -> {
          if (calls.incrementAndGet() != 1) {
            throw new IllegalStateException("channel closed");
          }
          confirm(call.getArgument(1), true);
          return true;
        });
    var events =
        IntStream.range(0, 10)
            .mapToObj(i -> new StoredEvent("e" + i, "shp.a.b.v1", "A/" + i, "{}"))
            .toList();

    var results = new StreamEventPublisher(bridge, factory).publishBatch(events);

    assertThat(results).hasSize(4);
    assertThat(results.get(0)).isNull();
    assertThat(results.subList(1, 4)).allMatch(e -> e.getMessage().contains("channel closed"));

    calls.set(0);
    doAnswer(
            call -> {
              if (calls.incrementAndGet() == 2) {
                return false;
              }
              confirm(call.getArgument(1), true);
              return true;
            })
        .when(bridge)
        .send(eq(StreamEventPublisher.BINDING), any(Object.class));
    var second = new StreamEventPublisher(bridge, factory).publishBatch(events);
    assertThat(second).hasSize(10);
    assertThat(second.get(1)).hasMessageContaining("did not accept");
    assertThat(second.stream().filter(e -> e == null)).hasSize(9);
  }

  @Test
  void withoutPublisherConfirmsNothingIsSentOrReportedAsSent() {
    var bridge = mock(StreamBridge.class);
    var event = new StoredEvent("e", "shp.a.b.v1", "A/1", "{}");

    for (var publisher :
        List.of(
            new StreamEventPublisher(bridge),
            new StreamEventPublisher(bridge, mock(ConnectionFactory.class)))) {
      var results = publisher.publishBatch(List.of(event));
      assertThat(results).hasSize(1);
      assertThat(results.get(0)).hasMessageContaining("publisher-confirm-type");
    }
    verifyNoInteractions(bridge);
  }

  @Test
  void interruptedWhileAwaitingConfirmKeepsEarlierAckAndRestoresInterruptFlag() throws Exception {
    var bridge = mock(StreamBridge.class);
    var factory = mock(ConnectionFactory.class);
    when(factory.isPublisherConfirms()).thenReturn(true);
    var sent = new CopyOnWriteArrayList<Message<byte[]>>();
    when(bridge.send(eq(StreamEventPublisher.BINDING), any(Object.class)))
        .thenAnswer(call -> {
          Message<byte[]> message = call.getArgument(1);
          sent.add(message);
          if (sent.size() == 1) {
            confirm(message, true);
          }
          return true;
        });
    var events =
        List.of(
            new StoredEvent("e1", "shp.a.b.v1", "A/1", "{}"),
            new StoredEvent("e2", "shp.a.b.v1", "A/2", "{}"));
    var publisher = new StreamEventPublisher(bridge, factory);
    Thread caller = Thread.currentThread();
    var interrupter =
        Thread.ofVirtual()
            .start(() -> {
              await().until(() -> sent.size() == 2);
              caller.interrupt();
            });
    try {
      var results = publisher.publishBatch(events);
      assertThat(Thread.interrupted()).isTrue();
      assertThat(results).hasSize(2);
      assertThat(results.get(0)).isNull();
      assertThat(results.get(1)).hasMessageContaining("Interrupted");
    } finally {
      Thread.interrupted(); // clear in case the test failed before checking
      interrupter.join();
    }
  }

  @Test
  void refusesToSendWhileBrokerConnectionIsBlockedAndResumesWhenUnblocked() throws Exception {
    var bridge = mock(StreamBridge.class);
    var factory = mock(ConnectionFactory.class);
    var connection = mock(Connection.class);
    when(factory.isPublisherConfirms()).thenReturn(true);
    when(bridge.send(eq(StreamEventPublisher.BINDING), any(Object.class)))
        .thenAnswer(call -> {
          confirm(call.getArgument(1), true);
          return true;
        });

    var connListenerCaptor = ArgumentCaptor.forClass(ConnectionListener.class);
    var publisher = new StreamEventPublisher(bridge, factory);
    org.mockito.Mockito.verify(factory).addConnectionListener(connListenerCaptor.capture());

    var blockedListenerCaptor = ArgumentCaptor.forClass(BlockedListener.class);
    connListenerCaptor.getValue().onCreate(connection);
    org.mockito.Mockito.verify(connection).addBlockedListener(blockedListenerCaptor.capture());

    var event = new StoredEvent("e1", "shp.a.b.v1", "A/1", "{}");
    blockedListenerCaptor.getValue().handleBlocked("low on memory");

    var blockedResults = publisher.publishBatch(List.of(event));
    assertThat(blockedResults).hasSize(1);
    assertThat(blockedResults.get(0))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("blocked")
        .hasMessageContaining("low on memory");
    verifyNoInteractions(bridge);

    blockedListenerCaptor.getValue().handleUnblocked();
    var resumedResults = publisher.publishBatch(List.of(event));
    assertThat(resumedResults).containsExactly((RuntimeException) null);
  }

  private static void confirm(Message<byte[]> message, boolean ack) {
    var correlation =
        (CorrelationData) message.getHeaders().get(AmqpHeaders.PUBLISH_CONFIRM_CORRELATION);
    correlation.getFuture().complete(new CorrelationData.Confirm(ack, ack ? null : "full"));
  }
}
