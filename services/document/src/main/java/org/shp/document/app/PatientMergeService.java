package org.shp.document.app;

import java.time.Clock;
import java.util.Date;
import java.util.UUID;
import org.shp.events.CloudEvent;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.stereotype.Service;

/** Reassigns document records inside the inbox transaction. */
@Service
public class PatientMergeService {
  private final MongoTemplate mongo;
  private final Clock clock;

  public PatientMergeService(MongoTemplate mongo, Clock clock) {
    this.mongo = mongo;
    this.clock = clock;
  }

  public void onPatientMerged(CloudEvent event) {
    String source = UUID.fromString(event.data().get("sourcePatientId").asString()).toString();
    String target = UUID.fromString(event.data().get("targetPatientId").asString()).toString();
    if (source.equals(target)) return;
    Query query = Query.query(Criteria.where("patientId").is(source));
    mongo.updateMulti(
        query,
        new Update()
            .set("patientId", target)
            .set("resource.subject.reference", "Patient/" + target)
            .inc("versionId", 1)
            .set("lastUpdated", Date.from(clock.instant())),
        "document_references");
    mongo.updateMulti(query, new Update().set("patientId", target), "upload_sessions");
  }
}
