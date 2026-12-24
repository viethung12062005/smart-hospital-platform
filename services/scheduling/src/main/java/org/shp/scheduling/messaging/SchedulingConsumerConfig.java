package org.shp.scheduling.messaging;

import io.opentelemetry.api.OpenTelemetry;
import java.util.Set;
import java.util.function.Consumer;
import org.shp.data.postgres.PostgresInbox;
import org.shp.events.CloudEvent;
import org.shp.messaging.EventConsumers;
import org.shp.scheduling.app.AppointmentFulfillmentService;
import org.shp.scheduling.app.PatientMergeService;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.messaging.Message;

/**
 * Scheduling inbound event consumer (13 §1.1, §2): the one consumer of the {@code scheduling}
 * group. It consumes clinical {@code shp.clinical.patient-merged.v1} (E7) and {@code
 * shp.clinical.encounter-finished.v1} (E6) idempotently via {@link PostgresInbox}, dispatching by
 * event type. Binding {@code clinicalEvents-in-0}, group {@code scheduling}. There must be exactly
 * one consumer bean: a second one on the same destination and group would share the RabbitMQ queue
 * and could receive, and silently drop, a message of the other type.
 */
@Configuration
class SchedulingConsumerConfig {

  @Bean
  Consumer<Message<byte[]>> clinicalEvents(
      OpenTelemetry telemetry,
      PostgresInbox inbox,
      PatientMergeService patientMerge,
      AppointmentFulfillmentService fulfillment) {
    return EventConsumers.idempotent(
        telemetry,
        PatientMergeService.CONSUMER,
        Set.of(
            PatientMergeService.PATIENT_MERGED_TYPE, AppointmentFulfillmentService.FINISHED_TYPE),
        inbox::handleOnce,
        event -> dispatch(event, patientMerge, fulfillment));
  }

  /** Route an accepted event to its handler by type; the allowed set above is the only filter. */
  private static void dispatch(
      CloudEvent event,
      PatientMergeService patientMerge,
      AppointmentFulfillmentService fulfillment) {
    if (PatientMergeService.PATIENT_MERGED_TYPE.equals(event.type())) {
      patientMerge.onPatientMerged(event);
    } else if (AppointmentFulfillmentService.FINISHED_TYPE.equals(event.type())) {
      fulfillment.onEncounterFinished(event);
    } else {
      throw new IllegalStateException("No scheduling handler for event type " + event.type());
    }
  }
}
