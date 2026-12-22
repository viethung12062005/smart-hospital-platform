package org.shp.scheduling.messaging;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.shp.scheduling.app.AppointmentFulfillmentService;
import org.shp.scheduling.app.PatientMergeService;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.ClassPathResource;

/** Verifies scheduling's RabbitMQ consumer binding subscribes only to E6 and E7 clinical events. */
class SchedulingRoutingKeyConfigTest {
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
        .containsExactlyInAnyOrder(
            PatientMergeService.PATIENT_MERGED_TYPE, AppointmentFulfillmentService.FINISHED_TYPE)
        .doesNotContain("shp.audit.recorded.v1");
  }
}
