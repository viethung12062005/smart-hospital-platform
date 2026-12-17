package org.shp.document.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Map;
import org.bson.Document;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.shp.fhir.search.SearchParser;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Query;

/** The filter D4 sends to MongoDB, and who sees a document that is not yet visible. */
class DocumentReadServiceTest {
  private static final String PATIENT = "0192f8a4-6c1e-7b2a-9f00-1a2b3c4d5e01";

  private final MongoTemplate mongo = mock(MongoTemplate.class);

  private Query searched(Map<String, List<String>> params, boolean releasedOnly, String afterId) {
    var captor = ArgumentCaptor.forClass(Query.class);
    when(mongo.find(any(Query.class), eq(Document.class), eq("document_references")))
        .thenReturn(List.of());
    new DocumentReadService(mongo)
        .search(
            SearchParser.standard().parse("DocumentReference", params),
            afterId,
            releasedOnly,
            "caller");
    verify(mongo).find(captor.capture(), eq(Document.class), eq("document_references"));
    return captor.getValue();
  }

  @Test
  void aPatientSearchAsksForReleasedDocumentsOnly() {
    Document filter = searched(Map.of("patient", List.of(PATIENT)), true, null).getQueryObject();
    assertThat(filter).containsEntry("releasedToPatient", true).containsKey("$nor");
  }

  @Test
  void aStaffSearchWithSeveralCriteriaStillHidesOtherUsersUnfinishedUploads() {
    Document filter =
        searched(
                Map.of("patient", List.of(PATIENT), "type", List.of("11502-2")),
                false,
                "0192f8a4-0000-7000-8000-000000000000")
            .getQueryObject();
    assertThat(filter).containsKeys("$and", "$nor").doesNotContainKey("releasedToPatient");
  }

  @Test
  void onlyTheUploaderSeesAPendingOrQuarantinedDocument() {
    for (String state : new String[] {"pending-upload", "quarantined"}) {
      Document stored =
          new Document("processing", new Document("state", state)).append("createdBy", "u1");
      assertThat(DocumentReadService.visibleTo(stored, "u1")).isTrue();
      assertThat(DocumentReadService.visibleTo(stored, "u2")).isFalse();
    }
    Document available =
        new Document("processing", new Document("state", "available")).append("createdBy", "u1");
    assertThat(DocumentReadService.visibleTo(available, "u2")).isTrue();
  }
}
