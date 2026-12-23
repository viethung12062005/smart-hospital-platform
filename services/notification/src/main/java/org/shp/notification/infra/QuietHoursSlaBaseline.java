package org.shp.notification.infra;

import java.time.Instant;
import java.util.Date;
import java.util.List;
import org.bson.Document;
import org.shp.notification.domain.QuietHoursPolicy;
import org.shp.notification.domain.ReminderKind;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;

/**
 * Freezes {@code slaScheduledAt} on due t-24h reminders: the original milestone moved to the end of
 * the patient's quiet hours by the same {@link QuietHoursPolicy} the dispatcher uses.
 *
 * <p>SLA classification and expiry must not depend on whether a worker already claimed the
 * reminder. A reminder due at 22:00 that nobody claimed overnight is still on time at 07:00, so
 * every sweep and every claim establishes the baseline before comparing deadlines.
 */
public final class QuietHoursSlaBaseline {

  private static final String COLLECTION = "reminders";
  private static final int BATCH = 500;
  private static final Logger LOG = LoggerFactory.getLogger(QuietHoursSlaBaseline.class);

  private final MongoTemplate mongo;
  private final MongoPreferenceStore preferences;
  private final QuietHoursPolicy policy = new QuietHoursPolicy();

  public QuietHoursSlaBaseline(MongoTemplate mongo) {
    this.mongo = mongo;
    this.preferences = new MongoPreferenceStore(mongo);
  }

  /** Freezes the baseline of every open t-24h reminder in {@code scope} that is already due. */
  public void freezeDue(Criteria scope, Instant now) {
    Date due = Date.from(now);
    Criteria milestoneReached =
        new Criteria()
            .orOperator(
                Criteria.where("scheduledAt").lte(due),
                Criteria.where("scheduledAt").exists(false).and("dueAt").lte(due));
    Query query =
        Query.query(
                new Criteria()
                    .andOperator(
                        scope,
                        Criteria.where("kind").is(ReminderKind.T_24H.value()),
                        Criteria.where("status")
                            .in("scheduled", "sending", "dead-lettered", "not-deliverable"),
                        Criteria.where("slaScheduledAt").exists(false),
                        milestoneReached))
            .limit(BATCH);
    // Each pass sets slaScheduledAt on everything it read, so the query drains.
    List<Document> batch;
    do {
      batch = mongo.find(query, Document.class, COLLECTION);
      batch.forEach(this::freeze);
    } while (batch.size() == BATCH);
  }

  /** Freezes the baseline of one reminder, in MongoDB and in {@code reminder} itself. */
  public void freeze(Document reminder) {
    if (!ReminderKind.T_24H.value().equals(reminder.getString("kind"))
        || reminder.get("slaScheduledAt") != null) {
      return;
    }
    Instant original = MongoReminderWorkQueue.slaBaseline(reminder);
    if (original == null) {
      return;
    }
    Date baseline = Date.from(adjust(reminder, original));
    Query absent =
        Query.query(
            Criteria.where("_id").is(reminder.get("_id")).and("slaScheduledAt").exists(false));
    boolean stored =
        mongo
                .updateFirst(absent, new Update().set("slaScheduledAt", baseline), COLLECTION)
                .getModifiedCount()
            == 1;
    if (!stored) {
      // Another replica froze it first: the stored value is the one that counts.
      Document current = mongo.findById(reminder.get("_id"), Document.class, COLLECTION);
      if (current != null && current.get("slaScheduledAt") instanceof Date frozen) {
        baseline = frozen;
      }
    }
    reminder.put("slaScheduledAt", baseline);
  }

  private Instant adjust(Document reminder, Instant original) {
    String patientId = reminder.getString("patientId");
    if (patientId == null || patientId.isBlank()) {
      return original;
    }
    try {
      return preferences
          .find(patientId)
          .map(p -> policy.adjustDueAt(original, ReminderKind.T_24H.value(), p.preferences()))
          .orElse(original);
    } catch (IllegalArgumentException | ClassCastException | NullPointerException e) {
      // One unreadable preference document must not stop the sweep for every other patient. A
      // database error still propagates: it must not freeze an unadjusted baseline.
      LOG.warn("Ignoring unreadable quiet hours for reminder {}", reminder.get("_id"));
      return original;
    }
  }
}
