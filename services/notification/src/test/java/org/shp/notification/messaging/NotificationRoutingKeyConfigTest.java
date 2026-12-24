package org.shp.notification.messaging;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.shp.notification.app.ReminderService;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.ClassPathResource;

/** Verifies notification's RabbitMQ bindings subscribe only to their handled event types. */
class NotificationRoutingKeyConfigTest {
  @Test
  void bindingRoutingKeysMatchConsumedEventsAndExcludeHighVolumeAuditStream() throws Exception {
    List<PropertySource<?>> sources =
        new YamlPropertySourceLoader()
            .load("application", new ClassPathResource("application.yml"));
    PropertySource<?> props = sources.getFirst();

    Object rawReminders =
        props.getProperty(
            "spring.cloud.stream.rabbit.bindings.appointmentEvents-in-0.consumer.binding-routing-key");
    assertThat(rawReminders).isInstanceOf(String.class);
    List<String> reminderKeys = Arrays.asList(((String) rawReminders).split(","));
    assertThat(reminderKeys)
        .containsExactlyInAnyOrder(
            ReminderService.BOOKED_TYPE,
            ReminderService.CANCELLED_TYPE,
            ReminderService.RESCHEDULED_TYPE,
            ReminderService.DOCUMENT_RELEASED_TYPE,
            ReminderService.PATIENT_MERGED_TYPE,
            ReminderService.NO_SHOW_SCORED_TYPE)
        .doesNotContain("shp.audit.recorded.v1");

    Object rawAlerts =
        props.getProperty(
            "spring.cloud.stream.rabbit.bindings.breakGlassAlertEvents-in-0.consumer.binding-routing-key");
    assertThat(rawAlerts).isEqualTo("shp.audit.break-glass-alert.v1");
  }
}
