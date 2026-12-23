package org.shp.notification.app;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import org.bson.Document;
import org.shp.data.mongo.MongoMessaging;
import org.shp.events.CloudEvent;
import org.shp.events.Uuids;
import org.shp.notification.domain.Reminder;
import org.shp.notification.domain.ReminderKind;
import org.shp.notification.infra.QuietHoursSlaBaseline;
import org.shp.notification.infra.ReminderSlaMetrics;
import org.springframework.data.mongodb.core.FindAndModifyOptions;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

/**
 * Reminder use cases (04-db-notification-ml §1.3). The event consumer already runs inside {@code
 * MongoInbox.handleOnce}; this class joins that transaction and is also safe to call directly
 * because the unique {@code (subjectRef, kind)} index makes the writes idempotent.
 */
public final class ReminderService {
  /** The {@code reminders} collection (04-db-notification-ml §1.2). */
  public static final String COLLECTION = "reminders";

  public static final String APPOINTMENT_STATES = "reminder_appointment_states";

  public static final String CONSUMER = "notification";
  public static final String BOOKED_TYPE = "shp.scheduling.appointment-booked.v1";
  public static final String NO_SHOW_SCORED_TYPE = "shp.ml.no-show-scored.v1";
  public static final String CANCELLED_TYPE = "shp.scheduling.appointment-cancelled.v1";
  public static final String RESCHEDULED_TYPE = "shp.scheduling.appointment-rescheduled.v1";
  public static final String DOCUMENT_RELEASED_TYPE = "shp.document.document-released.v1";
  public static final String PATIENT_MERGED_TYPE = "shp.clinical.patient-merged.v1";

  /** Collections that hold a patient id owned by this service (04-db-notification-ml §1.2). */
  public static final String PREFERENCES = "preferences";

  public static final String DEVICE_TOKENS = "device_tokens";

  private static final Duration T_24H = Duration.ofHours(24);
  private static final Duration T_6H = Duration.ofHours(6);
  private static final Duration T_2H = Duration.ofHours(2);

  private final MongoTemplate mongo;
  private final TransactionTemplate tx;
  private final Clock clock;
  private final ReminderSlaMetrics slaMetrics;

  public ReminderService(MongoTemplate mongo, TransactionTemplate tx, Clock clock) {
    this(mongo, tx, clock, null);
  }

  public ReminderService(
      MongoTemplate mongo, TransactionTemplate tx, Clock clock, ReminderSlaMetrics slaMetrics) {
    this.mongo = mongo;
    this.tx = tx;
    this.clock = clock;
    this.slaMetrics = slaMetrics;
  }

  /**
   * E1 {@code appointment-booked}: a booking confirmation immediately, then the t-24h and t-2h
   * reminders when their milestone is still ahead. A past milestone is skipped (§1.3).
   */
  public void onBooked(CloudEvent event) {
    JsonNode data = event.data();
    Instant now = clock.instant();

    saveNew(
        bookingReminders(
            subjectRef(text(data, "appointmentId")),
            text(data, "patientId"),
            instant(data, "start"),
            now),
        optionalMetadata(data));
  }

  /** E2: Cancel outstanding reminders and schedule one cancellation notice. */
  public void onCancelled(CloudEvent event) {
    JsonNode data = event.data();
    String subjectRef = subjectRef(text(data, "appointmentId"));
    String patientId = text(data, "patientId");
    Instant appointmentStart = instant(data, "start");
    Instant now = clock.instant();

    List<String> missedKinds =
        MongoMessaging.inTransaction(
            tx,
            () -> {
              recordClosedAppointment(subjectRef, "cancelled", now);
              List<String> missed =
                  cancelOutstanding(subjectRef, now, true, "appointment-cancelled");
              saveNew(
                  List.of(
                      reminder(
                          subjectRef,
                          patientId,
                          ReminderKind.CANCELLATION,
                          appointmentStart,
                          now,
                          now)),
                  optionalMetadata(data));
              return missed;
            });
    recordMissedSla(missedKinds);
  }

  /**
   * E3: Retire old reminders and create the replacement appointment's confirmation and future
   * milestones as one transactional operation.
   */
  public void onRescheduled(CloudEvent event) {
    JsonNode data = event.data();
    String oldSubject = subjectRef(text(data, "oldAppointmentId"));
    String newSubject = subjectRef(text(data, "newAppointmentId"));
    String patientId = text(data, "patientId");
    Instant oldStart = instant(data, "oldStart");
    Instant newStart = instant(data, "newStart");
    Instant now = clock.instant();

    if (oldSubject.equals(newSubject)) {
      throw new IllegalArgumentException("Reschedule requires different appointment IDs");
    }

    List<String> missedKinds =
        MongoMessaging.inTransaction(
            tx,
            () -> {
              recordClosedAppointment(oldSubject, "rescheduled", now);
              List<String> missed =
                  cancelOutstanding(oldSubject, now, false, "appointment-rescheduled");
              saveNew(
                  bookingReminders(newSubject, patientId, newStart, now), optionalMetadata(data));

              mongo.updateFirst(
                  Query.query(
                      Criteria.where("subjectRef")
                          .is(newSubject)
                          .and("kind")
                          .is(ReminderKind.BOOKING_CONFIRMATION.value())
                          .and("status")
                          .is(Reminder.STATUS_SCHEDULED)),
                  new Update()
                      .set("noticeType", "reschedule")
                      .set("previousStart", Date.from(oldStart)),
                  COLLECTION);

              return missed;
            });
    recordMissedSla(missedKinds);
  }

  /**
   * Increments missed-SLA counters only after the outermost transaction commits, so a rolled-back
   * and retried inbox event is never double-counted. Increments directly when no transaction is
   * active. A process crash between MongoDB commit and the after-commit callback may lose one
   * metric count; no reconciliation job is maintained.
   */
  private void recordMissedSla(List<String> missedKinds) {
    if (slaMetrics == null || missedKinds == null || missedKinds.isEmpty()) {
      return;
    }
    List<String> snapshot = List.copyOf(missedKinds);
    Runnable increment =
        () -> {
          for (String kind : snapshot) {
            slaMetrics.recordSla(kind, "missed");
          }
        };
    if (TransactionSynchronizationManager.isSynchronizationActive()
        && TransactionSynchronizationManager.isActualTransactionActive()) {
      TransactionSynchronizationManager.registerSynchronization(
          new TransactionSynchronization() {
            @Override
            public void afterCommit() {
              increment.run();
            }
          });
    } else {
      increment.run();
    }
  }

  private List<Reminder> bookingReminders(
      String subjectRef, String patientId, Instant appointmentStart, Instant now) {
    List<Reminder> reminders = new ArrayList<>();

    reminders.add(
        reminder(
            subjectRef, patientId, ReminderKind.BOOKING_CONFIRMATION, appointmentStart, now, now));

    addIfFuture(
        reminders,
        subjectRef,
        patientId,
        ReminderKind.T_24H,
        appointmentStart,
        appointmentStart.minus(T_24H),
        now);

    addIfFuture(
        reminders,
        subjectRef,
        patientId,
        ReminderKind.T_2H,
        appointmentStart,
        appointmentStart.minus(T_2H),
        now);

    return reminders;
  }

  private void recordClosedAppointment(String subjectRef, String state, Instant now) {
    Query query = Query.query(Criteria.where("_id").is(subjectRef));
    Update update = new Update().set("state", state).set("updatedAt", Date.from(now));

    mongo.upsert(query, update, APPOINTMENT_STATES);
  }

  private List<String> cancelOutstanding(
      String subjectRef, Instant now, boolean preserveCancellationNotice, String cancelReason) {
    Date slaCutoff =
        Date.from(now.minus(org.shp.notification.infra.MongoReminderWorkQueue.SLA_WINDOW));

    // Quiet hours move the SLA deadline even when no worker has claimed the reminder yet.
    new QuietHoursSlaBaseline(mongo).freezeDue(Criteria.where("subjectRef").is(subjectRef), now);

    // 1. Classify eligible not-in-flight reminders: before the 5-minute SLA deadline -> excluded;
    //    at or past the deadline with slaOutcome absent -> missed (counted once after tx commit).
    Criteria notInFlight =
        new Criteria()
            .orOperator(
                Criteria.where("status").is("scheduled"),
                Criteria.where("status").is("sending").and("sendStartedAt").is(null));
    Criteria withinSla =
        new Criteria()
            .orOperator(
                Criteria.where("slaScheduledAt").gt(slaCutoff),
                Criteria.where("slaScheduledAt").exists(false).and("scheduledAt").gt(slaCutoff),
                Criteria.where("slaScheduledAt")
                    .exists(false)
                    .and("scheduledAt")
                    .exists(false)
                    .and("dueAt")
                    .gt(slaCutoff));
    Criteria pastSla =
        new Criteria()
            .orOperator(
                Criteria.where("slaScheduledAt").lte(slaCutoff),
                Criteria.where("slaScheduledAt").exists(false).and("scheduledAt").lte(slaCutoff),
                Criteria.where("slaScheduledAt")
                    .exists(false)
                    .and("scheduledAt")
                    .exists(false)
                    .and("dueAt")
                    .lte(slaCutoff));

    Query cancelQuery =
        Query.query(
            new Criteria().andOperator(Criteria.where("subjectRef").is(subjectRef), notInFlight));
    Query excludeSlaQuery =
        Query.query(
            new Criteria()
                .andOperator(
                    Criteria.where("subjectRef").is(subjectRef),
                    notInFlight,
                    Criteria.where("slaOutcome").exists(false),
                    withinSla));
    Query missedSlaQuery =
        Query.query(
            new Criteria()
                .andOperator(
                    Criteria.where("subjectRef").is(subjectRef),
                    notInFlight,
                    Criteria.where("slaOutcome").exists(false),
                    pastSla));
    Query inFlightQuery =
        Query.query(
            Criteria.where("subjectRef")
                .is(subjectRef)
                .and("status")
                .is("sending")
                .and("sendStartedAt")
                .ne(null));

    if (preserveCancellationNotice) {
      Criteria notCancelNotice = Criteria.where("kind").ne(ReminderKind.CANCELLATION.value());
      cancelQuery.addCriteria(notCancelNotice);
      excludeSlaQuery.addCriteria(notCancelNotice);
      missedSlaQuery.addCriteria(notCancelNotice);
      inFlightQuery.addCriteria(notCancelNotice);
    }

    mongo.updateMulti(
        excludeSlaQuery,
        new Update().set("slaOutcome", "excluded").set("slaEvaluatedAt", Date.from(now)),
        COLLECTION);

    Update cancelAndMiss =
        new Update()
            .set("status", "cancelled")
            .set("cancelReason", cancelReason)
            .set("cancelRequestedAt", Date.from(now))
            .set("lockedUntil", null)
            .set("updatedAt", Date.from(now))
            .set("completedAt", Date.from(now))
            .set("slaOutcome", "missed")
            .set("slaEvaluatedAt", Date.from(now));
    List<String> missedKinds = new ArrayList<>();
    while (true) {
      Document missed =
          mongo.findAndModify(
              missedSlaQuery,
              cancelAndMiss,
              FindAndModifyOptions.options().returnNew(true),
              Document.class,
              COLLECTION);
      if (missed == null) {
        break;
      }
      missedKinds.add(missed.getString("kind"));
    }

    Update cancelUpdate =
        new Update()
            .set("status", "cancelled")
            .set("cancelReason", cancelReason)
            .set("cancelRequestedAt", Date.from(now))
            .set("lockedUntil", null)
            .set("updatedAt", Date.from(now))
            .set("completedAt", Date.from(now));

    mongo.updateMulti(cancelQuery, cancelUpdate, COLLECTION);

    // 2. Preserve in-flight provider sends (sendStartedAt != null) so the worker can still persist
    //    the truthful delivery outcome; mark cancelRequestedAt so a failed send does not retry.
    Update markInFlight =
        new Update()
            .set("cancelRequestedAt", Date.from(now))
            .set("cancelReason", cancelReason)
            .set("updatedAt", Date.from(now));

    mongo.updateMulti(inFlightQuery, markInFlight, COLLECTION);
    return missedKinds;
  }

  /**
   * E10 {@code no-show-scored}: a t-6h-risk reminder only when {@code highRisk} and {@code start -
   * 6h} is still in the future. Without this event the booking reminders above are unaffected
   * (AC-15.1).
   */
  public void onNoShowScored(CloudEvent event) {
    JsonNode data = event.data();
    if (!data.get("highRisk").asBoolean()) {
      return;
    }
    Instant appointmentStart = instant(data, "start");
    Instant dueAt = appointmentStart.minus(T_6H);
    Instant now = clock.instant();
    if (!dueAt.isAfter(now)) {
      return;
    }
    saveNew(
        List.of(
            reminder(
                subjectRef(text(data, "appointmentId")),
                text(data, "patientId"),
                ReminderKind.T_6H_RISK,
                appointmentStart,
                dueAt,
                now)));
  }

  /**
   * E9 {@code document-released}: one {@code result-available} reminder due now. The reminder
   * carries no document type and no result detail; the message text is generic (13-events E9).
   */
  public void onDocumentReleased(CloudEvent event) {
    JsonNode data = event.data();
    String documentId = text(data, "documentId");
    Instant now = clock.instant();
    saveNew(
        List.of(
            reminder(
                "DocumentReference/" + documentId,
                text(data, "patientId"),
                ReminderKind.RESULT_AVAILABLE,
                null,
                now,
                now)));
  }

  /**
   * E7 {@code patient-merged}: replace the source patient id with the target id in this service's
   * own data. Idempotent: a second run matches nothing. A preference document is keyed by the
   * patient id. When only the source has one, it moves to the target. When both have one, the more
   * restrictive result is kept: a channel either profile left out stays out of the target, and the
   * target keeps its other settings (locale, quiet hours, channel order). The source document is
   * removed in the same transaction, so a later delivery finds nothing to merge.
   */
  public void onPatientMerged(CloudEvent event) {
    JsonNode data = event.data();
    String source = text(data, "sourcePatientId");
    String target = text(data, "targetPatientId");
    if (source.equals(target)) {
      return;
    }
    Instant now = clock.instant();
    MongoMessaging.inTransaction(
        tx,
        () -> {
          mongo.updateMulti(
              Query.query(Criteria.where("patientId").is(source)),
              new Update().set("patientId", target).set("updatedAt", date(now)),
              COLLECTION);
          mongo.updateMulti(
              Query.query(Criteria.where("ownerRef").is("Patient/" + source)),
              new Update().set("ownerRef", "Patient/" + target),
              DEVICE_TOKENS);
          Document sourcePreferences = mongo.findById(source, Document.class, PREFERENCES);
          if (sourcePreferences != null) {
            Document targetPreferences = mongo.findById(target, Document.class, PREFERENCES);
            if (targetPreferences == null) {
              sourcePreferences.put("_id", target);
              mongo.insert(sourcePreferences, PREFERENCES);
            } else {
              keepRestrictiveChannels(target, sourcePreferences, targetPreferences, now);
            }
            mongo.remove(Query.query(Criteria.where("_id").is(source)), PREFERENCES);
          }
          return null;
        });
  }

  /**
   * Narrow the target's channels to those the source also allows, in the target's order. The domain
   * requires at least one channel, so when the two profiles share none the target keeps its own
   * channels rather than storing an invalid document.
   */
  private void keepRestrictiveChannels(
      String target, Document sourcePreferences, Document targetPreferences, Instant now) {
    List<String> sourceChannels = sourcePreferences.getList("channels", String.class);
    List<String> targetChannels = targetPreferences.getList("channels", String.class);
    if (sourceChannels == null || targetChannels == null) {
      if (sourceChannels != null) {
        updatePreferenceChannels(target, sourceChannels, now);
      }
      return;
    }
    List<String> kept = targetChannels.stream().filter(sourceChannels::contains).toList();
    if (!kept.isEmpty() && !kept.equals(targetChannels)) {
      updatePreferenceChannels(target, kept, now);
    }
  }

  private void updatePreferenceChannels(String target, List<String> channels, Instant now) {
    mongo.updateFirst(
        Query.query(Criteria.where("_id").is(target)),
        new Update().set("channels", channels).set("updatedAt", date(now)).inc("version", 1),
        PREFERENCES);
  }

  private void addIfFuture(
      List<Reminder> reminders,
      String subjectRef,
      String patientId,
      ReminderKind kind,
      Instant appointmentStart,
      Instant dueAt,
      Instant now) {
    if (dueAt.isAfter(now)) {
      reminders.add(reminder(subjectRef, patientId, kind, appointmentStart, dueAt, now));
    }
  }

  private Reminder reminder(
      String subjectRef,
      String patientId,
      ReminderKind kind,
      Instant appointmentStart,
      Instant dueAt,
      Instant now) {
    return new Reminder(
        Uuids.v7(clock).toString(),
        subjectRef,
        patientId,
        kind,
        appointmentStart,
        dueAt,
        Reminder.STATUS_SCHEDULED,
        0,
        null,
        List.of(),
        now,
        now,
        null);
  }

  private void saveNew(List<Reminder> candidates) {
    saveNew(candidates, java.util.Map.of());
  }

  /**
   * Insert the milestones that the appointment does not have yet. Checked in the same transaction
   * as the insert; the unique index is the final guard when two deliveries race.
   *
   * <p>Uses {@link #APPOINTMENT_STATES} as the authoritative closed-appointment indicator; an
   * expired reminder ({@code cancelReason = "expired"}) never suppresses later valid milestones.
   */
  private void saveNew(List<Reminder> candidates, java.util.Map<String, String> metadata) {
    if (candidates.isEmpty()) {
      return;
    }
    String subjectRef = candidates.get(0).subjectRef();
    MongoMessaging.inTransaction(
        tx,
        () -> {
          List<Document> stored =
              mongo.find(
                  Query.query(Criteria.where("subjectRef").is(subjectRef)),
                  Document.class,
                  COLLECTION);

          boolean appointmentCancelled =
              mongo.exists(Query.query(Criteria.where("_id").is(subjectRef)), APPOINTMENT_STATES)
                  || stored.stream()
                      .anyMatch(document ->
                          ReminderKind.CANCELLATION.value().equals(document.getString("kind"))
                              || ("cancelled".equals(document.getString("status"))
                                  && !"expired".equals(document.getString("cancelReason"))));

          if (appointmentCancelled
              && candidates.stream()
                  .noneMatch(reminder -> reminder.kind() == ReminderKind.CANCELLATION)) {
            return null;
          }

          Set<String> existing =
              stored.stream()
                  .map(document -> document.getString("kind"))
                  .collect(Collectors.toSet());
          candidates.stream()
              .filter(reminder -> !existing.contains(reminder.kind().value()))
              .forEach(reminder -> {
                Document doc = toDocument(reminder);
                metadata.forEach(doc::append);
                mongo.insert(doc, COLLECTION);
              });
          return null;
        });
  }

  private static java.util.Map<String, String> optionalMetadata(JsonNode data) {
    java.util.Map<String, String> meta = new java.util.LinkedHashMap<>();
    for (String field : List.of("doctorName", "place", "specialty")) {
      JsonNode node = data.get(field);
      if (node != null && node.isString()) {
        String val = node.asString().strip();
        if (!val.isEmpty()) {
          meta.put(field, val);
        }
      }
    }
    return meta;
  }

  private static Document toDocument(Reminder reminder) {
    return new Document("_id", reminder.id())
        .append("subjectRef", reminder.subjectRef())
        .append("patientId", reminder.patientId())
        .append("kind", reminder.kind().value())
        .append("appointmentStart", date(reminder.appointmentStart()))
        .append("dueAt", date(reminder.dueAt()))
        // Immutable original send time: retries move dueAt, the NFR-P8 latency is measured from
        // this one.
        .append("scheduledAt", date(reminder.dueAt()))
        .append("status", reminder.status())
        .append("attempts", reminder.attempts())
        .append("lockedUntil", date(reminder.lockedUntil()))
        .append("deliveries", List.of())
        .append("createdAt", date(reminder.createdAt()))
        .append("updatedAt", date(reminder.updatedAt()))
        .append("completedAt", date(reminder.completedAt()));
  }

  private static Date date(Instant instant) {
    return instant == null ? null : Date.from(instant);
  }

  private static String subjectRef(String appointmentId) {
    return "Appointment/" + appointmentId;
  }

  private static String text(JsonNode data, String field) {
    JsonNode value = data.get(field);
    if (value == null || value.isNull()) {
      throw new IllegalArgumentException("Event data is missing " + field);
    }
    return value.asString();
  }

  private static Instant instant(JsonNode data, String field) {
    return Instant.parse(text(data, field));
  }
}
