package org.shp.audit.domain;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Outcome of one integrity check, as served by A4 (11-api-notification-audit-ml §2).
 *
 * @param checkedAt when the check ran
 * @param chains instance chains walked
 * @param batches batch blobs listed
 * @param pending newest blobs still being written, not judged yet
 * @param breakCount number of breaks found
 * @param breaks the first {@link #MAX_BREAKS} breaks, each text cut to {@link #MAX_TEXT}
 */
public record IntegrityResult(
    Instant checkedAt,
    int chains,
    int batches,
    int pending,
    int breakCount,
    List<ChainVerifier.Break> breaks) {

  /** Most breaks kept in a stored result; {@code breakCount} still counts all of them. */
  public static final int MAX_BREAKS = 100;

  /**
   * Longest text kept in a stored break (the longest blob name Azure allows). A {@code prevBatch}
   * read from an altered blob has no length limit of its own, and the stored result must stay
   * within the document limit of the database.
   */
  public static final int MAX_TEXT = 1024;

  public static IntegrityResult of(Instant checkedAt, ChainVerifier.Report report) {
    return of(checkedAt, report, List.of());
  }

  /**
   * Result of a check that follows attempts which could not be published.
   *
   * @param earlier breaks those attempts found; the ones this report lacks are kept, ahead of its
   *     own
   */
  public static IntegrityResult of(
      Instant checkedAt, ChainVerifier.Report report, Collection<ChainVerifier.Break> earlier) {
    Map<List<String>, ChainVerifier.Break> missed = new LinkedHashMap<>();
    earlier.forEach(b -> missed.putIfAbsent(identity(b), b));
    report.breaks().forEach(b -> missed.remove(identity(b)));
    List<ChainVerifier.Break> all = new ArrayList<>(missed.values());
    all.addAll(report.breaks());
    return new IntegrityResult(
        checkedAt,
        report.chains(),
        report.batches(),
        report.pending(),
        all.size(),
        all.stream().limit(MAX_BREAKS).map(IntegrityResult::shortened).toList());
  }

  private static List<String> identity(ChainVerifier.Break b) {
    return Arrays.asList(b.type(), b.instance(), b.blob());
  }

  /** The break with every text cut to {@link #MAX_TEXT}. */
  public static ChainVerifier.Break shortened(ChainVerifier.Break b) {
    return new ChainVerifier.Break(
        b.type(), cut(b.instance()), cut(b.blob()), cut(b.relatedBlob()));
  }

  private static String cut(String text) {
    return text == null || text.length() <= MAX_TEXT ? text : text.substring(0, MAX_TEXT);
  }

  /** {@code ok} or {@code broken}. */
  public String status() {
    return breakCount == 0 ? "ok" : "broken";
  }
}
