package org.shp.document.app;

import java.util.List;
import org.bson.Document;
import org.shp.document.domain.MalwareScanner;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** DOC-13: polls documents waiting in {@code scanning} and applies the scan verdict. */
@Component
@ConditionalOnProperty(name = "shp.jobs.enabled", havingValue = "true", matchIfMissing = true)
public class DocumentScanWorker {

  private static final Logger LOG = LoggerFactory.getLogger(DocumentScanWorker.class);

  private final MongoTemplate mongo;
  private final DocumentScanService scans;
  private final MalwareScanner scanner;
  private final int batchSize;

  public DocumentScanWorker(
      MongoTemplate mongo,
      DocumentScanService scans,
      MalwareScanner scanner,
      @Value("${shp.scan.batch-size:20}") int batchSize) {
    this.mongo = mongo;
    this.scans = scans;
    this.scanner = scanner;
    this.batchSize = batchSize;
  }

  @Scheduled(fixedDelayString = "${shp.scan.poll-interval:PT5S}")
  void scheduled() {
    pollOnce();
  }

  /** Scans one batch, oldest first; returns how many documents it picked up. */
  public int pollOnce() {
    Query query =
        Query.query(Criteria.where("processing.state").is("scanning"))
            .with(Sort.by(Sort.Direction.ASC, "lastUpdated"))
            .limit(batchSize);
    query.fields().include("_id");
    List<Document> waiting = mongo.find(query, Document.class, UploadService.DOCUMENTS);
    for (Document document : waiting) {
      String documentId = document.getString("_id");
      try {
        scans.scan(documentId, scanner);
      } catch (RuntimeException e) {
        LOG.error("Scan of document {} failed: {}", documentId, e.getClass().getSimpleName());
      }
    }
    return waiting.size();
  }
}
