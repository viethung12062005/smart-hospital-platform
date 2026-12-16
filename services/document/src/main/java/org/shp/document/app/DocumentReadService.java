package org.shp.document.app;

import java.util.List;
import java.util.Optional;
import org.bson.Document;
import org.shp.data.mongo.search.MongoSearchExecutor;
import org.shp.data.mongo.search.SearchCursor;
import org.shp.data.mongo.search.SearchPlan;
import org.shp.fhir.search.SearchQuery;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.stereotype.Service;

/** D3 and D4 (10 §3): read and search document metadata. */
@Service
public class DocumentReadService {
  /** States only the uploader may see (10 §D3); the Security Admin has no matrix rule. */
  private static final List<String> UPLOADER_ONLY_STATES =
      List.of("pending-upload", "quarantined");

  /** One page; {@code nextAfterId} is null on the last page. */
  public record Page(List<Document> items, String nextAfterId) {}

  private final MongoTemplate mongo;
  private final MongoSearchExecutor executor;

  public DocumentReadService(MongoTemplate mongo) {
    this.mongo = mongo;
    this.executor = new MongoSearchExecutor(mongo);
  }

  public Optional<Document> find(String id) {
    return Optional.ofNullable(mongo.findById(id, Document.class, UploadService.DOCUMENTS));
  }

  public static boolean visibleTo(Document stored, String subject) {
    return !UPLOADER_ONLY_STATES.contains(
            stored.get("processing", Document.class).getString("state"))
        || subject.equals(stored.getString("createdBy"));
  }

  /**
   * @param releasedOnly true for a Patient caller (AC-05.3): only released documents
   * @param subject the caller, who also sees their own documents that are not yet visible to others
   */
  public Page search(SearchQuery query, String afterId, boolean releasedOnly, String subject) {
    SearchPlan plan =
        executor.plan(query, afterId == null ? null : new SearchCursor(afterId));
    var compiled = plan.query();
    if (releasedOnly) {
      compiled.addCriteria(Criteria.where("releasedToPatient").is(true));
    }
    // $nor keeps a key of its own: the executor's $and already takes the key-less slot.
    compiled.addCriteria(
        Criteria.where("$nor")
            .is(
                List.of(
                    new Document("processing.state", new Document("$in", UPLOADER_ONLY_STATES))
                        .append("createdBy", new Document("$ne", subject)))));
    List<Document> found = mongo.find(compiled, Document.class, plan.collection());
    boolean more = found.size() > query.count();
    List<Document> items = List.copyOf(found.subList(0, more ? query.count() : found.size()));
    return new Page(items, more ? items.getLast().getString("_id") : null);
  }
}
