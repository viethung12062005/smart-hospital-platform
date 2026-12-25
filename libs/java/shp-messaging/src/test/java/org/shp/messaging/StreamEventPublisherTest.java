package org.shp.messaging;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.shp.events.CloudEvent;
import org.shp.events.CloudEvents;
import org.shp.events.StoredEvent;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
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
    var sent = new ArrayList<Message<byte[]>>();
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
    assertThat(results.get(1)).hasMessageContaining("nacked");
    assertThat(results.get(2)).hasMessageContaining("did not confirm");
    assertThat(sent.get(0).getPayload())
        .isEqualTo(events.get(0).json().getBytes(StandardCharsets.UTF_8));
    assertThat(confirmer.isAlive()).isFalse();
  }

  private static void confirm(Message<byte[]> message, boolean ack) {
    var correlation =
        (CorrelationData) message.getHeaders().get(AmqpHeaders.PUBLISH_CONFIRM_CORRELATION);
    correlation.getFuture().complete(new CorrelationData.Confirm(ack, ack ? null : "full"));
  }
}
