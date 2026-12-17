package org.shp.messaging;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.shp.events.CloudEvent;
import org.shp.events.CloudEvents;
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
}
