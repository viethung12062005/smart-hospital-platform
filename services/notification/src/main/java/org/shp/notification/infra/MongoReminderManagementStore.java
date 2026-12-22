package org.shp.notification.infra;

import java.time.Instant;
import java.util.Date;
import java.util.List;
import org.bson.Document;
import org.shp.notification.app.ReminderService;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.stereotype.Repository;

@Repository
public class MongoReminderManagementStore {

  private static final String COLLECTION = "reminders";

  private final MongoTemplate mongo;

  public MongoReminderManagementStore(MongoTemplate mongo) {
    this.mongo = mongo;
  }

  /** N5: reminders belonging to one appointment. */
  public List<Document> findByAppointment(String appointmentId) {
    Query query = Query.query(Criteria.where("subjectRef").is("Appointment/" + appointmentId));

    query.with(Sort.by(Sort.Direction.ASC, "dueAt"));

    return mongo.find(query, Document.class, COLLECTION);
  }

  /** N6: permanently failed reminders, newest first. */
  public List<Document> findDeadLetters(int limit) {
    Query query = Query.query(Criteria.where("status").is("dead-lettered"));

    query.with(Sort.by(Sort.Direction.DESC, "completedAt"));
    query.limit(limit);

    return mongo.find(query, Document.class, COLLECTION);
  }

  public java.util.Optional<Document> findById(String reminderId) {
    return java.util.Optional.ofNullable(mongo.findById(reminderId, Document.class, COLLECTION));
  }

  /**
   * Returns true when {@code subjectRef} is recorded as closed (cancelled or rescheduled) in {@code
   * reminder_appointment_states}.
   */
  public boolean isAppointmentClosed(String subjectRef) {
    if (subjectRef == null || subjectRef.isBlank()) {
      return false;
    }
    return mongo.exists(
        Query.query(Criteria.where("_id").is(subjectRef)), ReminderService.APPOINTMENT_STATES);
  }

  /**
   * Atomically requeues a dead-lettered reminder. For appointment reminders ({@code
   * requireFutureStart = true}), requires {@code appointmentStart > now}. For cancellation and
   * result-available notices ({@code requireFutureStart = false}), allows retry regardless of
   * {@code appointmentStart}. Preserves original {@code scheduledAt} for SLA reporting while
   * recording {@code manualRetryAt} so backlog expiry does not immediately discard the retry.
   */
  public boolean retryDeadLetter(String reminderId, Instant now) {
    return retryDeadLetter(reminderId, now, true);
  }

  public boolean retryDeadLetter(String reminderId, Instant now, boolean requireFutureStart) {
    Criteria criteria = Criteria.where("_id").is(reminderId).and("status").is("dead-lettered");
    if (requireFutureStart) {
      criteria = criteria.and("appointmentStart").gt(Date.from(now));
    }
    Query query = Query.query(criteria);

    Update update =
        new Update()
            .set("status", "scheduled")
            .set("attempts", 0)
            .set("preSendInterruptions", 0)
            .set("dueAt", Date.from(now))
            .set("manualRetryAt", Date.from(now))
            .set("lockedUntil", null)
            .set("completedAt", null)
            .set("updatedAt", Date.from(now));

    return mongo.updateFirst(query, update, COLLECTION).getModifiedCount() == 1;
  }
}
