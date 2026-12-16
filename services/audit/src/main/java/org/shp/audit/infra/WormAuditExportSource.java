package org.shp.audit.infra;

import com.azure.storage.blob.BlobContainerClient;
import com.azure.storage.blob.models.BlobListDetails;
import com.azure.storage.blob.models.ListBlobsOptions;
import java.time.Instant;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.bson.Document;
import org.shp.audit.domain.AuditBatch;
import org.shp.audit.domain.AuditExportRequest;
import org.shp.web.errors.ShpException;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Query;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Reads historical audit records from WORM storage and records still waiting in the MongoDB spool.
 */
public class WormAuditExportSource implements AuditExportSource {

  private static final JsonMapper JSON = JsonMapper.builder().build();

  private final BlobContainerClient container;
  private final MongoTemplate mongo;

  public WormAuditExportSource(BlobContainerClient container, MongoTemplate mongo) {

    this.container = container;
    this.mongo = mongo;
  }

  @Override
  public List<JsonNode> read(AuditExportRequest request) {

    Map<String, JsonNode> records = new LinkedHashMap<>();

    try {
      // Read the spool before WORM so a concurrent flush does not
      // normally leave a gap between the two sources.
      readSpool(request, records);
      readWorm(request, records);

      return records.values().stream()
          .sorted(
              Comparator.comparing(
                      (JsonNode node) -> Instant.parse(node.path("occurredAt").asString()))
                  .thenComparing(node -> node.path("eventId").asString())
                  .reversed())
          .toList();

    } catch (ShpException e) {
      throw e;
    } catch (RuntimeException e) {
      // Never expose raw storage errors, paths, or record contents.
      throw new ShpException("dependency-unavailable", "Audit export source is unavailable");
    }
  }

  private void readSpool(AuditExportRequest request, Map<String, JsonNode> records) {

    Query query = new Query();
    query.fields().include("line");

    try (var documents = mongo.stream(query, Document.class, AuditSpool.SPOOL)) {

      documents.forEach(document -> addRecord(document.getString("line"), request, records));
    }
  }

  private void readWorm(AuditExportRequest request, Map<String, JsonNode> records) {

    var options =
        new ListBlobsOptions()
            .setPrefix("v1/")
            .setDetails(new BlobListDetails().setRetrieveMetadata(true));

    for (var item : container.listBlobs(options, null)) {

      if (!item.getName().endsWith(".ndjson")) {
        continue;
      }

      String content = container.getBlobClient(item.getName()).downloadContent().toString();

      String hash =
          item.getMetadata() == null ? null : item.getMetadata().get(WormAuditLog.HASH_METADATA);

      if (!AuditBatch.isComplete(content, hash)) {

        // A corrupt or interrupted batch must not silently
        // produce a report presented as complete.
        throw new ShpException("dependency-unavailable", "An audit batch could not be verified");
      }

      String[] lines = content.split("\n", -1);

      // First line is the batch header.
      // Last element is empty because the batch ends with LF.
      for (int i = 1; i < lines.length - 1; i++) {
        addRecord(lines[i], request, records);
      }
    }
  }

  private static void addRecord(
      String line, AuditExportRequest request, Map<String, JsonNode> records) {

    if (line == null || line.isBlank()) {
      throw invalidRecord();
    }

    JsonNode node = JSON.readTree(line);

    if (!node.isObject()) {
      throw invalidRecord();
    }

    Instant occurredAt = Instant.parse(required(node, "occurredAt"));

    if (occurredAt.isBefore(request.from()) || occurredAt.isAfter(request.to())) {
      return;
    }

    if (request.patientId() != null
        && !request.patientId().toString().equals(node.path("patientId").asString(""))) {
      return;
    }

    String eventId = UUID.fromString(required(node, "eventId")).toString();

    JsonNode previous = records.putIfAbsent(eventId, node);

    if (previous != null && !previous.equals(node)) {
      throw new ShpException("dependency-unavailable", "Conflicting audit records were found");
    }

    if (records.size() > AuditExportRequest.MAX_ROWS) {
      throw new ShpException("value-out-of-range", "An audit export cannot exceed 100000 records");
    }
  }

  private static String required(JsonNode node, String field) {

    String value = node.path(field).asString("");

    if (value.isBlank()) {
      throw invalidRecord();
    }

    return value;
  }

  private static ShpException invalidRecord() {
    return new ShpException("dependency-unavailable", "Invalid record in audit export source");
  }
}
