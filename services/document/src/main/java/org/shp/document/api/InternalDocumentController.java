package org.shp.document.api;

import java.time.Duration;
import java.util.List;
import org.bson.Document;
import org.shp.document.app.DocumentActionService;
import org.shp.document.domain.BlobStore;
import org.shp.document.domain.SignedUrl;
import org.shp.web.errors.ShpException;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;

@org.springframework.stereotype.Component
public class InternalDocumentController {
  private final MongoTemplate mongo;
  private final BlobStore blobs;

  public InternalDocumentController(MongoTemplate mongo, BlobStore blobs) {
    this.mongo = mongo;
    this.blobs = blobs;
  }

  public record Item(String id, String title, String category, String uploadedAt) {}

  public record Listing(List<Item> items) {}

  public Listing list(String patient, int limit) {
    return list(patient, limit, false);
  }

  public Listing list(String patient, int limit, boolean releasedOnly) {
    if (patient.isBlank() || limit < 1 || limit > 1_000)
      throw new ShpException("validation-failed");
    Criteria criteria =
        Criteria.where("patientId")
            .is(patient)
            .and("processing.state")
            .is("available")
            .and("resource.status")
            .ne(DocumentActionService.ENTERED_IN_ERROR);
    if (releasedOnly) {
      criteria = criteria.and("releasedToPatient").is(true);
    }
    Query query =
        Query.query(criteria)
            .with(
                Sort.by(Sort.Direction.DESC, "search.date").and(Sort.by(Sort.Direction.ASC, "_id")))
            .limit(limit);
    return new Listing(
        mongo.find(query, Document.class, "document_references").stream()
            .map(d ->
                new Item(
                    d.getString("_id"),
                    d.get("resource", Document.class).getString("description"),
                    d.get("search", Document.class).getString("type"),
                    d.getDate("createdAt").toInstant().toString()))
            .toList());
  }

  public SignedUrl readUrl(String id) {
    Document doc = mongo.findById(id, Document.class, "document_references");
    if (doc == null) throw new ShpException("not-found");
    if (!"available".equals(doc.get("processing", Document.class).getString("state")))
      throw new ShpException("invalid-state-transition");
    Document blob = doc.get("blob", Document.class);
    String path = blob.getString("path");
    return blobs.downloadUrl(
        blob.getString("container"),
        path,
        path.substring(path.lastIndexOf('/') + 1),
        Duration.ofSeconds(60));
  }
}
