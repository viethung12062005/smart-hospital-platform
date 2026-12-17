package org.shp.document.messaging;

import java.util.Set;
import java.util.function.Consumer;
import org.shp.data.mongo.MongoInbox;
import org.shp.document.app.PatientMergeService;
import org.shp.messaging.EventConsumers;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.messaging.Message;

@Configuration
class DocumentConsumerConfig {
  @Bean
  Consumer<Message<byte[]>> clinicalEvents(MongoInbox inbox, PatientMergeService patientMerge) {
    return EventConsumers.idempotent(
        "document",
        Set.of("shp.clinical.patient-merged.v1"),
        inbox::handleOnce,
        patientMerge::onPatientMerged);
  }
}
