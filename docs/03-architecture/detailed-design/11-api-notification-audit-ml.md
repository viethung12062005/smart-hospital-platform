# 11 — API notification, audit, ML

Conventions: [07-api-conventions.md](07-api-conventions.md).

## 1. Notification (`/api/v1/notifications`)

Most activity is **asynchronous via events**; the API only serves user preferences, devices, and operations.

| # | Method + path | Purpose | Permission |
|---|---|---|---|
| N1 | `PUT /api/v1/notifications/devices` | Register/refresh a device token | P, D, N (own) |
| N2 | `DELETE /api/v1/notifications/devices/{tokenId}` | Unregister | token owner |
| N3 | `GET /api/v1/notifications/preferences` | View notification preferences | P |
| N4 | `PUT /api/v1/notifications/preferences` | Change channels/language/quiet hours | P |
| N5 | `GET /api/v1/notifications/reminders?appointment={id}` | View the reminders for an appointment | N, A |
| N6 | `GET /api/v1/notifications/dead-letters` | List of permanently failed reminders | A |
| N7 | `POST /api/v1/notifications/dead-letters/{id}/retry` | Put back in the queue | A |
| N8 | `POST /internal/v1/otp/send` | Create and send an OTP code (enabled channels only; default email) | clinical, Keycloak |
| N9 | `POST /internal/v1/otp/verify` | Verify the OTP code | clinical, Keycloak |
| N10 | `GET /api/v1/notifications/channels` | View enabled notification channels | P |

### N8/N9 OTP (internal, called from clinical and from Keycloak's authenticator)
`N8` accepts `{ purpose: "register"|"claim-record"|"link-relative"|"change-phone", channelHint: "phone"|"email", destination, locale, context }`
and returns `{ challengeId, channel, expiresAt }`. `N9` accepts `{ challengeId, code }` and returns `{ ok }`.
- **Channel:** governed by the shared `shp.notification.enabled-channels` setting (default `email`). When `email` is the only enabled channel, email requests use the email adapter and `channelHint: "phone"` requests are refused with 400 `validation-failed` (never creating a challenge or claiming a code was sent). If phone channels (`zalo`, `sms`) are enabled, phone numbers try **Zalo** first and fall back to **SMS** within 30 seconds. Each channel is an adapter behind the `OtpChannel` interface; fake adapters are restricted to `local` and `test` profiles and refused outside them.
- **Code:** 6 secure random digits, only the **hash** (HMAC) is stored in the `otp_challenges` collection (TTL 5 minutes), single use; 5 wrong attempts locks it for 15 minutes
  (429 `otp-locked`). Each number receives at most 5 codes/hour, each IP at most 20 codes/hour (429 `otp-rate-limited`).
- **Message content:** per versioned template; the authorization message (`link-relative`) states clearly **who** (shortened name) is requesting **which scope**. It does not include medical data.
- **Cost and monitoring:** metrics for messages by channel, delivery success rate, SMS fallback rate; alert when the monthly budget is exceeded.
- Only services with the `internal.notification` role can call it; the gateway does not route `/internal`. Never log `destination` or `code`.

### N1 `PUT /api/v1/notifications/devices`
`{ "platform": "ios|android|web", "token": "<FCM/APNs token>" }` → 200 `{ "tokenId" }`. Like every `PUT` (07 §3) it needs a well-formed `If-Match: W/"<n>"` header (missing → 428). N1 is a full-replace upsert of a record that carries no user-editable state and has no version: replaying it is harmless and the last registration wins, so there is nothing to lose to a concurrent writer and the value is not compared. Upsert by `token`; the owner comes from the
caller's `fhirUser` (not accepted from the body). 400 if the token is empty or > 4,096 characters.

### N2 `DELETE /api/v1/notifications/devices/{tokenId}`
→ 200 with an empty body. Only the owner of the token can unregister it; for anyone else (and for an unknown id) the answer is 404 `not-found`, so the existence of a token is not revealed.

### N3 `GET /api/v1/notifications/preferences`
Returns the body of N4 for the caller (the patient comes from the identity), with `version` and `ETag: W/"<version>"`. 404 `not-found` while the patient has never saved preferences; the sender applies its own fallback in that case.

### N4 `PUT /api/v1/notifications/preferences`
```json
{ "channels": ["email"], "locale": "vi", "quietHours": { "start": "22:00", "end": "07:00" } }
```
`channels` ≥ 1 element without duplicates, order = priority (later elements are fallback); `quietHours` is optional (omit it to clear). Returns 200 with the saved preferences and the new `version`
(`ETag: W/"<version>"`). **Optimistic concurrency (07 §3):** the preferences carry an integer `version` (1 on the first save, +1 per change); `If-Match` must hold the current version,
or `W/"0"` for the very first save. A stale or unknown version → 412 `version-conflict` and nothing is written; a missing header → 428 `precondition-required`. The `t-2h` reminder **ignores** quiet hours. 400 if a channel is outside the currently enabled channels (`shp.notification.enabled-channels`, default `email`). Previously saved preferences that name only disabled channels are not rewritten; at dispatch time they resolve to no enabled channel and the reminder ends as `not-deliverable` (no unconsented fallback to `email`) until the patient chooses an enabled channel. Without saved preferences, the enabled reminder channels stay the default.

### N10 `GET /api/v1/notifications/channels`
Returns `{ "enabledChannels": ["email"] }` reflecting `shp.notification.enabled-channels` (permission: `NotificationPreference:read`, patient role) so the web preference screen offers only enabled channels.

### N6/N7 Dead-letter
Item: `{ "reminderId", "kind", "subject": "Appointment/...", "attempts": 5, "lastError": "provider-timeout", "deadLetteredAt" }`
— contains **no** contact information. `retry` sets `status=scheduled`, `attempts=0`; for appointment reminders, 409 if the appointment is past its start time or already closed; `cancellation` and `result-available` notices may be retried even without a future `appointmentStart`.

Notification content (multilingual) comes from versioned templates in the repo `templates/<kind>.<locale>.txt`, with variables:
`{doctorName}`, `{startTime}`, `{place}`, `{specialty}`, `{manageLink}` (the SRS, UC send-reminder, lists the visit time, doctor name, specialty, location and a link to manage the appointment); diagnosis or results are not included in the content (only "a new result is available, open the app to view").

### Channel providers (NTF-12)
Each channel is an adapter behind the `NotificationChannel` port. One shared setting, `shp.notification.enabled-channels` (default `email`), governs reminders, DPO alerts and OTP channels. Adapters for `push`, `sms` and `zalo` remain in the codebase but stay disabled unless listed in `enabled-channels`:
- **email** — Gmail SMTP with an app password through Spring Mail (enabled by default). Delivery is **at-least-once** if the process stops after the mail server accepted a message but before persistence completes (bounded to at most one automatic resend).
- **push** — Firebase Cloud Messaging HTTP v1 (`messages:send`) without automatic retries ([ADR-0020](../adr/0020-fcm-http-v1-without-retries.md)), authenticated with a service account JSON (with `project_id`). Disabled by default.
- **sms** — fake (log only, no content) in local/test; disabled by default.

Configuration: `shp.notification.enabled-channels=email` (default), `shp.notification.channel.<push|email|sms>.mode=fake|real`. Fake adapters are restricted to `local` and `test` profiles and refused at startup outside them.
`real` requires its settings: push `...push.credentials-json` (service account JSON), email `...email.from` and the standard
`spring.mail.*` properties. Secrets come only from environment variables or a Kubernetes Secret (Key Vault via CSI in the cloud),
never from a file in the repository. Real adapters never log the recipient or the content and map provider failures to a
failed `NotificationResult` with a stable error code (`provider-error`, `invalid-recipient`, `not-configured`).

## 2. Audit (`/api/v1/audit`)

Permissions: **DPO** (read, read-patient, export, review), **A** (general read with the break-glass `reason` field hidden).
There is no write/edit/delete endpoint (AC-09.2); writing happens only through events.

| # | Method + path | Purpose | Permission |
|---|---|---|---|
| A1 | `GET /api/v1/audit/events` | Search | DPO, A |
| A2 | `POST /api/v1/audit/exports` | Create an export report | DPO, A |
| A3 | `GET /api/v1/audit/exports/{id}` | Status / download link (5-minute SAS) | DPO, A |
| A4 | `GET /api/v1/audit/integrity` | Result of the most recent hash chain check | DPO, A |
| A5 | `GET /api/v1/audit/break-glass` | List of break-glass sessions awaiting DPO review | DPO, A |
| A6 | `PUT /api/v1/audit/break-glass/{id}` | Record the DPO review of a break-glass session | DPO (`Audit:review`) |
| A7 | `GET /api/v1/audit/my-access-log` | Patient views who accessed their own record in the last 12 months | P (`PatientAccessLog:read`) |
| A8 | `GET /internal/v1/patients/{id}/access-log` | Internal read of a patient's 12-month access log (for personal data export) | clinical (`internal.audit`) |

### A1 `GET /api/v1/audit/events`
| Parameter | Note |
|---|---|
| `patientId` | optional; requires an additional `Audit/read-patient` decision (DPO only) |
| `actor` | `Practitioner/...` or subject |
| `action`, `outcome`, `purposeOfUse` | enum (multiple values comma-separated) |
| `from`, `to` | **required**, range ≤ 90 days |
| `limit` ≤ 200, `cursor` | |

Response `{ "items": [ <record per 05 §1.1> ], "nextCursor" }`. A DPO gets every field of 05 §1.1; `reason` is omitted for A, and
optional fields without a value (`onBehalfOf`, `relationship`, `client.userAgent`, ...) are omitted. The query is performed on Log Analytics (KQL) or Loki; the
lookup and the allow or deny decision for a patient filter are audited (`action = audit-query`).
Record the filter name only in the decision record. Data latency ≤ 1 minute (NFR-SEC5).

### A2 `POST /api/v1/audit/exports`
`{ "from": "...", "to": "...", "patientId"?: "...", "format": "csv" }` → 202 `{ "exportId" }`. A background job writes the file to the
`audit-exports` container (retention 7 days) and writes an `export` audit record. At most 3 concurrent exports/user; range ≤ 366 days.

### A4 `GET /api/v1/audit/integrity`
Returns the stored result of the latest check (rules in [05](05-storage-audit-blob.md) §1.2); the call does not walk the chain.
404 until the first check has completed.
```json
{ "status": "broken", "checkedAt": "2026-11-18T02:00:00Z", "chains": 1, "batches": 1440, "pending": 0, "breakCount": 1,
  "breaks": [ { "type": "missing-batch", "instance": "audit-0",
    "blob": "v1/2026/11/17/09/audit-0-812.ndjson", "relatedBlob": "v1/2026/11/17/09/audit-0-813.ndjson" } ] }
```
`status` is `ok` or `broken`. `blob` is the location of the broken or missing batch and `relatedBlob` the batch that revealed it
(`null` when there is none). `breaks` holds at most 100 entries; `breakCount` counts all. `pending` counts newest batches still
being written. The response carries no record content (and therefore no `reason`), so DPO and A see the same fields.

### A5 `GET /api/v1/audit/break-glass`
Sessions with status `new`, newest first; `limit` 1 to 200 (default 100). Each item carries `version` for A6. `reason` is
returned to a DPO only; a caller who also holds `admin` does not see it. Each new break-glass sends a notification to the DPO
within ≤ 5 minutes (AC-10.1) via notification (email + push channels).

### A6 `PUT /api/v1/audit/break-glass/{id}`
Status `new` → `acknowledged`, permission `Audit:review` (DPO only). Body `{ "decision": "justified|unjustified", "note" }`
(`note` 1 to 1000 characters). `If-Match` with the item's version is required (428 if missing, 412 if stale). The transition is
irreversible; the review is stored in `break_glass_reviews`, separately from the immutable audit records.

### A7 `GET /api/v1/audit/my-access-log` (`view-my-access-log`, AC-AL.1)
Permission: `PatientAccessLog:read` (`P`, `PATRQT`). Parameters: `limit` (1–100, default 20), `cursor` (keyset by `occurredAt desc, eventId`).
- The patient filter is **always forced** to the caller's own `fhirUser` patient id (own patient only, no guardian; any `patientId` query param is rejected as `400 unsupported-parameter`).
- Reads from the `patient_access_log` MongoDB projection (populated right after the AUD-01 consumer transaction, 365-day TTL on `occurredAt`, index `{patientId:1, occurredAt:-1, _id:-1}`).
- Returns entries from the last 12 months, newest first: `{ "items": [{ "occurredAt", "actorRole", "actorName", "department", "action", "purposeOfUse", "emergencyAccess", "dpoReviewStatus" }], "nextCursor" }`.
- `actorName` and `department` are resolved from `clinical` (`GET /internal/v1/practitioners/{id}/summary`); never returns raw `actor.subject`, `client.ip`, `client.userAgent`, clinical content, or break-glass `reason`.
- For emergency access (`emergencyAccess: true`), `dpoReviewStatus` is `"reviewed"` once the DPO acknowledges the break-glass review in `break_glass_reviews`, or `"pending"` otherwise (`null` for non-emergency rows).
- Writes a `read` audit record (`resource = PatientAccessLog` plus query parameter names, `patientId` = the caller's own patient id, `purposeOfUse = PATRQT`). Target latency ≤ 1 minute from access event (AC-AL.1).

### A8 `GET /internal/v1/patients/{id}/access-log` (internal, called by `svc-clinical` for data export)
Parameters: `limit` (1–100, default 20), `cursor`. Requires a service token with role `internal.audit` and an allowed caller `azp` (`svc-clinical`; `identity/realm/services.json`), issued for `svc-audit` only (a token with any additional audience, `shp-api` or another service, is refused). Every call, allowed or denied, writes a `read` audit record (actor role `system`, `HOPERAT`, `resource = PatientAccessLog/<id>`). Never routed through the gateway. Returns the same `{ "items", "nextCursor" }` shape and redaction rules as A7 for the requested patient id.

## 3. ML (`/api/v1/ml` + internal)

ML works mainly through events (see [04](04-db-notification-ml.md) §2.4). The public API is for observation only:

| # | Method + path | Purpose | Permission |
|---|---|---|---|
| M1 | `GET /api/v1/ml/predictions?appointment={id}` | Stored prediction for an appointment | N, A |
| M2 | `GET /api/v1/ml/model` | Running model version, metrics at registration | A |
| M3 | `POST /internal/v1/ml/predict` | Synchronous prediction (for testing/eval only) | internal services, CI |

### M1 response
```json
{ "appointmentId": "0192...", "score": 0.71, "threshold": 0.60, "highRisk": true,
  "modelName": "shp-no-show", "modelVersion": "7", "predictedAt": "2026-11-20T02:15:03Z",
  "features": { "lead_time_days": 21, "prior_noshow": 2, "prior_booked": 4, "start_hour": 8, "specialty": "cardiology" } }
```
(AC-15.2: every prediction stores the model version and features.) 404 if there is no prediction yet (ML off/failing — does not affect reminders, AC-15.1).

### M3 `POST /internal/v1/ml/predict`
Body: feature vector (per [04](04-db-notification-ml.md) §2.3) → `{ "score", "highRisk", "modelVersion" }`; p95 ≤ 100 ms.
The model is loaded from the MLflow registry by the `production` alias; changing the alias (after passing the quality gate AUC ≥ 0.75 and better than baseline,
NFR-AI6) → the pod reloads within ≤ 60 seconds without redeploying.
In the cluster the pod template pins the version instead (`SERVING_MODEL_VERSION`, MLO-03): a model change is then a Rollout
with the canary analysis of [16](16-mlops.md) §6, and the `production` alias records the version that passed it. Without the pin
(local, tests) the alias behavior above applies.

The `threshold` is configuration (default 0.60), chosen on the validation set to achieve precision ≥ 0.5 at maximum recall; it is stored with the model version.

### AI-processing consent in ML scoring and training (`manage-consent`, AC-CS.1)
- Before scoring an appointment on E1 (`appointment-booked.v1`) or E3 (`appointment-rescheduled.v1`), the ML consumer checks C34 (`GET /internal/v1/patients/{id}/consents/check?purpose=ai-processing`) in real time (no cache).
- If consent is **not granted**, or if the clinical consent endpoint is **unreachable / errors (fail closed)**, ML skips scoring (increments `shp_ml_scoring_skipped_total{reason="consent-required"|"consent-unavailable"}`), writes an audit record (`outcome="denied"` for `consent-required`, `outcome="error"` for `consent-unavailable`), stores no prediction, and emits no E10 (`no-show-scored.v1`). Booking and standard reminders continue unaffected (AC-15.1).
- ML consumes E13 (`shp.clinical.consent-changed.v1`) to record consent status per patient in `ml.patient_consents`. The training export is an allowlist: it contains only patients with `aiProcessing: true`, so patients who never consented and patients who withdrew are both left out.
