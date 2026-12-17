package org.shp.audit.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.shp.audit.TamperedBlobs.records;

import com.azure.storage.blob.BlobContainerClient;
import com.azure.storage.blob.BlobServiceClientBuilder;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import java.time.Clock;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.shp.audit.AuditTestContainers;
import org.shp.audit.TamperedBlobs;
import org.shp.audit.domain.AuditBatch;
import org.shp.audit.domain.ChainVerifier;
import org.shp.audit.domain.ChainVerifier.Break;
import org.shp.audit.domain.IntegrityResult;
import org.shp.audit.infra.AuditIntegrityStore;
import org.shp.audit.infra.WormAuditLog;
import org.shp.audit.infra.WormChainReader;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mongodb.MongoDBContainer;

/**
 * US-050 (AUD-06): the hash chain check on real Azurite and MongoDB detects altered and missing
 * batches and reports where. Batches are written by the real {@link WormAuditLog}.
 */
@Testcontainers
class AuditIntegrityCheckTest {

  @Container static final MongoDBContainer DB = AuditTestContainers.mongo();
  @Container static final GenericContainer<?> AZURITE = AuditTestContainers.azurite();

  /** An hour ahead, so no blob of a test counts as still being written. */
  private static final Clock LATER = Clock.offset(Clock.systemUTC(), Duration.ofHours(1));

  private static final Duration GRACE = Duration.ofMinutes(5);

  private static MongoClient client;

  private BlobContainerClient container;
  private MongoTemplate mongo;
  private AuditIntegrityStore store;
  private WormAuditLog log;

  @BeforeAll
  static void connect() {
    client = MongoClients.create(DB.getConnectionString());
  }

  @AfterAll
  static void disconnect() {
    client.close();
  }

  @BeforeEach
  void freshStores() {
    String id = UUID.randomUUID().toString();
    container =
        new BlobServiceClientBuilder()
            .connectionString(AuditTestContainers.connectionString(AZURITE))
            .buildClient()
            .getBlobContainerClient("integrity-" + id);
    container.create();
    mongo = new MongoTemplate(client, "db-" + id.substring(0, 8));
    store = new AuditIntegrityStore(mongo);
    log = new WormAuditLog(container, "audit-0", Clock.systemUTC());
  }

  private AuditIntegrityCheck check(Clock clock) {
    return new AuditIntegrityCheck(() -> new WormChainReader(container), store, GRACE, clock);
  }

  private IntegrityResult verify() {
    return check(LATER).run();
  }

  private List<String> write(int batches) {
    return java.util.stream.IntStream.range(0, batches)
        .mapToObj(i -> log.append(records("b" + i, 2)).blobName())
        .toList();
  }

  private static Break broken(String type, String blob, String related) {
    return new Break(type, "audit-0", blob, related);
  }

  @Test
  void anIntactChainOfSeveralInstancesIsOkAndTheResultIsKept() {
    write(3);
    new WormAuditLog(container, "audit-1", Clock.systemUTC()).append(records("other", 1));

    var result = verify();

    assertThat(result.status()).isEqualTo("ok");
    assertThat(result.chains()).isEqualTo(2);
    assertThat(result.batches()).isEqualTo(4);
    assertThat(result.breaks()).isEmpty();
    assertThat(store.latest()).hasValueSatisfying(r -> assertThat(r.batches()).isEqualTo(4));
    assertThat(store.states()).containsOnlyKeys("audit-0", "audit-1");
  }

  @Test
  void anAlteredRecordIsReportedAtItsBatch() {
    var names = write(3);
    TamperedBlobs.alter(container, names.get(1));

    var result = verify();

    assertThat(result.status()).isEqualTo("broken");
    assertThat(result.breaks())
        .containsExactly(broken(ChainVerifier.CONTENT_MISMATCH, names.get(1), null));
    assertThat(store.latest().orElseThrow().breaks()).isEqualTo(result.breaks());
  }

  @Test
  void aBatchRewrittenWithItsOwnNewHashIsReportedByTheNextLink() {
    var names = write(3);
    String original = TamperedBlobs.read(container, names.get(1));
    String[] lines = original.replace("\"read\"", "\"delete\"").split("\n");
    String prevHash = AuditBatch.readHeader(original).orElseThrow().prevHash();
    String forged = AuditBatch.hash(prevHash, Arrays.asList(lines).subList(1, lines.length));
    TamperedBlobs.put(container, names.get(1), String.join("\n", lines) + "\n", forged);

    assertThat(verify().breaks())
        .containsExactly(broken(ChainVerifier.LINK_MISMATCH, names.get(1), names.get(2)));
  }

  @Test
  void aMissingBatchInTheMiddleIsReportedWithTheBatchThatPointsToIt() {
    var names = write(3);
    container.getBlobClient(names.get(1)).delete();

    assertThat(verify().breaks())
        .containsExactly(broken(ChainVerifier.MISSING_BATCH, names.get(1), names.get(2)));
  }

  @Test
  void aMissingFirstBatchIsReported() {
    var names = write(2);
    container.getBlobClient(names.get(0)).delete();

    assertThat(verify().breaks())
        .containsExactly(broken(ChainVerifier.MISSING_BATCH, names.get(0), names.get(1)));
  }

  @Test
  void removedNewestBatchesAreReportedFromTheAnchorAndStayReported() {
    var names = write(3);
    assertThat(verify().status()).isEqualTo("ok");
    container.getBlobClient(names.get(2)).delete();

    var expected = broken(ChainVerifier.MISSING_BATCH, names.get(2), null);
    assertThat(verify().breaks()).containsExactly(expected);
    assertThat(verify().breaks()).containsExactly(expected);
  }

  @Test
  void aDeletedSiblingOfAForkBelowTheAnchorIsReportedFromTheStoredState() {
    var names = write(1);
    verify();
    names = java.util.stream.Stream.concat(names.stream(), write(1).stream()).toList();
    var header = AuditBatch.readHeader(TamperedBlobs.read(container, names.get(1))).orElseThrow();
    var injected = AuditBatch.of(header.prevBatch(), header.prevHash(), records("injected", 1));
    String sibling = names.get(1).replace("audit-0-2", "audit-0-3");
    TamperedBlobs.put(
        container,
        sibling,
        new String(injected.content(), java.nio.charset.StandardCharsets.UTF_8),
        injected.batchHash());
    assertThat(verify().breaks())
        .containsExactly(broken(ChainVerifier.FORK, sibling, names.get(1)));
    assertThat(store.states().get("audit-0").anchor().blob()).isEqualTo(names.get(0));

    container.getBlobClient(names.get(1)).delete();

    var expected = broken(ChainVerifier.MISSING_BATCH, names.get(1), null);
    assertThat(verify().breaks()).containsExactly(expected);
    assertThat(verify().breaks()).containsExactly(expected);
  }

  /** A store on which another replica acts just before the first publication. */
  private AuditIntegrityStore overtakenBy(Runnable otherReplica) {
    var pending = new java.util.concurrent.atomic.AtomicReference<>(otherReplica);
    return new AuditIntegrityStore(mongo) {
      @Override
      public boolean publish(
          long version,
          Map<String, ChainVerifier.State> read,
          Map<String, ChainVerifier.State> changed,
          IntegrityResult result) {
        Runnable first = pending.getAndSet(null);
        if (first != null) {
          first.run();
        }
        return super.publish(version, read, changed, result);
      }
    };
  }

  private AuditIntegrityCheck slow(AuditIntegrityStore overtaken) {
    return new AuditIntegrityCheck(() -> new WormChainReader(container), overtaken, GRACE, LATER);
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void anOvertakenCheckNeitherOverwritesTheNewerOneNorLosesWhatItSaw(boolean publishedBefore) {
    var names = write(1);
    if (publishedBefore) {
      verify();
    }
    names = java.util.stream.Stream.concat(names.stream(), write(1).stream()).toList();
    String newest = names.get(1);
    TamperedBlobs.put(container, "v1/stray.ndjson", "x\n", "a".repeat(64));
    var newer = new java.util.concurrent.atomic.AtomicReference<IntegrityResult>();
    var overtaken =
        overtakenBy(() -> {
          container.getBlobClient(newest).delete();
          container.getBlobClient("v1/stray.ndjson").delete();
          newer.set(verify());
        });

    var result = slow(overtaken).run();

    assertThat(newer.get().status()).isEqualTo("ok");
    var missing = broken(ChainVerifier.MISSING_BATCH, newest, null);
    var stray = new Break(ChainVerifier.UNRECOGNIZED_BLOB, null, "v1/stray.ndjson", null);
    assertThat(result.breaks()).containsExactly(stray, missing);
    assertThat(store.latest().orElseThrow().breaks()).containsExactly(stray, missing);
    assertThat(verify().breaks()).containsExactly(missing);
  }

  @Test
  void aPublicationAgainstAnOldVersionChangesNeitherResultNorAnchor() {
    write(1);
    var older = verify();
    long version = store.version();
    var read = store.states();
    var names = write(1);
    verify();
    var anchor = store.states().get("audit-0").anchor();

    var stale = new ChainVerifier.State(read.get("audit-0").anchor(), List.of());
    assertThat(store.publish(version, Map.of(), Map.of("audit-0", stale), older)).isFalse();

    assertThat(store.latest().orElseThrow().batches()).isEqualTo(2);
    assertThat(store.states().get("audit-0").anchor()).isEqualTo(anchor);
    assertThat(anchor.blob()).isEqualTo(names.get(0));
  }

  @Test
  void witnessesAreSeparateDocumentsAndMayOutgrowTheDocumentLimit() {
    // 17,000 names of 1,000 characters are more than the 16 MiB one document can hold.
    var witnesses =
        java.util.stream.IntStream.range(0, 17_000)
            .mapToObj(i ->
                new ChainVerifier.Anchor("%05d".formatted(i) + "w".repeat(995), "a".repeat(64)))
            .toList();
    var result = new IntegrityResult(LATER.instant(), 1, 0, 0, 0, List.of());

    var state = new ChainVerifier.State(null, witnesses);
    assertThat(store.publish(0, Map.of(), Map.of("audit-0", state), result)).isTrue();

    assertThat(mongo.getCollection(AuditIntegrityStore.WITNESS).countDocuments()).isEqualTo(17_000);
    assertThat(store.states().get("audit-0").witnesses()).isEqualTo(witnesses);
    assertThat(store.latest()).isPresent();
  }

  @Test
  void aWholeChainThatVanishedIsReported() {
    var names = write(1);
    verify();
    container.getBlobClient(names.get(0)).delete();

    var result = verify();

    assertThat(result.chains()).isEqualTo(1);
    assertThat(result.breaks())
        .containsExactly(broken(ChainVerifier.MISSING_BATCH, names.get(0), null));
  }

  @Test
  void aVerifiedBatchReplacedByAConsistentOneIsReported() {
    var names = write(2);
    verify();
    var original = AuditBatch.readHeader(TamperedBlobs.read(container, names.get(1))).orElseThrow();
    var other = AuditBatch.of(original.prevBatch(), original.prevHash(), records("forged", 1));
    TamperedBlobs.put(
        container,
        names.get(1),
        new String(other.content(), java.nio.charset.StandardCharsets.UTF_8),
        other.batchHash());

    assertThat(verify().breaks())
        .containsExactly(broken(ChainVerifier.ANCHOR_MISMATCH, names.get(1), null));
  }

  @Test
  void anIncompleteBlobLeftByAFailedWriteIsReported() {
    var names = write(1);
    String orphan = names.get(0).replace("audit-0-1", "audit-0-2");
    TamperedBlobs.put(container, orphan, "", "a".repeat(64));

    assertThat(verify().breaks())
        .containsExactly(broken(ChainVerifier.CONTENT_MISMATCH, orphan, null));
  }

  @Test
  void theNewestBlobStillBeingWrittenIsPendingNotBroken() {
    var names = write(1);
    TamperedBlobs.put(
        container, names.get(0).replace("audit-0-1", "audit-0-2"), "", "a".repeat(64));

    var result = check(Clock.systemUTC()).run();

    assertThat(result.status()).isEqualTo("ok");
    assertThat(result.pending()).isEqualTo(1);
    assertThat(store.states().get("audit-0").anchor().blob()).isEqualTo(names.get(0));
  }

  @Test
  void anAnchoredNewestBatchGetsNoWriteGrace() {
    var names = write(2);
    verify();
    TamperedBlobs.alter(container, names.get(1));

    assertThat(check(Clock.systemUTC()).run().breaks())
        .containsExactly(broken(ChainVerifier.CONTENT_MISMATCH, names.get(1), null));
  }

  @Test
  void twoBatchesFollowingTheSamePredecessorAreAFork() {
    var names = write(2);
    var header = AuditBatch.readHeader(TamperedBlobs.read(container, names.get(1))).orElseThrow();
    var injected = AuditBatch.of(header.prevBatch(), header.prevHash(), records("injected", 1));
    String name = names.get(1).replace("audit-0-2", "audit-0-3");
    TamperedBlobs.put(
        container,
        name,
        new String(injected.content(), java.nio.charset.StandardCharsets.UTF_8),
        injected.batchHash());

    assertThat(verify().breaks()).containsExactly(broken(ChainVerifier.FORK, name, names.get(1)));
  }

  @Test
  void aBlobNoWriterCouldHaveNamedIsReported() {
    write(1);
    TamperedBlobs.put(container, "v1/stray.ndjson", "x\n", "a".repeat(64));

    assertThat(verify().breaks())
        .containsExactly(new Break(ChainVerifier.UNRECOGNIZED_BLOB, null, "v1/stray.ndjson", null));
  }

  @Test
  void aCheckThatCannotReadTheStorageKeepsThePreviousResult() {
    write(1);
    verify();
    container.delete();

    assertThatThrownBy(this::verify).isInstanceOf(RuntimeException.class);
    assertThat(store.latest()).hasValueSatisfying(r -> assertThat(r.status()).isEqualTo("ok"));
  }

  @Test
  void theJobRunsTheCheckOnItsOwnThreadAndSurvivesAFailure() {
    var names = write(2);
    TamperedBlobs.alter(container, names.get(0));
    var calls = new java.util.concurrent.atomic.AtomicInteger();
    var flaky =
        new AuditIntegrityCheck(
            () -> {
              if (calls.incrementAndGet() == 1) {
                throw new IllegalStateException("synthetic outage");
              }
              return new WormChainReader(container);
            },
            store,
            GRACE,
            LATER);
    try (var job = new AuditIntegrityJob(flaky, Duration.ofMillis(10), Duration.ofMillis(100))) {
      job.start();

      await()
          .atMost(Duration.ofSeconds(30))
          .until(() -> store.latest().map(r -> r.breakCount() == 1).orElse(false));
    }
  }
}
