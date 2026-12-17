package org.shp.document.api;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.util.Date;
import java.util.Map;
import java.util.function.Consumer;
import org.bson.Document;
import org.junit.jupiter.api.Test;
import org.shp.events.CloudEvents;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Import;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.messaging.Message;
import org.springframework.messaging.support.MessageBuilder;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mongodb.MongoDBContainer;
import org.testcontainers.utility.DockerImageName;

@SpringBootTest(
    properties = {"shp.auth.authority=https://idp.test/realms/shp", "shp.auth.audience=shp-api"})
@Import(DocumentUploadApiTest.Fakes.class)
@Testcontainers
class PatientMergedConsumerTest {
  @Container @ServiceConnection
  static final MongoDBContainer DB =
      new MongoDBContainer(DockerImageName.parse("mongo:8"))
          .withEnv("GLIBC_TUNABLES", "glibc.pthread.rseq=1")
          .withReplicaSet();

  @Autowired MongoTemplate mongo;

  @Autowired
  @Qualifier("clinicalEvents")
  Consumer<Message<byte[]>> consumer;

  @Test
  void reassignsAndDeduplicates() {
    String source = "0192f8a4-6c1e-7b2a-9f00-1a2b3c4d5e02";
    String target = "0192f8a4-6c1e-7b2a-9f00-1a2b3c4d5e07";
    mongo.insert(
        new Document("_id", "doc")
            .append("patientId", source)
            .append("versionId", 1L)
            .append("lastUpdated", new Date(0))
            .append(
                "resource",
                new Document("subject", new Document("reference", "Patient/" + source))),
        "document_references");
    mongo.insert(new Document("_id", "session").append("patientId", source), "upload_sessions");
    var event =
        CloudEvents.create(
            "clinical",
            "shp.clinical.patient-merged.v1",
            "Patient/" + source,
            Map.of(
                "sourcePatientId",
                source,
                "targetPatientId",
                target,
                "mergedAt",
                "2026-11-20T02:15:00Z"));
    // DOC-12: the consumed event is a valid E7 under contracts/events/.
    assertThat(org.shp.events.EventSchemas.validate(event)).isEmpty();
    var message =
        MessageBuilder.withPayload(CloudEvents.toJson(event).getBytes(StandardCharsets.UTF_8))
            .build();
    consumer.accept(message);
    var doc = mongo.findById("doc", Document.class, "document_references");
    assertThat(doc.getString("patientId")).isEqualTo(target);
    assertThat(
            doc.get("resource", Document.class)
                .get("subject", Document.class)
                .getString("reference"))
        .isEqualTo("Patient/" + target);
    assertThat(doc.get("versionId", Number.class).longValue()).isEqualTo(2);
    assertThat(doc.getDate("lastUpdated")).isAfter(new Date(0));
    assertThat(mongo.findById("session", Document.class, "upload_sessions").getString("patientId"))
        .isEqualTo(target);
    consumer.accept(message);
    assertThat(
            mongo
                .findById("doc", Document.class, "document_references")
                .get("versionId", Number.class)
                .longValue())
        .isEqualTo(2);
  }
}
