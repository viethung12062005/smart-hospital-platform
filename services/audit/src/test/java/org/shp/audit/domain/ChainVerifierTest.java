package org.shp.audit.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.azure.core.util.BinaryData;
import com.azure.storage.blob.BlobClient;
import com.azure.storage.blob.BlobContainerClient;
import com.azure.storage.blob.models.BlobErrorCode;
import com.azure.storage.blob.models.BlobStorageException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.shp.audit.infra.WormChainReader;

/** Chain shapes that are awkward to produce on a real store. */
class ChainVerifierTest {

  private static final Instant NOW = Instant.parse("2026-11-18T12:00:00Z");

  private final List<ChainVerifier.Blob> listing = new ArrayList<>();
  private final Map<String, String> content = new HashMap<>();
  private final Map<String, ChainVerifier.State> states = new HashMap<>();

  private static String name(long sequence) {
    return "v1/2026/11/18/10/audit-0-" + sequence + ".ndjson";
  }

  private AuditBatch put(long sequence, String prevBatch, String prevHash) {
    var batch = AuditBatch.of(prevBatch, prevHash, List.of("{\"eventId\":\"" + sequence + "\"}"));
    content.put(name(sequence), new String(batch.content(), StandardCharsets.UTF_8));
    listing.add(new ChainVerifier.Blob(name(sequence), batch.batchHash(), NOW.minusSeconds(3600)));
    return batch;
  }

  private void delete(long sequence) {
    listing.removeIf(blob -> blob.name().equals(name(sequence)));
  }

  /** Runs a check that keeps its state, as the service does. */
  private ChainVerifier.Report check() {
    var report = ChainVerifier.verify(listing, content::get, states, NOW, Duration.ZERO);
    states.putAll(report.states());
    return report;
  }

  private void assertStaysReported(long deleted) {
    for (int i = 0; i < 2; i++) {
      assertThat(check().breaks())
          .containsExactly(broken(ChainVerifier.MISSING_BATCH, deleted, null));
    }
  }

  private static ChainVerifier.Anchor anchor(long sequence, AuditBatch batch) {
    return new ChainVerifier.Anchor(name(sequence), batch.batchHash());
  }

  private static ChainVerifier.Break broken(String type, long sequence, String related) {
    return new ChainVerifier.Break(type, "audit-0", name(sequence), related);
  }

  private ChainVerifier.Report verify() {
    return ChainVerifier.verify(listing, content::get, Map.of(), NOW, Duration.ofMinutes(5));
  }

  @Test
  void forkCannotReplacePreviouslyVerifiedAnchor() {
    var first = put(1, null, AuditBatch.GENESIS_HASH);
    var second = put(2, name(1), first.batchHash());
    assertThat(check().breaks()).isEmpty();
    put(3, name(1), first.batchHash());

    assertThat(check().breaks()).containsExactly(broken(ChainVerifier.FORK, 3, name(2)));
    assertThat(states.get("audit-0").anchor()).isEqualTo(anchor(2, second));
    delete(2);
    assertStaysReported(2);
  }

  @Test
  void aForkBelowTheAnchorDoesNotMoveItAndTheDeletedSiblingIsReported() {
    var first = put(1, null, AuditBatch.GENESIS_HASH);
    check();
    put(2, name(1), first.batchHash());
    put(3, name(1), first.batchHash());

    assertThat(check().breaks()).containsExactly(broken(ChainVerifier.FORK, 3, name(2)));
    assertThat(states.get("audit-0").anchor()).isEqualTo(anchor(1, first));
    delete(2);
    assertStaysReported(2);
  }

  @Test
  void aForkSeenByTheFirstCheckSetsNoAnchorAndTheDeletedSiblingIsReported() {
    var first = put(1, null, AuditBatch.GENESIS_HASH);
    put(2, name(1), first.batchHash());
    put(3, name(1), first.batchHash());

    assertThat(check().breaks()).containsExactly(broken(ChainVerifier.FORK, 3, name(2)));
    assertThat(states.get("audit-0").anchor()).isNull();
    delete(2);
    assertStaysReported(2);
  }

  @Test
  void aBatchAppendedAfterAForkAndThenDeletedIsReported() {
    var first = put(1, null, AuditBatch.GENESIS_HASH);
    var second = put(2, name(1), first.batchHash());
    put(3, name(1), first.batchHash());
    check();
    put(4, name(2), second.batchHash());
    check();
    delete(4);

    assertThat(check().breaks()).contains(broken(ChainVerifier.MISSING_BATCH, 4, null));
  }

  @Test
  void anAlteredNewBatchThatIsThenDeletedIsReported() {
    var first = put(1, null, AuditBatch.GENESIS_HASH);
    check();
    put(2, name(1), first.batchHash());
    content.put(name(2), content.get(name(2)).replace("\"2\"", "\"x\""));

    assertThat(check().breaks()).containsExactly(broken(ChainVerifier.CONTENT_MISMATCH, 2, null));
    delete(2);
    assertStaysReported(2);
  }

  @Test
  void anIncompleteSuccessorDoesNotReplaceTheWitnessOfAForkTip() {
    var first = put(1, null, AuditBatch.GENESIS_HASH);
    var second = put(2, name(1), first.batchHash());
    put(3, name(1), first.batchHash());
    put(4, name(2), second.batchHash());
    content.put(name(4), content.get(name(4)).replace("\"4\"", "\"x\""));
    check();
    // The header of the incomplete batch becomes unreadable; its stored hash stays.
    content.put(name(4), "");
    delete(2);

    for (int i = 0; i < 2; i++) {
      assertThat(check().breaks()).contains(broken(ChainVerifier.MISSING_BATCH, 2, null));
    }
  }

  @Test
  void aStoredResultCutsAPreviousBatchNameOfAnyLength() {
    put(1, "v".repeat(100_000), "b".repeat(64));

    var result = IntegrityResult.of(NOW, verify());

    assertThat(result.breaks())
        .singleElement()
        .satisfies(b -> assertThat(b.relatedBlob()).hasSize(IntegrityResult.MAX_TEXT));
  }

  @Test
  void theFirstAnchorIsOnlyVerifiedFromTheFirstBatch() {
    var first = put(1, null, AuditBatch.GENESIS_HASH);
    var second = put(2, name(1), first.batchHash());
    put(3, name(2), second.batchHash());
    content.put(name(2), content.get(name(2)).replace("\"2\"", "\"x\""));

    check();

    assertThat(states.get("audit-0").anchor()).isEqualTo(anchor(1, first));
  }

  @Test
  void theAnchorMovesPastTheBlobOfAFailedWrite() {
    var first = put(1, null, AuditBatch.GENESIS_HASH);
    listing.add(new ChainVerifier.Blob(name(2), "a".repeat(64), NOW.minusSeconds(3600)));
    content.put(name(2), "");
    var third = put(3, name(1), first.batchHash());

    assertThat(check().breaks()).containsExactly(broken(ChainVerifier.CONTENT_MISMATCH, 2, null));
    assertThat(states.get("audit-0").anchor()).isEqualTo(anchor(3, third));
  }

  @Test
  void missingDuringDownloadIsReportedAndScanContinues() {
    put(1, null, AuditBatch.GENESIS_HASH);
    put(2, null, AuditBatch.GENESIS_HASH);
    BlobContainerClient container = mock(BlobContainerClient.class);
    BlobClient missing = mock(BlobClient.class);
    BlobClient next = mock(BlobClient.class);
    BlobStorageException error = mock(BlobStorageException.class);
    when(error.getErrorCode()).thenReturn(BlobErrorCode.BLOB_NOT_FOUND);
    when(container.getBlobClient(name(1))).thenReturn(missing);
    when(container.getBlobClient(name(2))).thenReturn(next);
    when(missing.downloadContent()).thenThrow(error);
    when(next.downloadContent()).thenReturn(BinaryData.fromString(content.get(name(2))));

    var report =
        ChainVerifier.verify(
            listing, new WormChainReader(container)::read, Map.of(), NOW, Duration.ZERO);

    assertThat(report.breaks()).contains(broken(ChainVerifier.MISSING_BATCH, 1, null));
    assertThat(report.states().get("audit-0").witnesses())
        .contains(
            anchor(
                2, AuditBatch.of(null, AuditBatch.GENESIS_HASH, List.of("{\"eventId\":\"2\"}"))));
  }

  @Test
  void otherStorageErrorsRemainFatal() {
    BlobContainerClient container = mock(BlobContainerClient.class);
    BlobClient blob = mock(BlobClient.class);
    BlobStorageException error = mock(BlobStorageException.class);
    when(error.getErrorCode()).thenReturn(BlobErrorCode.CONTAINER_NOT_FOUND);
    when(container.getBlobClient(name(1))).thenReturn(blob);
    when(blob.downloadContent()).thenThrow(error);

    assertThatThrownBy(() -> new WormChainReader(container).read(name(1))).isSameAs(error);
  }

  @Test
  void successorCannotEraseEvidenceOfPreviouslyObservedForkTip() {
    var first = put(1, null, AuditBatch.GENESIS_HASH);
    var second = put(2, name(1), first.batchHash());
    put(3, name(1), first.batchHash());
    check();
    put(4, name(2), second.batchHash());
    check();
    delete(2);
    content.put(name(4), "");

    assertThat(check().breaks()).contains(broken(ChainVerifier.MISSING_BATCH, 2, null));
  }

  @Test
  void malformedUtf8IsReportedAtBlobPath() {
    var batch = AuditBatch.of(null, AuditBatch.GENESIS_HASH, List.of("{\"eventId\":\"�\"}"));
    byte[] original = batch.content();
    byte[] replacement = "�".getBytes(StandardCharsets.UTF_8);
    byte[] altered = new byte[original.length - 2];
    int index = new String(original, StandardCharsets.UTF_8).indexOf("�");
    System.arraycopy(original, 0, altered, 0, index);
    altered[index] = (byte) 0xff;
    System.arraycopy(
        original,
        index + replacement.length,
        altered,
        index + 1,
        original.length - index - replacement.length);
    BlobContainerClient container = mock(BlobContainerClient.class);
    BlobClient blob = mock(BlobClient.class);
    when(container.getBlobClient(name(1))).thenReturn(blob);
    when(blob.downloadContent()).thenReturn(BinaryData.fromBytes(altered));
    var reader = new WormChainReader(container);
    listing.add(new ChainVerifier.Blob(name(1), batch.batchHash(), NOW.minusSeconds(3600)));

    var report = ChainVerifier.verify(listing, reader::read, Map.of(), NOW, Duration.ZERO);
    assertThat(report.breaks())
        .contains(
            new ChainVerifier.Break(ChainVerifier.CONTENT_MISMATCH, "audit-0", name(1), null));
  }

  @Test
  void aBurntSequenceNumberIsNotABreak() {
    var first = put(1, null, AuditBatch.GENESIS_HASH);
    put(3, name(1), first.batchHash());

    assertThat(verify().breaks()).isEmpty();
  }

  @Test
  void sequencesAreOrderedAsNumbers() {
    String prev = null;
    String hash = AuditBatch.GENESIS_HASH;
    for (long i = 1; i <= 11; i++) {
      hash = put(i, prev, hash).batchHash();
      prev = name(i);
    }

    var report = verify();

    assertThat(report.breaks()).isEmpty();
    assertThat(report.states().get("audit-0").anchor().blob()).isEqualTo(name(11));
  }

  @Test
  void aLinkToAnotherChainOrALaterBatchIsALinkMismatch() {
    var first = put(1, null, AuditBatch.GENESIS_HASH);
    put(2, name(5), first.batchHash());

    assertThat(verify().breaks())
        .containsExactly(
            new ChainVerifier.Break(ChainVerifier.LINK_MISMATCH, "audit-0", name(2), name(5)));
  }

  @Test
  void aStoredResultKeepsTheFirstBreaksButCountsAll() {
    for (long i = 1; i <= IntegrityResult.MAX_BREAKS + 5; i++) {
      listing.add(new ChainVerifier.Blob(name(i), null, NOW.minusSeconds(3600)));
      content.put(name(i), "");
    }

    var result = IntegrityResult.of(NOW, verify());

    assertThat(result.status()).isEqualTo("broken");
    assertThat(result.breakCount()).isEqualTo(IntegrityResult.MAX_BREAKS + 5);
    assertThat(result.breaks()).hasSize(IntegrityResult.MAX_BREAKS);
  }
}
