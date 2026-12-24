package org.shp.clinical.infra;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Date;
import java.util.List;
import java.util.UUID;
import org.bson.Document;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.shp.clinical.ClinicalApiTestBase;
import org.springframework.data.mongodb.core.index.IndexInfo;

/**
 * CLN-28 (US-032, NFR-P3): a started service has the 03 §2.2 indexes, and the four timeline queries
 * read only the patient's documents instead of scanning the collection. Fake data only.
 */
class ClinicalResourceIndexesTest extends ClinicalApiTestBase {

  @Test
  void theServiceCreatesTheIndexesOfTheContractAndRepeatingItIsHarmless() {
    ClinicalResourceIndexes.ensure(mongo);
    assertThat(names("observations"))
        .contains("ix_observations_patient_category_effective", "ix_observations_encounter_id");
    assertThat(names("conditions"))
        .contains("patientId_1_search.recordedDate_-1", "search.encounterId_1");
    assertThat(names("allergy_intolerances")).contains("patientId_1");
  }

  @ParameterizedTest
  @CsvSource({
    "encounters, search.periodStart",
    "observations, search.effective",
    "conditions, search.recordedDate",
    "allergy_intolerances, search.recordedDate"
  })
  void aTimelineQueryExaminesOnlyThePatientsDocuments(String collection, String timeField) {
    String patient = "ix-" + UUID.randomUUID();
    for (int i = 0; i < 200; i++) {
      String owner = i < 5 ? patient : "ix-other-" + UUID.randomUUID();
      String field = timeField.substring("search.".length());
      mongo
          .getCollection(collection)
          .insertOne(
              new Document("_id", UUID.randomUUID().toString())
                  .append("patientId", owner)
                  .append("deleted", false)
                  .append("resource", new Document())
                  .append(
                      "search",
                      new Document(field, new Date(1_790_000_000_000L + i))
                          // unique in encounters
                          .append("appointmentId", UUID.randomUUID().toString())));
    }
    Document plan =
        mongo
            .getCollection(collection)
            .find(
                new Document("patientId", patient)
                    .append("deleted", new Document("$ne", true))
                    .append(timeField, new Document("$ne", null)))
            .sort(new Document(timeField, -1).append("_id", 1))
            .limit(21)
            .explain(com.mongodb.ExplainVerbosity.EXECUTION_STATS);

    assertThat(plan.get("queryPlanner", Document.class).toJson())
        .contains("IXSCAN")
        .doesNotContain("COLLSCAN");
    Document stats = plan.get("executionStats", Document.class);
    assertThat(stats.getInteger("nReturned")).isEqualTo(5);
    assertThat(stats.getInteger("totalDocsExamined")).isEqualTo(5);
  }

  private List<String> names(String collection) {
    return mongo.indexOps(collection).getIndexInfo().stream().map(IndexInfo::getName).toList();
  }
}
