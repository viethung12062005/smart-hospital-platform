# 04 — DB design: notification and ML (MongoDB 8 / Cosmos DB for MongoDB vCore)

> Per [ADR-0014](../adr/0014-database-per-service-review.md) (replaces the previous PostgreSQL design). Two separate databases `notification` and `ml`
> on the same MongoDB cluster as clinical/document/ai; each service has a user with permissions only on its own database, with no cross-access.
> notification is implemented in Java (Spring Data MongoDB), ml in Python (pymongo) — [ADR-0015](../adr/0015-java-for-all-services.md). Initialization script: [§3](#3-initialization-and-verification-script).

Common conventions (same as [03](03-db-clinical-document.md)): `_id` is a UUIDv7 string; times are UTC `Date`; every business write + `outbox` is in
**one transaction**; `inbox` has `_id = "<consumer>|<messageId>"` and a 14-day TTL.

## 1. Notification

### 1.1 Principles
- **Do not store PII**: do not store phone numbers/emails. At send time, the worker calls clinical's internal API to get contact information
  ([09-api-clinical.md](09-api-clinical.md) §4) and keeps it only in memory.
- Each reminder is **one document**; delivery attempts are **embedded** in the document (max 5 attempts × ≤ 3 channels, no unbounded growth).
- Fetch work with an **atomic `findOneAndUpdate`** (replacing `FOR UPDATE SKIP LOCKED`): two workers never take the same reminder;
  `lockedUntil` allows reclaim when a worker dies mid-way. Cancelling a reminder = updating one document.
- Prevent duplicates with a **unique index** `(subjectRef, kind)`; auto-clean completed reminders with a **TTL index** (90 days).

### 1.2 Collections

| Collection | Document | Index |
|---|---|---|
| `preferences` | `_id` = patientId; `version` (integer, optimistic concurrency); `channels` (ordered array ⊂ `push`,`sms`,`email`, ≥ 1); `locale` `vi`\|`en`; `quietStart`, `quietEnd` (`HH:mm` strings, optional); `updatedAt` | `_id` |
| `device_tokens` | `_id`; `ownerRef` (`Patient/{id}`\|`Practitioner/{id}`); `platform` `ios`\|`android`\|`web`; `token`; `createdAt`, `lastSeenAt` | unique `{token:1}`; `{ownerRef:1}` |
| `reminders` | see below | see below |
| `inbox`, `outbox` | as in [03](03-db-clinical-document.md) §2.7 (no `idempotency_keys`: no API requires a key) | as in 03 §2.7 |

`reminders`:
```json
{
  "_id": "0192f8a4-...", "subjectRef": "Appointment/0192...", "patientId": "0192...",
  "kind": "t-24h",                       // booking-confirmation | t-24h | t-6h-risk | t-2h | cancellation | result-available
  "appointmentStart": ISODate("2026-12-03T01:15:00Z"),   // null with result-available
  "dueAt": ISODate("2026-12-02T01:15:00Z"),         // next attempt; a retry moves it by the backoff
  "scheduledAt": ISODate("2026-12-02T01:15:00Z"),   // original send time, set once; NFR-P8 latency is measured from it
  "slaScheduledAt": ISODate("2026-12-02T01:15:00Z"),// quiet-hours-adjusted SLA baseline (set once from original milestone)
  "slaOutcome": "met",                   // met | missed | excluded; set once atomically for NFR-P8 counting
  "status": "scheduled",                 // scheduled | sending | sent | cancelled | dead-lettered | not-deliverable
  "undeliverableReason": null,           // missing-email | invalid-email | contact-not-found | channel-disabled | no-permitted-destination
  "cancelReason": null,                  // appointment-cancelled | appointment-rescheduled | appointment-closed | appointment-moved | expired
  "cancelRequestedAt": null,             // set if appointment closed while sendStartedAt was in flight
  "manualRetryAt": null,                 // timestamp of latest N7 operator retry
  "quietHoursDeferrals": 0,              // operational deferrals count
  "attempts": 0, "lockedUntil": null,
  "sendStartedAt": null,                 // set before each provider call, cleared when its result is known
  "sendChannel": "push",                 // channel of the latest provider call
  "unknownOutcomes": 0,                  // unknown provider outcomes or claims expired with sendStartedAt set; absent until the first one
  "unknownChannel": "push",              // set when a push outcome was unknown; absent otherwise
  "preSendInterruptions": 0,             // claims expired with no provider call in progress; absent until the first one
  "deliveries": [ { "attemptNo": 1, "channel": "push", "provider": "push", "outcome": "accepted",
                    "providerMessageId": "...", "errorCode": null, "latencyMs": 120, "attemptedAt": ISODate("...") } ],
  "createdAt": ISODate("..."), "updatedAt": ISODate("..."), "completedAt": null
}
```

`deliveries[].provider` currently stores the **channel name** (`push`, `sms`, `email`): the sender fills `channel` and
`provider` from the same channel adapter, because real provider adapters and their provider-specific identifiers arrive with
NTF-12. The field stays separate so a later adapter can record the concrete provider without a schema change.

| Index | Purpose |
|---|---|
| unique `{subjectRef:1, kind:1}` | repeated events do not create duplicate reminders |
| `{dueAt:1}` **partial** `{status:"scheduled"}` | fetching due work scans only waiting reminders |
| `{lockedUntil:1}` **partial** `{status:"sending"}` | reclaim stuck reminders |
| `{subjectRef:1}` | cancel by appointment |
| **TTL** `{completedAt:1}` `expireAfterSeconds: 7776000` (90 days) | auto-clean `sent`/`cancelled`/`dead-lettered` reminders (`completedAt` is set only at completion) |

The validator (`$jsonSchema`) requires `subjectRef`, `patientId`, `kind` ∈ list, `status` ∈ list, `attempts` 0..5, `dueAt` of type `date`.

### 1.3 Main operations

| Operation | How |
|---|---|
| Receive `appointment-booked` | Transaction: `insert inbox` (duplicate key → skip the whole event) → `insertMany` reminders `booking-confirmation` (due immediately), `t-24h`, `t-2h`, `ordered:false`; duplicate key errors (11000) for individual reminders are ignored; milestones already in the past are skipped |
| `no-show-scored` with `highRisk` | add a `t-6h-risk` reminder (duplicate → skip) |
| `appointment-cancelled` | `updateMany({subjectRef, status:"scheduled"}, {$set:{status:"cancelled", completedAt:now}})` + add a `cancellation` reminder (AC-07.1) |
| `appointment-rescheduled` | cancel reminders for the old appointment, create reminders for the new appointment (one event, one combined notification) |
| `document-released` | add a `result-available` reminder |
| **Fetch work** (loop, multiple replicas) | `findOneAndUpdate({status:"scheduled", dueAt:{$lte:now}, attempts:{$lt:5}}, {$set:{status:"sending", lockedUntil:now+2m}, $inc:{attempts:1}}, {sort:{dueAt:1}, returnDocument:"after"})`; repeat until no work remains or a batch of 100 is reached. A reminder whose `attempts` already reached 5 is never claimed again |
| Reclaim stuck reminders (every minute) | Expired claims (`status:"sending"`, `lockedUntil < now`), in this order: (1) `sendStartedAt` set and `unknownOutcomes ≥ 1` → `status:"dead-lettered"`, `$inc unknownOutcomes`; (2) `sendStartedAt` set and `attempts ≥ 5` → `dead-lettered`, `$inc unknownOutcomes`; (3) no `sendStartedAt` and `preSendInterruptions ≥ 19` → `dead-lettered`, `$inc preSendInterruptions` (endless-loop guard: the 20th interruption); (4) `sendStartedAt` set → `scheduled`, `$inc unknownOutcomes`, and `unknownChannel:"push"` when `sendChannel` is `push`; (5) no `sendStartedAt` → `scheduled`, `$inc attempts -1` (the attempt is given back), `$inc preSendInterruptions`. Every branch clears `lockedUntil`; (1), (2) and (4) also clear `sendStartedAt`; dead-lettering sets `completedAt` and counts in the pending dead-letter gauge. So an interruption before a send does not use up the 5 attempts, and repeated interruptions after provider acceptance give at most one duplicate (AC-07.2). N7 manual retry resets `attempts` and `preSendInterruptions` |
| Start / end a provider call | first the adapter does all work that cannot reach the provider (FCM: access token and request; SMTP: MIME message); a failure there is definite and sets no marker. Then, before each call, `$set sendStartedAt:now, sendChannel`; after a definite failure `$set sendStartedAt:null`; both conditional on `status:"sending"`, same `attempts` and unexpired `lockedUntil`. A worker whose condition does not match does not send |
| Send succeeded | `$push deliveries`, `status:"sent"`, `completedAt:now`, `sendStartedAt:null` (condition `status:"sending"`, same `attempts` and `lockedUntil` so a just-cancelled reminder is not overwritten and a stale worker cannot persist over a reclaim) |
| Definite transient failure | try the next channel in `channels`; no channel accepted → `status:"scheduled"`, `dueAt = now + backoff` (`attempts` 1 → 1 min, 2 → 5 min, 3 → 15 min, 4 → 60 min) |
| Exhausted 5 attempts, or a permanent error with no channel left | `status:"dead-lettered"`, `completedAt:now`, metric + alert (OBS-03). Permanent errors are `invalid-number`, `invalid-recipient` and `unregistered-token`; any other error code is retryable |

An unknown provider outcome (including timeout, FCM `UNAVAILABLE` or an unclassified exception) counts in `unknownOutcomes`. At most 2 sends of one reminder may end possibly accepted, so at most one automatic duplicate can occur: the second unknown outcome dead-letters and raises the existing alert. The same counter covers interrupted sends. Because SMTP does not provide server-side idempotency, delivery is **at-least-once** (not exactly-once) if the mail server accepts a message and the worker stops before persisting `status: "sent"`.

After an unknown **push** outcome the one remaining send goes to the **email** fallback when email is usable: allowed by the patient's preferences, an address exists, and no earlier delivery rejected that address permanently. The worker first persists `$inc unknownOutcomes`, `unknownChannel:"push"`, `sendStartedAt:null` (same ownership condition) and then calls email in the same claim; if it stops in between, or email rejects explicitly, the next claim starts at email and does not call push. Channels after email in the preference order still follow an explicit email rejection. A permanently rejected email address makes email unusable, so push is retried. Without a usable email, push is retried with the normal backoff. After an unknown outcome on another channel the reminder is retried with the normal backoff. Explicit rejections and failures known to occur before sending use the normal retry and fallback rules. For SMTP, a failed connection (including a rejected greeting) and a well-formed 4xx or 5xx reply (the code followed by a space, a hyphen or the end of the line; multiline replies complete) to a command or to the message data are definite and retryable (`provider-error`); message data without such a reply and without acceptance is unknown. An unknown outcome that ends the fifth attempt dead-letters. A manual N7 retry is an operator decision outside the automatic bound and retains `unknownOutcomes`.

**Push transport** ([ADR-0020](../adr/0020-fcm-http-v1-without-retries.md)): one push send call makes at most one FCM HTTP v1 `messages:send` request. There is no retry on 503, no redirect is followed and nothing is replayed after a credential refresh, so the bound above also holds per request made by this service. The adapter waits at most 5 s for the connection and 10 s for the whole exchange. The message carries the device token and the notification title and body. Live delivery against real FCM is not yet verified.

| FCM result | Classification | Error code |
|---|---|---|
| 200 with a message `name` | accepted | — |
| 400, 401, 403, 404 or 429 with a readable Google error, FCM code `UNREGISTERED` or `INVALID_ARGUMENT` | definite, permanent | `invalid-recipient` |
| any other readable Google error with 400, 401, 403, 404 or 429 | definite, retryable | `provider-error` |
| access token cannot be obtained, or the connection cannot be opened (refused, connect timeout): no request was sent | definite, retryable | `provider-error` |
| timeout, connection lost after sending, 5xx, any status whose error is `INTERNAL`, `UNAVAILABLE`, `UNKNOWN` or `DEADLINE_EXCEEDED`, redirect or other status, unreadable or unexpected response | unknown | `provider-error` |

## 2. ML

### 2.1 Principles
- ML **builds its own data** from events (`appointment-booked`, `appointment-status-changed`, `appointment-cancelled`), and does not read other services' DBs.
- **Online** data (prediction serving, monitoring) is in MongoDB; the **training set** is an immutable **Parquet** snapshot on Blob, with the content hash
  recorded in MLflow ([16-mlops.md](16-mlops.md) §2). Actual drift/AUC is computed with **pandas/DuckDB** (Python) on Parquet.
- No PII: only IDs and the 10-year age band (`ageBand`) that scheduling puts into the event.

### 2.2 Collections

| Collection | Document | Index / note |
|---|---|---|
| `patient_stats` | `_id` = patientId; `bookedTotal`, `fulfilledTotal`, `noshowTotal`, `lateCancelTotal`; `lastNoshowAt`, `lastVisitAt`, `updatedAt` | updated atomically with `$inc`/`$max` and `upsert` — no lock needed |
| `appointment_facts` | `_id` = appointmentId; `patientId`, `practitionerId`, `specialty`, `channel`, `ageBand` (`^\d{1,3}-\d{1,3}$` or `unknown`), `bookedAt`, `startAt`, `outcome` (`pending`\|`fulfilled`\|`noshow`\|`cancelled`), `outcomeAt` | `{startAt:1}`; `{patientId:1, startAt:-1}`; validator for `ageBand`, `outcome` |
| `appointment_state` | `_id` = appointmentId; `booked` (bool, set when E1 or the new appointment of E3 arrives); `patientId`, `outcome` (`fulfilled`\|`noshow`\|`cancelled`), `outcomeAt` (date), `version` (int ≥ 0; 0 for E3 old appointment) — set when an end arrives before the booking; `newAppointmentId` — set by E3 on the old appointment, booked or not; when an appointment is recorded after its reschedule, `channel` and `ageBand` are copied along these links, and a pending replacement with a future start is scored again only if they differ from what it had (under the same model version the stored prediction is overwritten; an E10 event that was already sent is not withdrawn); like every scoring, this re-score uses the patient history known at that moment. E7 also writes one document with `_id` = `merged:<sourcePatientId>` and `patientId` = target, so that E1, E2, E3 and E5 delivered after the merge are recorded under the target; no patient name or contact data; no expiry | sparse `{patientId:1}` (for E7 patient merge); validator on `_id`, `booked`, `patientId`, `outcome`, `outcomeAt`, `version`, `newAppointmentId` |
| `patient_consents` | `_id` = patientId; `aiProcessing` (bool), `version` (int ≥ 1), `termsVersion`, `recordedAt` — projection of E13; absence of a document means **not granted** | `{aiProcessing:1}`; validator; the training export reads only patients with `aiProcessing: true` |
| `predictions` | `appointmentId`, `modelName`, `modelVersion`, `score` 0..1, `threshold` 0..1, `highRisk`, `features` (features used — traceability AC-15.2), `predictedAt`, `latencyMs` | **time-series collection** (`timeField: predictedAt`, `metaField: modelVersion`, `granularity: minutes`) if Cosmos DB vCore supports it; otherwise: regular collection + `{modelVersion:1, predictedAt:1}` + unique `{appointmentId:1}`. TTL 400 days |
| `inbox`, `outbox` | as in [03](03-db-clinical-document.md) §2.7 (no `idempotency_keys`) | as in 03 §2.7 |

Training snapshot export: the retraining job writes the non-pending `appointment_facts` of patients with `aiProcessing: true` within the training window to `datasets/no-show/<yyyy-MM-dd>/<sha256>.parquet`.
Training rebuilds the features by replaying the history as of each booking (`training_frame`). It does not read `predictions.features`, which holds the features used at scoring time and, after a re-score, can include history learned after the booking.

Known limits of event-order handling: sequential merges cannot produce a merge reversal, because clinical refuses to merge a record that is already merged (`PatientMergeService.java`); that check runs before the transaction, so two concurrent opposite merges are not excluded by it, and the consumer does not order merges by `mergedAt`. A first score computed from placeholder `channel` / `ageBand` values can be high risk and leave its reminder scheduled; it only sends one extra reminder. An appointment whose start time is already in the past is not scored again when a late booking supplies its original `channel` and `ageBand`.

### 2.3 No-show model features

| Feature | Source | Type |
|---|---|---|
| `lead_time_days` | `startAt - bookedAt` | numeric |
| `start_hour`, `weekday` | `startAt` (VN time) | categorical |
| `specialty`, `channel`, `age_band` | `appointment_facts` | categorical |
| `prior_booked`, `prior_noshow`, `prior_late_cancel` | `patient_stats` at prediction time | numeric |
| `noshow_rate_smoothed` | `(prior_noshow + 1) / (prior_booked + 5)` | numeric |
| `days_since_last_noshow` | `patient_stats.lastNoshowAt` (none → 9999) | numeric |
| `is_first_visit` | `prior_booked = 0` | bool |

Split train/validation by **time** (no shuffling) to avoid future information leakage.

### 2.4 Main operations

| Event | Processing (one transaction) |
|---|---|
| `appointment-booked` | `insert appointment_facts`; read `patient_stats`; compute features; run the model (LightGBM in-process); `insert predictions`; `insert outbox` `shp.ml.no-show-scored.v1` |
| `appointment-status-changed` (`fulfilled`/`noshow`) | update `outcome`; `$inc` `patient_stats` |
| `appointment-cancelled` | `outcome = cancelled`; for a late cancellation (< 24 hours) `$inc lateCancelTotal` |

## 3. Initialization and verification script

Script: [`contracts/db/mongo-notification-ml.js`](../../../contracts/db/mongo-notification-ml.js) (idempotent: reruns without error). Run on **MongoDB 8** (single-node replica set)
and checked with [`contracts/db/mongo-notification-ml.test.js`](../../../contracts/db/mongo-notification-ml.test.js):
repeated events do not create duplicate reminders; atomic work fetch (21 due reminders, each reminder fetched only once, using index `ix_reminder_due`; run sequentially in mongosh — the **parallel multi-worker** test is in the Java library, Testcontainers); stuck reminders are reclaimed; invalid channel/`ageBand`/`kind` is blocked by the validator;
TTL indexes exist; the reminder + outbox transaction rolls back fully.
Not yet tested on Cosmos DB for MongoDB vCore (time-series collection, transactions) — that is the data IaC task when provisioning UAT.
