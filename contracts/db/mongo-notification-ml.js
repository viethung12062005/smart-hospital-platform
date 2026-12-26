// Initialize the notification and ml databases (docs/03-architecture/detailed-design/04-db-notification-ml.md, ADR-0014).
// Idempotent: re-running is safe. Usage: mongosh "<uri>" contracts/db/mongo-notification-ml.js
function ensureCollection(db, name, validator, options) {
  const exists = db.getCollectionNames().includes(name);
  if (!exists) {
    db.createCollection(name, Object.assign({ validator: validator, validationLevel: "strict" }, options || {}));
  } else if (validator) {
    db.runCommand({ collMod: name, validator: validator, validationLevel: "strict" });
  }
}

function messaging(db) {
  ensureCollection(db, "outbox", { $jsonSchema: { bsonType: "object", required: ["_id", "eventType", "subject", "payload", "occurredAt"],
    properties: { eventType: { bsonType: "string", pattern: "^shp\\.[a-z]+\\.[a-z-]+\\.v[0-9]+$" }, occurredAt: { bsonType: "date" } } } });
  db.outbox.createIndex({ occurredAt: 1 }, { name: "ix_outbox_unpublished", partialFilterExpression: { publishedAt: null } });
  ensureCollection(db, "inbox", { $jsonSchema: { bsonType: "object", required: ["_id", "processedAt"], properties: { processedAt: { bsonType: "date" } } } });
  db.inbox.createIndex({ processedAt: 1 }, { name: "ttl_inbox_14d", expireAfterSeconds: 14 * 24 * 3600 });
}

// ---------------- notification ----------------
const ntf = db.getSiblingDB("notification");
ensureCollection(ntf, "preferences", { $jsonSchema: { bsonType: "object", required: ["_id", "channels", "locale", "updatedAt"], properties: {
  channels: { bsonType: "array", minItems: 1, uniqueItems: true, items: { enum: ["push", "sms", "email"] } },
  locale: { enum: ["vi", "en"] },
  quietStart: { bsonType: "string", pattern: "^([01][0-9]|2[0-3]):[0-5][0-9]$" },
  quietEnd: { bsonType: "string", pattern: "^([01][0-9]|2[0-3]):[0-5][0-9]$" } } } });
ensureCollection(ntf, "device_tokens", { $jsonSchema: { bsonType: "object", required: ["_id", "ownerRef", "platform", "token", "createdAt", "lastSeenAt"], properties: {
  ownerRef: { bsonType: "string", pattern: "^(Patient|Practitioner)/[0-9a-f-]{36}$" }, platform: { enum: ["ios", "android", "web"] } } } });
ntf.device_tokens.createIndex({ token: 1 }, { unique: true });
ntf.device_tokens.createIndex({ ownerRef: 1 });
ensureCollection(ntf, "reminders", { $jsonSchema: { bsonType: "object", required: ["_id", "subjectRef", "patientId", "kind", "dueAt", "status", "attempts", "createdAt", "updatedAt"], properties: {
  subjectRef: { bsonType: "string", pattern: "^(Appointment|DocumentReference)/[0-9a-f-]{36}$" },
  kind: { enum: ["booking-confirmation", "t-24h", "t-6h-risk", "t-2h", "cancellation", "result-available"] },
  status: { enum: ["scheduled", "sending", "sent", "cancelled", "dead-lettered", "not-deliverable"] },
  attempts: { bsonType: "int", minimum: 0, maximum: 5 },
  dueAt: { bsonType: "date" },
  deliveries: { bsonType: "array", maxItems: 15, items: { bsonType: "object", required: ["attemptNo", "channel", "outcome", "attemptedAt"], properties: {
    channel: { enum: ["push", "sms", "email"] }, outcome: { enum: ["accepted", "failed-transient", "failed-permanent"] } } } } } } });
ntf.reminders.createIndex({ subjectRef: 1, kind: 1 }, { unique: true, name: "ux_reminder_once" });
ntf.reminders.createIndex({ dueAt: 1 }, { name: "ix_reminder_due", partialFilterExpression: { status: "scheduled" } });
ntf.reminders.createIndex({ lockedUntil: 1 }, { name: "ix_reminder_stuck", partialFilterExpression: { status: "sending" } });
ntf.reminders.createIndex({ subjectRef: 1 }, { name: "ix_reminder_subject" });
ntf.reminders.createIndex({ completedAt: 1 }, { name: "ttl_reminder_90d", expireAfterSeconds: 90 * 24 * 3600 });
messaging(ntf);

// ---------------- ml ----------------
const ml = db.getSiblingDB("ml");
ensureCollection(ml, "patient_stats", { $jsonSchema: { bsonType: "object", required: ["_id"], properties: {
  bookedTotal: { bsonType: "int", minimum: 0 }, noshowTotal: { bsonType: "int", minimum: 0 },
  fulfilledTotal: { bsonType: "int", minimum: 0 }, lateCancelTotal: { bsonType: "int", minimum: 0 } } } });
ensureCollection(ml, "appointment_facts", { $jsonSchema: { bsonType: "object", required: ["_id", "patientId", "practitionerId", "specialty", "channel", "ageBand", "bookedAt", "startAt", "outcome"], properties: {
  ageBand: { bsonType: "string", pattern: "^([0-9]{1,3}-[0-9]{1,3}|unknown)$" },
  channel: { enum: ["web", "chatbot", "staff"] },
  outcome: { enum: ["pending", "fulfilled", "noshow", "cancelled"] },
  bookedAt: { bsonType: "date" }, startAt: { bsonType: "date" } } } });
ml.appointment_facts.createIndex({ startAt: 1 });
ml.appointment_facts.createIndex({ patientId: 1, startAt: -1 });
// One document per appointment, written by both the booking and an early end so concurrent handling raises a write
// conflict (ML-06). newAppointmentId links a rescheduled appointment (E3) to its replacement. A document with
// _id "merged:<source patientId>" keeps the target patientId of a merge (E7). No patient name or contact data; no expiry.
ensureCollection(ml, "appointment_state", { $jsonSchema: { bsonType: "object", required: ["_id"], properties: {
  _id: { bsonType: "string" }, booked: { bsonType: "bool" }, patientId: { bsonType: "string" },
  outcome: { enum: ["fulfilled", "noshow", "cancelled"] }, outcomeAt: { bsonType: "date" },
  version: { bsonType: ["int", "long"], minimum: 0 },
  newAppointmentId: { bsonType: "string" } } } });
ml.appointment_state.createIndex({ patientId: 1 }, { sparse: true });
// AI-processing consent projected from E13 (AC-CS.1). No document means not granted; the training export reads only aiProcessing: true.
ensureCollection(ml, "patient_consents", { $jsonSchema: { bsonType: "object", required: ["_id", "aiProcessing", "version", "termsVersion", "recordedAt"], properties: {
  _id: { bsonType: "string" }, aiProcessing: { bsonType: "bool" }, version: { bsonType: ["int", "long"], minimum: 1 },
  termsVersion: { bsonType: "string" }, recordedAt: { bsonType: "date" } } } });
ml.patient_consents.createIndex({ aiProcessing: 1 });
// predictions: time-series if the engine supports it (MongoDB 5+; Cosmos vCore: verify when building UAT), otherwise a regular collection.
// The validator keeps a probability where it belongs (ML-11): score in [0, 1], and the identity fields always present.
const predictionValidator = { $jsonSchema: { bsonType: "object", required: ["appointmentId", "score", "predictedAt", "modelVersion"], properties: {
  appointmentId: { bsonType: "string" },
  modelVersion: { bsonType: "string" },
  predictedAt: { bsonType: "date" },
  score: { bsonType: ["double", "int", "decimal"], minimum: 0, maximum: 1 } } } };
if (!ml.getCollectionNames().includes("predictions")) {
  try {
    ml.createCollection("predictions", { timeseries: { timeField: "predictedAt", metaField: "modelVersion", granularity: "minutes" }, expireAfterSeconds: 400 * 24 * 3600, validator: predictionValidator });
    print("ml.predictions: time-series collection");
  } catch (e) {
    ml.createCollection("predictions", { validator: predictionValidator });
    // The name must match shp_ml/store.py (ensure_schema) — MongoDB reports error 85 when the same key already exists under another name.
    ml.predictions.createIndex({ predictedAt: 1 }, { name: "ttl_predictedAt", expireAfterSeconds: 400 * 24 * 3600 });
    print("ml.predictions: regular collection (" + e.codeName + ")");
  }
} else {
  // Re-runs must apply the validator to a collection created before it existed.
  try { ml.runCommand({ collMod: "predictions", validator: predictionValidator, validationLevel: "moderate" }); } catch (e) { print("ml.predictions: collMod skipped (" + e.codeName + ")"); }
}
ml.predictions.createIndex({ modelVersion: 1, predictedAt: 1 });
ml.predictions.createIndex({ appointmentId: 1 });
messaging(ml);
print("OK notification + ml");
