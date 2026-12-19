package org.shp.clinical.messaging;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.ClassPathResource;

/** Verifies clinical's RabbitMQ consumer binding subscribes only to its handled event types. */
class AppointmentRoutingKeyConfigTest {
  @Test
  void bindingRoutingKeyMatchesConsumedAppointmentEventsAndExcludesAuditStream() throws Exception {
    List<PropertySource<?>> sources =
        new YamlPropertySourceLoader()
            .load("application", new ClassPathResource("application.yml"));
    Object raw =
        sources
            .getFirst()
            .getProperty(
                "spring.cloud.stream.rabbit.bindings.appointmentEvents-in-0.consumer.binding-routing-key");
    assertThat(raw).isInstanceOf(String.class);
    List<String> keys = Arrays.asList(((String) raw).split(","));
    assertThat(keys)
        .containsExactlyInAnyOrderElementsOf(AppointmentConsumerConfig.types())
        .doesNotContain("shp.audit.recorded.v1");
  }
}
