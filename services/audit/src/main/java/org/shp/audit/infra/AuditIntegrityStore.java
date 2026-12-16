package org.shp.audit.infra;

import com.mongodb.ClientSessionOptions;
import com.mongodb.client.ClientSession;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.model.DeleteOneModel;
import com.mongodb.client.model.ReplaceOneModel;
import com.mongodb.client.model.ReplaceOptions;
import com.mongodb.client.model.WriteModel;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import org.bson.Document;
import org.shp.audit.domain.ChainVerifier;
import org.shp.audit.domain.IntegrityResult;
import org.springframework.dao.DataAccessException;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Query;

/**
 * Keeps the most recent integrity result (collection {@code audit_integrity_result}, one document
 * with a {@code version}), the anchor of each chain ({@code audit_integrity_anchor}, {@code _id} =
 * instance, {@code blob}, {@code batchHash}) and the witnesses ({@code audit_integrity_witness},
 * one document each, {@code _id} = {@code instance}, {@code blob}, {@code batchHash}).
 *
 * <p>Replicas check independently, so a publication only succeeds against the version it started
 * from.
 */
public class AuditIntegrityStore {

  public static final String RESULT = "audit_integrity_result";
  public static final String ANCHOR = "audit_integrity_anchor";
  public static final String WITNESS = "audit_integrity_witness";
  private static final String LATEST = "latest";
  private static final ClientSessionOptions SESSION =
      ClientSessionOptions.builder().causallyConsistent(true).build();

  private final MongoTemplate mongo;

  public AuditIntegrityStore(MongoTemplate mongo) {
    this.mongo = mongo;
  }

  /** Version of the published result, 0 before the first one. */
  public long version() {
    Document d = mongo.findById(LATEST, Document.class, RESULT);
    return d == null ? 0 : d.getLong("version");
  }

  /** What is remembered about each chain. */
  public Map<String, ChainVerifier.State> states() {
    Map<String, ChainVerifier.Anchor> anchors = new LinkedHashMap<>();
    for (Document d : mongo.findAll(Document.class, ANCHOR)) {
      anchors.put(d.getString("_id"), anchor(d));
    }
    Map<String, List<ChainVerifier.Anchor>> witnesses = new LinkedHashMap<>();
    Query ordered = new Query().with(Sort.by("_id"));
    for (Document d : mongo.find(ordered, Document.class, WITNESS)) {
      Document id = d.get("_id", Document.class);
      witnesses.computeIfAbsent(id.getString("instance"), k -> new ArrayList<>()).add(anchor(id));
    }
    Set<String> instances = new TreeSet<>(anchors.keySet());
    instances.addAll(witnesses.keySet());
    Map<String, ChainVerifier.State> states = new LinkedHashMap<>();
    for (String instance : instances) {
      states.put(
          instance,
          new ChainVerifier.State(
              anchors.get(instance), List.copyOf(witnesses.getOrDefault(instance, List.of()))));
    }
    return states;
  }

  /**
   * Publishes a check, unless another one was published since {@code version} was read. The result,
   * the anchors and the removal of a witness that has become the anchor commit in one transaction;
   * a later batch pointing at a witness does not remove it. New witnesses are only ever added,
   * ahead of it, so their number is not bound by the transaction.
   *
   * @param version {@link #version()} as read before {@code read}
   * @param read {@link #states()} the check started from
   * @param changed states of the chains the check changed
   * @return false if the check was overtaken: the published result and anchors are untouched and
   *     every batch the check remembered is kept as a witness
   */
  public boolean publish(
      long version,
      Map<String, ChainVerifier.State> read,
      Map<String, ChainVerifier.State> changed,
      IntegrityResult result) {
    ensureCollections();
    Set<Document> added = new LinkedHashSet<>();
    List<Document> promoted = new ArrayList<>();
    List<Document> anchors = new ArrayList<>();
    List<Document> seenAnchors = new ArrayList<>();
    changed.forEach((instance, state) -> {
      ChainVerifier.State before = read.get(instance);
      Set<ChainVerifier.Anchor> old =
          before == null ? Set.of() : new LinkedHashSet<>(before.witnesses());
      Set<ChainVerifier.Anchor> kept = new LinkedHashSet<>(state.witnesses());
      kept.stream().filter(w -> !old.contains(w)).forEach(w -> added.add(witness(instance, w)));
      old.stream().filter(w -> !kept.contains(w)).forEach(w -> promoted.add(witness(instance, w)));
      ChainVerifier.Anchor next = state.anchor();
      if (next != null && (before == null || !next.equals(before.anchor()))) {
        anchors.add(fields(next).append("_id", instance));
        seenAnchors.add(witness(instance, next));
      }
    });
    addWitnesses(added);
    boolean published = commit(version, anchors, promoted, result);
    if (!published) {
      addWitnesses(seenAnchors);
    }
    return published;
  }

  private boolean commit(
      long version, List<Document> anchors, List<Document> promoted, IntegrityResult result) {
    MongoCollection<Document> results = mongo.getCollection(RESULT);
    MongoCollection<Document> anchorDocs = mongo.getCollection(ANCHOR);
    MongoCollection<Document> witnessDocs = mongo.getCollection(WITNESS);
    Document latest = new Document("_id", LATEST);
    Document next = document(result).append("_id", LATEST).append("version", version + 1);
    try (ClientSession session = mongo.getMongoDatabaseFactory().getSession(SESSION)) {
      // Driver calls, not the template: a write conflict then keeps the label that retries it.
      return session.withTransaction(() -> {
        if (version == 0) {
          if (results.find(session, latest).first() != null) {
            return false;
          }
          results.insertOne(session, next);
        } else if (results
                .replaceOne(session, new Document("_id", LATEST).append("version", version), next)
                .getMatchedCount()
            == 0) {
          return false;
        }
        for (Document anchor : anchors) {
          anchorDocs.replaceOne(
              session,
              new Document("_id", anchor.get("_id")),
              anchor,
              new ReplaceOptions().upsert(true));
        }
        if (!promoted.isEmpty()) {
          witnessDocs.bulkWrite(
              session, promoted.stream().map(d -> new DeleteOneModel<Document>(d)).toList());
        }
        return true;
      });
    }
  }

  private void addWitnesses(Collection<Document> witnesses) {
    if (witnesses.isEmpty()) {
      return;
    }
    List<WriteModel<Document>> writes = new ArrayList<>();
    for (Document w : witnesses) {
      writes.add(new ReplaceOneModel<>(w, w, new ReplaceOptions().upsert(true)));
    }
    mongo.getCollection(WITNESS).bulkWrite(writes);
  }

  /** Creates the collections (idempotent, also between replicas) ahead of the transaction. */
  private void ensureCollections() {
    for (String name : new String[] {RESULT, ANCHOR, WITNESS}) {
      if (!mongo.collectionExists(name)) {
        try {
          mongo.createCollection(name);
        } catch (DataAccessException e) {
          if (!mongo.collectionExists(name)) {
            throw e;
          }
        }
      }
    }
  }

  private static ChainVerifier.Anchor anchor(Document d) {
    return new ChainVerifier.Anchor(d.getString("blob"), d.getString("batchHash"));
  }

  private static Document fields(ChainVerifier.Anchor a) {
    return new Document("blob", a.blob()).append("batchHash", a.batchHash());
  }

  /** A witness document: nothing but its identity, so equal observations are stored once. */
  private static Document witness(String instance, ChainVerifier.Anchor a) {
    return new Document(
        "_id",
        new Document("instance", instance)
            .append("blob", a.blob())
            .append("batchHash", a.batchHash()));
  }

  private static Document document(IntegrityResult result) {
    List<Document> breaks =
        result.breaks().stream()
            .map(b ->
                new Document("type", b.type())
                    .append("instance", b.instance())
                    .append("blob", b.blob())
                    .append("relatedBlob", b.relatedBlob()))
            .toList();
    return new Document("checkedAt", Date.from(result.checkedAt()))
        .append("chains", result.chains())
        .append("batches", result.batches())
        .append("pending", result.pending())
        .append("breakCount", result.breakCount())
        .append("breaks", breaks);
  }

  public Optional<IntegrityResult> latest() {
    return Optional.ofNullable(mongo.findById(LATEST, Document.class, RESULT))
        .map(d ->
            new IntegrityResult(
                d.getDate("checkedAt").toInstant(),
                d.getInteger("chains"),
                d.getInteger("batches"),
                d.getInteger("pending"),
                d.getInteger("breakCount"),
                d.getList("breaks", Document.class).stream()
                    .map(b ->
                        new ChainVerifier.Break(
                            b.getString("type"),
                            b.getString("instance"),
                            b.getString("blob"),
                            b.getString("relatedBlob")))
                    .toList()));
  }
}
