package org.shp.document.messaging;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.ClassPathResource;

/** Verifies document's RabbitMQ consumer binding subscribes only to E7 patient-merged events. */
class DocumentRoutingKeyConfigTest {
  @Test
  void bindingRoutingKeyMatchesConsumedClinicalEventsAndExcludesAuditStream() throws Exception {
    List<PropertySource<?>> sources =
        new YamlPropertySourceLoader()
            .load("application", new ClassPathResource("application.yml"));
    Object raw =
        sources
            .getFirst()
            .getProperty(
                "spring.cloud.stream.rabbit.bindings.clinicalEvents-in-0.consumer.binding-routing-key");
    assertThat(raw).isInstanceOf(String.class);
    List<String> keys = Arrays.asList(((String) raw).split(","));
    assertThat(keys)
        .containsExactly("shp.clinical.patient-merged.v1")
        .doesNotContain("shp.audit.recorded.v1");
  }
}
