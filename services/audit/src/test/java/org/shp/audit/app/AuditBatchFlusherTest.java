package org.shp.audit.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.azure.storage.blob.BlobContainerClient;
import com.azure.storage.blob.BlobServiceClientBuilder;
import com.azure.storage.blob.options.AppendBlobCreateOptions;
import com.mongodb.client.MongoClients;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import org.bson.Document;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.shp.audit.AuditEvents;
import org.shp.audit.AuditTestContainers;
import org.shp.audit.domain.AuditBatch;
import org.shp.audit.infra.AuditSpool;
import org.shp.audit.infra.WormAuditLog;
import org.shp.data.mongo.MongoInbox;
import org.shp.data.mongo.MongoMessaging;
import org.shp.events.CloudEvent;
import org.shp.events.CloudEvents;
import org.springframework.data.mongodb.MongoTransactionManager;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.SimpleMongoClientDatabaseFactory;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mongodb.MongoDBContainer;

/**
 * Failure behaviour of the intake and the batch flusher on real MongoDB and Azurite: a failing
 * spool write or a failing or interrupted blob write loses no record and writes none twice.
 */
@Testcontainers
class AuditBatchFlusherTest {

  @Container static final MongoDBContainer DB = AuditTestContainers.mongo();
  @Container static final GenericContainer<?> AZURITE = AuditTestContainers.azurite();

  private static final Instant T0 = Instant.parse("2026-11-18T10:00:00Z");

  private static MongoTemplate mongo;
  private static MongoTransactionManager txManager;
  private static BlobContainerClient blobs;
  private static int seq;

  @BeforeAll
  static void connect() {
    var factory =
        new SimpleMongoClientDatabaseFactory(
            MongoClients.create(DB.getReplicaSetUrl()), "audit-flusher-test");
    mongo = new MongoTemplate(factory);
    txManager = new MongoTransactionManager(factory);
    MongoMessaging.ensureIndexes(mongo, MongoMessaging.Store.INBOX);
    if (!mongo.collectionExists(MongoMessaging.INBOX)) {
      mongo.createCollection(MongoMessaging.INBOX);
    }
    new AuditSpool(mongo, Clock.systemUTC()).ensureCollections();
    blobs =
        new BlobServiceClientBuilder()
            .connectionString(AuditTestContainers.connectionString(AZURITE))
            .buildClient()
            .getBlobContainerClient("audit-flusher");
    blobs.createIfNotExists();
  }

  @AfterAll
  static void close() {
    mongo.getMongoDatabaseFactory().getMongoDatabase().drop();
  }

  /** A fresh chain (own instance id) per test. */
  private static String newInstance() {
    return "flush-" + (seq++);
  }

  private static Clock at(Instant t) {
    return Clock.fixed(t, ZoneOffset.UTC);
  }

  private static CloudEvent event(UUID id) {
    return CloudEvents.parse(AuditEvents.json(id));
  }

  private static int occurrences(String instance, UUID id) {
    int n = 0;
    for (var item : blobs.listBlobs()) {
      if (item.getName().contains("/" + instance + "-")) {
        String text = blobs.getBlobClient(item.getName()).downloadContent().toString();
        n += text.split(id.toString(), -1).length - 1;
      }
    }
    return n;
  }

  @Test
  void aFailedSpoolWriteRollsBackTheInboxMarkerSoARedeliveryIsProcessed() {
    String instance = newInstance();
    var inbox = new MongoInbox(mongo, new TransactionTemplate(txManager), Clock.systemUTC());
    AtomicBoolean fail = new AtomicBoolean(true);
    var spool =
        new AuditSpool(mongo, Clock.systemUTC()) {
          @Override
          public void add(String eventId, String instance, String line) {
            super.add(eventId, instance, line);
            if (fail.getAndSet(false)) {
              throw new IllegalStateException("simulated failure after the spool write");
            }
          }
        };
    var intake =
        new AuditIntake(spool, instance, org.mockito.Mockito.mock(BreakGlassReviewService.class));
    UUID id = UUID.randomUUID();

    assertThatThrownBy(
            () -> inbox.handleOnce("audit", event(id), () -> intake.onRecorded(event(id))))
        .isInstanceOf(RuntimeException.class);
    assertThat(spool.count(instance)).isZero(); // rolled back with the marker

    // The bus redelivers: now it goes through, once.
    assertThat(inbox.handleOnce("audit", event(id), () -> intake.onRecorded(event(id)))).isTrue();
    assertThat(inbox.handleOnce("audit", event(id), () -> intake.onRecorded(event(id)))).isFalse();
    assertThat(spool.count(instance)).isEqualTo(1);
  }

  @Test
  void aBlobErrorKeepsTheRecordsAndTheNextRunWritesThemOnce() {
    String instance = newInstance();
    var spool = new AuditSpool(mongo, at(T0));
    UUID a = UUID.randomUUID();
    UUID b = UUID.randomUUID();
    new AuditIntake(spool, instance, org.mockito.Mockito.mock(BreakGlassReviewService.class))
        .onRecorded(event(a));
    new AuditIntake(spool, instance, org.mockito.Mockito.mock(BreakGlassReviewService.class))
        .onRecorded(event(b));
    AtomicBoolean down = new AtomicBoolean(true);
    var worm =
        new WormAuditLog(blobs, instance, at(T0)) {
          @Override
          public synchronized Receipt append(List<String> lines) {
            if (down.get()) {
              throw new IllegalStateException("simulated storage outage");
            }
            return super.append(lines);
          }
        };
    var flusher =
        new AuditBatchFlusher(
            spool, worm, instance, 5000, Duration.ofSeconds(60), at(T0.plusSeconds(61)));

    assertThatThrownBy(flusher::flushIfDue).hasMessageContaining("outage");
    assertThat(spool.count(instance)).isEqualTo(2);
    assertThat(occurrences(instance, a)).isZero();

    down.set(false);
    var receipt = flusher.flushIfDue();

    assertThat(receipt).isPresent();
    assertThat(receipt.get().count()).isEqualTo(2);
    assertThat(occurrences(instance, a)).isEqualTo(1);
    assertThat(occurrences(instance, b)).isEqualTo(1);
    assertThat(spool.count(instance)).isZero();
    assertThat(spool.plan(instance)).isEmpty();
  }

  @Test
  void aCrashAfterTheBlobWriteDoesNotWriteTheBatchAgain() {
    String instance = newInstance();
    var spool = new AuditSpool(mongo, at(T0));
    UUID a = UUID.randomUUID();
    new AuditIntake(spool, instance, org.mockito.Mockito.mock(BreakGlassReviewService.class))
        .onRecorded(event(a));
    var crashing =
        new WormAuditLog(blobs, instance, at(T0)) {
          @Override
          public synchronized Receipt append(List<String> lines) {
            super.append(lines);
            throw new IllegalStateException("simulated crash after the blob was written");
          }
        };
    Clock due = at(T0.plusSeconds(61));
    assertThatThrownBy(() ->
            new AuditBatchFlusher(spool, crashing, instance, 5000, Duration.ofSeconds(60), due)
                .flushIfDue())
        .hasMessageContaining("crash");
    assertThat(spool.plan(instance)).isPresent();
    assertThat(occurrences(instance, a)).isEqualTo(1);

    // New process: a new WormAuditLog reloads the chain head from the container.
    var restarted = new WormAuditLog(blobs, instance, at(T0));
    var flusher =
        new AuditBatchFlusher(spool, restarted, instance, 5000, Duration.ofSeconds(60), due);
    assertThat(flusher.flushIfDue()).isEmpty();

    assertThat(occurrences(instance, a)).isEqualTo(1);
    assertThat(spool.count(instance)).isZero();
    assertThat(spool.plan(instance)).isEmpty();
  }

  @Test
  void aCrashDuringTheBlockWriteKeepsTheSpooledRecordsForTheNextBatch() {
    String instance = newInstance();
    var spool = new AuditSpool(mongo, at(T0));
    UUID a = UUID.randomUUID();
    new AuditIntake(spool, instance, org.mockito.Mockito.mock(BreakGlassReviewService.class))
        .onRecorded(event(a));
    String line = spool.next(instance, 10).get(0).getString("line");
    // The flush plan was saved and the blob was created, then the process died before any block
    // was written: the blob exists with its batchHash metadata but no content.
    spool.savePlan(instance, new AuditSpool.Plan(List.of(a.toString()), AuditBatch.GENESIS_HASH));
    var planned = AuditBatch.of(null, AuditBatch.GENESIS_HASH, List.of(line));
    blobs
        .getBlobClient("v1/2026/11/18/10/" + instance + "-1.ndjson")
        .getAppendBlobClient()
        .createWithResponse(
            new AppendBlobCreateOptions()
                .setMetadata(Map.of(WormAuditLog.HASH_METADATA, planned.batchHash())),
            null,
            null);

    // Restart: the incomplete blob must not become the head, so the planned batch is not treated
    // as written and its records are not deleted from the spool.
    var restarted = new WormAuditLog(blobs, instance, at(T0));
    var flusher =
        new AuditBatchFlusher(
            spool, restarted, instance, 5000, Duration.ofSeconds(60), at(T0.plusSeconds(61)));

    assertThat(restarted.headHash()).isEqualTo(AuditBatch.GENESIS_HASH);
    var receipt = flusher.flushIfDue();

    assertThat(receipt).isPresent();
    assertThat(receipt.get().count()).isEqualTo(1);
    assertThat(occurrences(instance, a)).isEqualTo(1);
    assertThat(spool.count(instance)).isZero();
    assertThat(spool.plan(instance)).isEmpty();
  }

  @Test
  void aFailureBetweenTheTwoDeletesDoesNotWedgeTheFlusher() {
    String instance = newInstance();
    var failPlanDelete = new AtomicBoolean(true);
    var spool =
        new AuditSpool(mongo, at(T0)) {
          @Override
          protected void removePlan(MongoTemplate tx, String id) {
            if (failPlanDelete.getAndSet(false)) {
              throw new IllegalStateException("simulated failure between the two deletes");
            }
            super.removePlan(tx, id);
          }
        };
    UUID a = UUID.randomUUID();
    new AuditIntake(spool, instance, org.mockito.Mockito.mock(BreakGlassReviewService.class))
        .onRecorded(event(a));
    var flusher =
        new AuditBatchFlusher(
            spool,
            new WormAuditLog(blobs, instance, at(T0)),
            instance,
            5000,
            Duration.ofSeconds(60),
            at(T0.plusSeconds(61)));

    assertThatThrownBy(flusher::flushIfDue).hasMessageContaining("between the two deletes");
    // The blob was written, but the transaction rolled back: plan and record are still there.
    assertThat(occurrences(instance, a)).isEqualTo(1);
    assertThat(spool.count(instance)).isEqualTo(1);
    assertThat(spool.plan(instance)).isPresent();

    // The next tick finishes the same batch, without a duplicate and without being wedged.
    assertThat(flusher.flushIfDue()).isEmpty();
    assertThat(spool.count(instance)).isZero();
    assertThat(spool.plan(instance)).isEmpty();
    assertThat(occurrences(instance, a)).isEqualTo(1);
  }

  @Test
  void aBatchIsNotDueBeforeTheMaximumAgeOrCount() {
    String instance = newInstance();
    var spool = new AuditSpool(mongo, at(T0));
    new AuditIntake(spool, instance, org.mockito.Mockito.mock(BreakGlassReviewService.class))
        .onRecorded(event(UUID.randomUUID()));
    var worm = new WormAuditLog(blobs, instance, at(T0));
    var flusher =
        new AuditBatchFlusher(
            spool, worm, instance, 3, Duration.ofSeconds(60), at(T0.plusSeconds(30)));

    assertThat(flusher.flushIfDue()).isEmpty();
    assertThat(spool.count(instance)).isEqualTo(1);

    // The count limit makes it due at once, and a batch never holds more than the limit.
    new AuditIntake(spool, instance, org.mockito.Mockito.mock(BreakGlassReviewService.class))
        .onRecorded(event(UUID.randomUUID()));
    new AuditIntake(spool, instance, org.mockito.Mockito.mock(BreakGlassReviewService.class))
        .onRecorded(event(UUID.randomUUID()));
    new AuditIntake(spool, instance, org.mockito.Mockito.mock(BreakGlassReviewService.class))
        .onRecorded(event(UUID.randomUUID()));
    var receipt = flusher.flushIfDue();
    assertThat(receipt).isPresent();
    assertThat(receipt.get().count()).isEqualTo(3);
    assertThat(spool.count(instance)).isEqualTo(1);
  }

  @Test
  void anEventWhoseRecordIdDiffersFromTheEnvelopeIdIsRejected() {
    String instance = newInstance();
    var spool = new AuditSpool(mongo, at(T0));
    CloudEvent e = event(UUID.randomUUID());
    CloudEvent wrong =
        new CloudEvent(
            e.specVersion(),
            UUID.randomUUID().toString(),
            e.source(),
            e.type(),
            e.subject(),
            e.time(),
            e.dataContentType(),
            e.dataSchema(),
            e.traceParent(),
            e.data());
    assertThatThrownBy(() ->
            new AuditIntake(
                    spool, instance, org.mockito.Mockito.mock(BreakGlassReviewService.class))
                .onRecorded(wrong))
        .hasMessageContaining("/eventId");
    assertThat(spool.count(instance)).isZero();
  }

  @Test
  void burstSpoolKeepsRealReceiveTimeAndPreservesWriteOrderAcrossRestartAndLegacyRows() {
    String instance = newInstance();
    // Simulate two legacy rows written before the seq field existed.
    String legacy1 = "zzzz-legacy-1";
    String legacy2 = "aaaa-legacy-2";
    mongo.insert(
        new Document("_id", legacy1)
            .append("instance", instance)
            .append("receivedAt", Date.from(T0.minusSeconds(2)))
            .append("line", "{\"eventId\":\"" + legacy1 + "\"}"),
        AuditSpool.SPOOL);
    mongo.insert(
        new Document("_id", legacy2)
            .append("instance", instance)
            .append("receivedAt", Date.from(T0.minusSeconds(1)))
            .append("line", "{\"eventId\":\"" + legacy2 + "\"}"),
        AuditSpool.SPOOL);

    // Burst of 1500 records at the exact same instant must never push receivedAt into the future.
    var beforeRestart = new AuditSpool(mongo, at(T0));
    Map<String, String> burst = new LinkedHashMap<>();
    for (int i = 0; i < 1500; i++) {
      // Deliberately descending ids so only write order (not _id) preserves insertion order.
      String id = String.format("00000000-0000-7000-8000-%012d", 2000 - i);
      burst.put(id, "{\"eventId\":\"" + id + "\"}");
    }
    beforeRestart.addAll(instance, burst);

    // Restarted process with a new AuditSpool (even if the clock stepped back by 500 ms).
    var afterRestart = new AuditSpool(mongo, at(T0.minusMillis(500)));
    String afterId = "00000000-0000-7000-8000-000000000001";
    afterRestart.addAll(instance, Map.of(afterId, "{\"eventId\":\"" + afterId + "\"}"));

    List<Document> ordered = afterRestart.next(instance, 2000);
    assertThat(ordered).hasSize(1503);
    // Legacy rows without seq come first in receivedAt order.
    assertThat(ordered.get(0).getString("_id")).isEqualTo(legacy1);
    assertThat(ordered.get(1).getString("_id")).isEqualTo(legacy2);
    // Burst records keep exact insertion order and real receivedAt = T0 (not T0 + 1500 ms).
    List<String> burstIds = List.copyOf(burst.keySet());
    for (int i = 0; i < burstIds.size(); i++) {
      Document doc = ordered.get(2 + i);
      assertThat(doc.getString("_id")).isEqualTo(burstIds.get(i));
      assertThat(doc.getDate("receivedAt").toInstant()).isEqualTo(T0);
    }
    // Record written after restart comes strictly last despite smaller _id and earlier clock.
    assertThat(ordered.get(1502).getString("_id")).isEqualTo(afterId);
    assertThat(ordered.get(1502).getDate("receivedAt").toInstant()).isEqualTo(T0.minusMillis(500));

    // Oldest receive time reflects the real wall clock for the 60 s age limit.
    assertThat(afterRestart.oldest(instance)).contains(T0.minusSeconds(2));
  }
}
