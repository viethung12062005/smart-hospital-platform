package org.shp.audit.app;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;
import org.shp.audit.domain.ChainVerifier;
import org.shp.audit.domain.IntegrityResult;
import org.shp.audit.infra.AuditIntegrityStore;
import org.shp.audit.infra.WormChainReader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Runs the hash chain check over the whole WORM log and keeps its result for A4
 * (05-storage-audit-blob §1.2, "Integrity check"). A check that cannot read the storage throws and
 * leaves the previous result in place, so {@code checkedAt} shows how old it is.
 */
public class AuditIntegrityCheck {

  private static final Logger log = LoggerFactory.getLogger(AuditIntegrityCheck.class);

  /** Walks of one run before it gives up on publishing. */
  static final int MAX_ATTEMPTS = 5;

  private final Supplier<WormChainReader> reader;
  private final AuditIntegrityStore store;
  private final Duration writeGrace;
  private final Clock clock;

  public AuditIntegrityCheck(
      Supplier<WormChainReader> reader,
      AuditIntegrityStore store,
      Duration writeGrace,
      Clock clock) {
    this.reader = reader;
    this.store = store;
    this.writeGrace = writeGrace;
    this.clock = clock;
  }

  /**
   * Walks every chain, then publishes the result and what to remember about each chain. If another
   * replica published since this walk read the states, nothing is overwritten: what this walk saw
   * is kept as witnesses, its breaks are carried over and the chains are walked again.
   *
   * @throws IllegalStateException if every attempt was overtaken by another replica
   */
  public synchronized IntegrityResult run() {
    Set<ChainVerifier.Break> unpublished = new LinkedHashSet<>();
    for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
      // The version is read before the states, and the states before the listing, so a remembered
      // batch is never newer than the listing.
      long version = store.version();
      var states = store.states();
      WormChainReader worm = reader.get();
      Instant now = clock.instant();
      ChainVerifier.Report report =
          ChainVerifier.verify(worm.list(), worm::read, states, now, writeGrace);
      IntegrityResult result = IntegrityResult.of(now, report, unpublished);
      if (store.publish(version, states, report.states(), result)) {
        logResult(result);
        return result;
      }
      unpublished.addAll(report.breaks());
      log.info("Another audit integrity check published first, checking again");
    }
    if (!unpublished.isEmpty()) {
      log.error(
          "Audit hash chain is broken: {} unpublished breaks, first {}",
          unpublished.size(),
          IntegrityResult.shortened(unpublished.iterator().next()));
    }
    throw new IllegalStateException(
        "Audit integrity result not published: overtaken " + MAX_ATTEMPTS + " times");
  }

  private static void logResult(IntegrityResult result) {
    if (result.breakCount() == 0) {
      log.info("Audit hash chain verified: {} batches", result.batches());
    } else {
      // Blob paths only: they hold a date, an instance id and a sequence, never record content.
      log.error(
          "Audit hash chain is broken: {} breaks, first {}",
          result.breakCount(),
          result.breaks().get(0));
    }
  }

  /** The most recent result, empty before the first completed check. */
  public Optional<IntegrityResult> latest() {
    return store.latest();
  }
}
