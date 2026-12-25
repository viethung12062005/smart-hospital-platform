package org.shp.audit.infra;

import com.mongodb.ClientSessionOptions;
import com.mongodb.client.ClientSession;
import java.time.Clock;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.bson.Document;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.BulkOperations;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.index.Index;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;

/**
 * Durable waiting room for audit records between the bus and the WORM log. A record is stored here
 * in the same transaction as its inbox marker, so an acknowledged event is never only in memory.
 * The document {@code _id} is the {@code eventId}: the same event can never be spooled twice, even
 * after the inbox marker has expired. Records belong to the instance that received them and are
 * removed only after the batch holding them is in the WORM log.
 *
 * <p>A flush plan (one per instance) remembers which records are being written so that a crash
 * between the blob write and the clean-up neither loses nor repeats them.
 */
public class AuditSpool {

  public static final String SPOOL = "audit_spool";
  public static final String PLAN = "audit_flush_plan";

  private final MongoTemplate mongo;
  private final Clock clock;
  private final Map<String, Long> lastSeq = new HashMap<>();

  public AuditSpool(MongoTemplate mongo, Clock clock) {
    this.mongo = mongo;
    this.clock = clock;
  }

  /** Creates the collections and indexes (idempotent); transactions cannot create collections. */
  public void ensureCollections() {
    for (String name : new String[] {SPOOL, PLAN}) {
      if (!mongo.collectionExists(name)) {
        mongo.createCollection(name);
      }
    }
    mongo
        .indexOps(SPOOL)
        .createIndex(
            new Index()
                .on("instance", Sort.Direction.ASC)
                .on("receivedAt", Sort.Direction.ASC)
                .named("ix_spool_instance_received"));
    mongo
        .indexOps(SPOOL)
        .createIndex(
            new Index()
                .on("instance", Sort.Direction.ASC)
                .on("seq", Sort.Direction.ASC)
                .on("receivedAt", Sort.Direction.ASC)
                .on("_id", Sort.Direction.ASC)
                .named("ix_spool_instance_seq"));
  }

  /** Adds the record unless its eventId is already there. Joins the caller's transaction. */
  public void add(String eventId, String instance, String line) {
    long seq = reserveSeqs(instance, 1);
    mongo.upsert(
        Query.query(Criteria.where("_id").is(eventId)),
        new Update()
            .setOnInsert("instance", instance)
            .setOnInsert("receivedAt", Date.from(clock.instant()))
            .setOnInsert("seq", seq)
            .setOnInsert("line", line),
        SPOOL);
  }

  /**
   * {@link #add} for a whole batch in one round trip; {@code lines} maps eventId to record, in
   * arrival order. Real receive time stays on {@code receivedAt} for the age limit, while a
   * separate monotonic {@code seq} preserves write order within the same millisecond and across
   * restarts.
   */
  public void addAll(String instance, Map<String, String> lines) {
    if (lines.isEmpty()) {
      return;
    }
    Date now = Date.from(clock.instant());
    long seq = reserveSeqs(instance, lines.size());
    var bulk = mongo.bulkOps(BulkOperations.BulkMode.ORDERED, SPOOL);
    for (Map.Entry<String, String> entry : lines.entrySet()) {
      bulk.upsert(
          Query.query(Criteria.where("_id").is(entry.getKey())),
          new Update()
              .setOnInsert("instance", instance)
              .setOnInsert("receivedAt", now)
              .setOnInsert("seq", seq++)
              .setOnInsert("line", entry.getValue()));
    }
    bulk.execute();
  }

  /**
   * Reserves {@code count} strictly increasing write-order numbers for {@code instance}, seeded
   * from the highest {@code seq} currently in the spool so a restarted process always appends after
   * any waiting records.
   */
  private synchronized long reserveSeqs(String instance, int count) {
    Long current = lastSeq.get(instance);
    if (current == null) {
      Document highest =
          mongo.findOne(
              Query.query(Criteria.where("instance").is(instance))
                  .with(Sort.by(Sort.Direction.DESC, "seq"))
                  .limit(1),
              Document.class,
              SPOOL);
      current = highest != null && highest.get("seq") instanceof Number n ? n.longValue() : 0L;
    }
    lastSeq.put(instance, current + count);
    return current + 1;
  }

  public long count(String instance) {
    return mongo.count(Query.query(Criteria.where("instance").is(instance)), SPOOL);
  }

  /** Receive time of the oldest waiting record. */
  public Optional<java.time.Instant> oldest(String instance) {
    Document d =
        mongo.findOne(
            Query.query(Criteria.where("instance").is(instance))
                .with(Sort.by("receivedAt", "_id"))
                .limit(1),
            Document.class,
            SPOOL);
    return Optional.ofNullable(d).map(x -> x.getDate("receivedAt").toInstant());
  }

  /**
   * The next records in arrival order. Existing documents written before {@code seq} existed have
   * missing {@code seq}, which MongoDB sorts before any number, ordered by {@code receivedAt, _id}.
   */
  public List<Document> next(String instance, int limit) {
    return mongo.find(
        Query.query(Criteria.where("instance").is(instance))
            .with(Sort.by("seq", "receivedAt", "_id"))
            .limit(limit),
        Document.class,
        SPOOL);
  }

  /** The next records not yet accepted by the query sink, in arrival order. */
  public List<Document> unshipped(String instance, int limit) {
    return mongo.find(
        Query.query(Criteria.where("instance").is(instance).and("shipped").ne(true))
            .with(Sort.by("seq", "receivedAt", "_id"))
            .limit(limit),
        Document.class,
        SPOOL);
  }

  /** Marks records as accepted by the query sink. */
  public void markShipped(List<String> ids) {
    mongo.updateMulti(
        Query.query(Criteria.where("_id").in(ids)), new Update().set("shipped", true), SPOOL);
  }

  public List<Document> byIds(List<String> ids) {
    List<Document> found =
        mongo.find(Query.query(Criteria.where("_id").in(ids)), Document.class, SPOOL);
    // keep the plan order: the hash depends on it
    return ids.stream()
        .map(id -> found.stream().filter(d -> id.equals(d.getString("_id"))).findFirst())
        .flatMap(Optional::stream)
        .toList();
  }

  /** The batch being written: its records in order and the chain head it is appended to. */
  public record Plan(List<String> ids, String headBefore) {}

  public Optional<Plan> plan(String instance) {
    Document d = mongo.findById(instance, Document.class, PLAN);
    return d == null
        ? Optional.empty()
        : Optional.of(new Plan(d.getList("ids", String.class), d.getString("headBefore")));
  }

  public void savePlan(String instance, Plan plan) {
    mongo.upsert(
        Query.query(Criteria.where("_id").is(instance)),
        new Update()
            .set("ids", plan.ids())
            .set("headBefore", plan.headBefore())
            .set("plannedAt", Date.from(clock.instant())),
        PLAN);
  }

  /**
   * Removes the written records and the plan in one transaction. Both deletes commit together, so a
   * partial failure cannot leave a plan whose records are already gone (which would make every
   * later flush fail) nor delete the plan while the records stay (which would write them twice).
   */
  public void complete(String instance, List<String> ids) {
    ClientSessionOptions options = ClientSessionOptions.builder().causallyConsistent(true).build();
    try (ClientSession session = mongo.getMongoDatabaseFactory().getSession(options)) {
      MongoTemplate tx = mongo.withSession(session);
      session.withTransaction(() -> {
        removeRecords(tx, ids);
        removePlan(tx, instance);
        return null;
      });
    }
  }

  /** First half of {@link #complete}; protected so a test can fail between the two deletes. */
  protected void removeRecords(MongoTemplate tx, List<String> ids) {
    tx.remove(Query.query(Criteria.where("_id").in(ids)), SPOOL);
  }

  /** Second half of {@link #complete}; protected so a test can fail between the two deletes. */
  protected void removePlan(MongoTemplate tx, String instance) {
    tx.remove(Query.query(Criteria.where("_id").is(instance)), PLAN);
  }
}
