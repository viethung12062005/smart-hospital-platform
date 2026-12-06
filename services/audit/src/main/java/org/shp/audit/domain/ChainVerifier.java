package org.shp.audit.domain;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Walks every per-instance hash chain of the WORM log and reports where it is broken
 * (05-storage-audit-blob §1.2, "Integrity check").
 *
 * <p>Batch contents are read one at a time through the supplied reader, so only names, hashes and
 * the findings are held in memory. A gap in the sequence numbers alone is not a break: a write that
 * failed before the blob was created burns its number.
 *
 * <p>A chain cannot show that its newest batches were removed, because nothing points at them yet.
 * The caller therefore passes the {@link State} of each chain kept by earlier checks and keeps the
 * one returned. It holds the anchor (the newest verified batch) and witnesses: other batches
 * nothing points at, such as the ends of the branches of a fork or of a broken chain.
 *
 * <p>Pure domain code: no Spring, no I/O of its own.
 */
public final class ChainVerifier {

  /** The blob is incomplete or its records no longer match its {@code batchHash}. */
  public static final String CONTENT_MISMATCH = "content-mismatch";

  /** A batch that a later batch or an earlier check refers to is gone. */
  public static final String MISSING_BATCH = "missing-batch";

  /** The hash a batch recorded for its predecessor is not the predecessor's hash. */
  public static final String LINK_MISMATCH = "link-mismatch";

  /** Two complete batches follow the same predecessor. */
  public static final String FORK = "fork";

  /** A batch verified earlier now carries a different hash. */
  public static final String ANCHOR_MISMATCH = "anchor-mismatch";

  /** A blob under the batch prefix whose name no writer produces. */
  public static final String UNRECOGNIZED_BLOB = "unrecognized-blob";

  private static final Pattern NAME =
      Pattern.compile("^v1/\\d{4}/\\d{2}/\\d{2}/\\d{2}/([A-Za-z0-9_-]+)-(\\d{1,18})\\.ndjson$");

  private ChainVerifier() {}

  /** A stored blob as listed: its name, {@code batchHash} metadata (may be null) and age. */
  public record Blob(String name, String batchHash, Instant lastModified) {}

  /** A listed blob disappeared before its content could be read. */
  public static final class MissingBlobException extends RuntimeException {}

  /** A batch an earlier check saw, with its {@code batchHash} metadata (null if it had none). */
  public record Anchor(String blob, String batchHash) {}

  /**
   * What is remembered about one chain between checks.
   *
   * @param anchor newest batch verified along an unbroken chain from the first batch, null if no
   *     check has established one
   * @param witnesses other batches that nothing pointed at, or that were such and are now gone or
   *     changed; each must stay as it was seen
   */
  public record State(Anchor anchor, List<Anchor> witnesses) {

    private static final State NONE = new State(null, List.of());
  }

  /**
   * One place where a chain is broken.
   *
   * @param type one of the constants of {@link ChainVerifier}
   * @param instance chain the batch belongs to, null for an unrecognized blob
   * @param blob path of the broken (or missing) batch inside the container
   * @param relatedBlob the batch that revealed the break, when there is one
   */
  public record Break(String type, String instance, String blob, String relatedBlob) {}

  /**
   * Result of walking all chains.
   *
   * @param chains number of instance chains seen (including anchored chains that vanished)
   * @param batches number of batch blobs listed
   * @param pending newest blobs still inside the write grace period, not judged yet
   * @param breaks every break found, ordered by chain and sequence
   * @param states states to keep, only for the chains whose state changed
   */
  public record Report(
      int chains, int batches, int pending, List<Break> breaks, Map<String, State> states) {}

  private record Position(String instance, long sequence) {}

  /**
   * Verifies every chain.
   *
   * @param listing all blobs under the batch prefix
   * @param content reads the NDJSON of a listed blob
   * @param states state per instance from earlier checks (empty if none is kept)
   * @param now current time
   * @param writeGrace how long the newest blob of a chain may stay incomplete while being written
   */
  public static Report verify(
      List<Blob> listing,
      Function<String, String> content,
      Map<String, State> states,
      Instant now,
      Duration writeGrace) {
    List<Break> breaks = new ArrayList<>();
    Map<String, List<Blob>> chains = new TreeMap<>();
    Map<String, Blob> byName = new HashMap<>();
    int batches = 0;
    for (Blob blob : listing) {
      Optional<Position> position = position(blob.name());
      if (position.isEmpty()) {
        breaks.add(new Break(UNRECOGNIZED_BLOB, null, blob.name(), null));
        continue;
      }
      batches++;
      byName.put(blob.name(), blob);
      chains.computeIfAbsent(position.get().instance(), k -> new ArrayList<>()).add(blob);
    }

    var instances = new TreeSet<>(chains.keySet());
    instances.addAll(states.keySet());
    Map<String, State> changed = new LinkedHashMap<>();
    int pending = 0;
    for (String instance : instances) {
      List<Blob> chain = new ArrayList<>(chains.getOrDefault(instance, List.of()));
      chain.sort(
          Comparator.comparingLong((Blob b) -> sequence(b.name())).thenComparing(Blob::name));
      State state = states.getOrDefault(instance, State.NONE);
      Anchor anchor = state.anchor();
      Set<String> remembered = new HashSet<>();
      state.witnesses().forEach(w -> remembered.add(w.blob()));
      if (anchor != null) {
        remembered.add(anchor.blob());
      }
      Map<String, String> successors = new HashMap<>();
      Map<String, Break> found = new LinkedHashMap<>();
      Anchor head = null;
      Set<String> verified = new HashSet<>();
      List<Blob> judged = new ArrayList<>();
      Set<String> referenced = new HashSet<>();
      for (int i = 0; i < chain.size(); i++) {
        Blob blob = chain.get(i);
        String ndjson;
        try {
          ndjson = content.apply(blob.name());
        } catch (MissingBlobException e) {
          byName.remove(blob.name());
          add(found, new Break(MISSING_BATCH, instance, blob.name(), null));
          judged.add(blob);
          continue;
        }
        boolean complete = AuditBatch.isComplete(ndjson, blob.batchHash());
        if (!complete) {
          boolean beingWritten =
              ndjson != null
                  && i == chain.size() - 1
                  && !remembered.contains(blob.name())
                  && blob.lastModified().isAfter(now.minus(writeGrace));
          if (beingWritten) {
            pending++;
            continue;
          }
          add(found, new Break(CONTENT_MISMATCH, instance, blob.name(), null));
        }
        judged.add(blob);
        Optional<AuditBatch.Header> header = AuditBatch.readHeader(ndjson);
        if (header.isEmpty()) {
          continue;
        }
        String prev = header.get().prevBatch();
        boolean linked = false;
        if (prev != null) {
          if (!precedes(prev, instance, sequence(blob.name()))) {
            add(found, new Break(LINK_MISMATCH, instance, blob.name(), prev));
          } else {
            if (!byName.containsKey(prev)) {
              add(found, new Break(MISSING_BATCH, instance, prev, blob.name()));
            } else if (complete) {
              linked = header.get().prevHash().equals(byName.get(prev).batchHash());
              if (linked) {
                referenced.add(prev);
              } else {
                add(found, new Break(LINK_MISMATCH, instance, prev, blob.name()));
              }
            }
          }
        }
        if (complete) {
          String sibling = successors.putIfAbsent(prev == null ? "" : prev, blob.name());
          if (sibling != null) {
            add(found, new Break(FORK, instance, blob.name(), sibling));
          }
          // Verification starts at the anchor, or at the first batch while there is none.
          boolean start =
              anchor == null
                  ? prev == null
                  : anchor.equals(new Anchor(blob.name(), blob.batchHash()));
          if (start || (linked && verified.contains(prev))) {
            verified.add(blob.name());
            head = new Anchor(blob.name(), blob.batchHash());
          }
        }
      }
      if (anchor != null) {
        check(found, instance, anchor, byName);
      }
      state.witnesses().forEach(w -> check(found, instance, w, byName));
      // A fork or a broken link leaves open which branch is genuine, so the anchor stays put. A
      // content mismatch alone does not stop it: the blob left by a failed write stays for good.
      Anchor next = anchor;
      if (head != null
          && found.values().stream().allMatch(b -> b.type().equals(CONTENT_MISMATCH))) {
        next = head;
      }
      State kept = new State(next, witnesses(state, next, judged, referenced));
      if (!kept.equals(state)) {
        changed.put(instance, kept);
      }
      breaks.addAll(found.values());
    }
    return new Report(instances.size(), batches, pending, List.copyOf(breaks), changed);
  }

  /** Reports a remembered batch that is gone or now carries another hash. */
  private static void check(
      Map<String, Break> found, String instance, Anchor seen, Map<String, Blob> byName) {
    Blob blob = byName.get(seen.blob());
    if (blob == null) {
      add(found, new Break(MISSING_BATCH, instance, seen.blob(), null));
    } else if (!unchanged(seen, blob)) {
      add(found, new Break(ANCHOR_MISMATCH, instance, seen.blob(), null));
    }
  }

  private static boolean unchanged(Anchor seen, Blob blob) {
    return blob != null && Objects.equals(seen.batchHash(), blob.batchHash());
  }

  /**
   * Keep earlier witnesses as evidence even when a successor points at them: that successor's
   * header may later become unreadable. Also keep judged batches with no complete matching link.
   */
  private static List<Anchor> witnesses(
      State state, Anchor anchor, List<Blob> judged, Set<String> referenced) {
    Set<Anchor> witnesses = new LinkedHashSet<>();
    witnesses.addAll(state.witnesses());
    for (Blob blob : judged) {
      if (!referenced.contains(blob.name())) {
        witnesses.add(new Anchor(blob.name(), blob.batchHash()));
      }
    }
    witnesses.remove(anchor);
    return List.copyOf(witnesses);
  }

  /** Keeps the first finding of a type for a blob. */
  private static void add(Map<String, Break> found, Break b) {
    found.putIfAbsent(b.type() + " " + b.blob(), b);
  }

  private static Optional<Position> position(String name) {
    Matcher m = NAME.matcher(name);
    return m.matches()
        ? Optional.of(new Position(m.group(1), Long.parseLong(m.group(2))))
        : Optional.empty();
  }

  private static long sequence(String name) {
    return position(name).orElseThrow().sequence();
  }

  private static boolean precedes(String name, String instance, long sequence) {
    return position(name)
        .map(p -> p.instance().equals(instance) && p.sequence() < sequence)
        .orElse(false);
  }
}
