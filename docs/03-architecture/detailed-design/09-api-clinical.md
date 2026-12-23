# 09 — API clinical

Conventions: [07-api-conventions.md](07-api-conventions.md). DB: [03-db-clinical-document.md](03-db-clinical-document.md).
Notation: **P** Patient, **D** Doctor, **N** Nurse, **A** Admin, **DPO**. **Care** = has a care relationship
([15-authorization.md](15-authorization.md)); **BG** = or has a valid break-glass session.

## 1. Endpoint summary

| # | Method + path | Purpose | Permission | UC |
|---|---|---|---|---|
| C1 | `POST /api/v1/registration` | Patient self-registration | new account (OIDC token has no `fhirUser` yet) | UC-01 |
| C2 | `GET /api/v1/me` | Who am I (role, `fhirUser`, linked profiles) | all users | UC-08 |
| C3 | `POST /fhir/Patient` | Nurse creates a record at the counter | N | UC-01 |
| C4 | `GET /fhir/Patient/{id}` | Read a record | P (own), D (Care/BG), N | UC-01 |
| C5 | `PUT /fhir/Patient/{id}` | Edit a record | P (own, administrative fields), N | UC-01 |
| C6 | `POST /fhir/Patient/_search` | Find patients | D, N | UC-06 |
| C7 | `GET /fhir/Patient/{id}/_history` | Version history | N | UC-01 |
| C8 | `POST /fhir/Patient/{id}/$merge` | Merge duplicate records | N | UC-01 |
| C9 | `GET /fhir/Practitioner`, `GET /fhir/Practitioner/{id}`, `GET /fhir/PractitionerRole` | Doctor directory | any authenticated user | UC-03 |
| C10 | `POST /fhir/Practitioner`, `POST /fhir/PractitionerRole`, `PUT /fhir/Practitioner/{id}`, `PUT /fhir/PractitionerRole/{id}` | Staff management | A | UC-08 |
| C11 | `POST /fhir/Encounter/{id}/$start` | Doctor opens the visit | D (Care) | UC-04 |
| C12 | `GET /fhir/Encounter/{id}`, `GET /fhir/Encounter` | Read/find visits | P (own or linked with records, `finished`), D (Care/BG), N | UC-04 |
| C13 | `PUT /fhir/Encounter/{id}` | Record history/reason for visit | D (Care, before `finished`) | UC-04 |
| C14 | `POST /fhir/Encounter/{id}/$finish` | End the visit | D (Care) | UC-04 |
| C15 | `POST /fhir/Encounter/{id}/$addendum` | Addendum after the visit ends | D (Care) | UC-04 |
| C16 | `POST /fhir/Observation`, `GET /fhir/Observation`, `GET /fhir/Observation/{id}` | Vital signs / results | write: D (Care), N; read: P (own or linked with records), D (Care/BG), N | UC-04 |
| C17 | `POST /fhir/Condition`, `GET /fhir/Condition`, `PUT /fhir/Condition/{id}`, `GET /fhir/Condition/{id}` | Diagnosis / underlying conditions | write: D (Care); read: P (own or linked with records), D (Care/BG), N | UC-04 |
| C18 | `POST /fhir/AllergyIntolerance`, `GET /fhir/AllergyIntolerance`, `PUT /fhir/AllergyIntolerance/{id}` | Allergy | write: D (Care), N; read as above | UC-04 |
| C19 | `GET /api/v1/clinical/patients/{id}/timeline` | Patient timeline | D (Care/BG), N | UC-06 |
| C20 | `POST /api/v1/clinical/break-glass` | Emergency access | D | UC-10 |
| C31 | `GET /api/v1/clinical/break-glass` | Own live break-glass sessions | D | UC-10 |
| C21 | `GET /api/v1/admin/users`, `POST /api/v1/admin/users`, `PUT /api/v1/admin/users/{subject}` | Link/lock accounts | A | UC-08 |
| C22 | `GET /api/v1/me/profiles` | Profiles managed by the account (self, children, relatives) | P | UC-01 |
| C23 | `POST /api/v1/me/profiles/dependents` | Create a profile for a person under 16 | P | UC-01 |
| C24 | `POST /api/v1/me/profile-links` | Request a link to an adult relative's profile (send OTP to the relative) | P | UC-01 |
| C25 | `POST /api/v1/me/profile-links/{id}/confirm` | Confirm the link with the OTP code | P | UC-01 |
| C26 | `DELETE /api/v1/me/profile-links/{id}` | Revoke the link | P, N | UC-01 |
| C27 | `POST /api/v1/me/claim-record` | Claim an existing record: find a matching record and send an OTP | P | UC-01 |
| C28 | `POST /api/v1/me/claim-record/verify` | Enter the OTP to link an existing record | P | UC-01 |
| C29 | `POST /api/v1/clinical/patients/{id}/profile-links` | Nurse records a relative's authorization at the counter | N | UC-01 |
| C30 | `GET /internal/v1/identity/{subject}` | Resolve an account to its profile, roles and lock state for other services | services with the `internal.clinical` role (§4) | — |
| C32 | `GET /api/v1/clinical/patients/{id}/consents` | View current consent state and versioned consent history | P (own, guardian) | UC-39 |
| C33 | `POST /api/v1/clinical/patients/{id}/consents` | Grant or withdraw data processing consent (appends a new version) | P (own, guardian) | UC-39 |
| C34 | `GET /internal/v1/patients/{id}/consents/check` | Check whether a patient has active consent for a processing purpose | services with the `internal.clinical` role (`svc-ai`, `svc-ml`) | UC-39 |
| C35 | `POST /api/v1/me/data-requests`, `GET /api/v1/me/data-requests`, `GET /api/v1/me/data-requests/{id}/download` | Request a copy of personal data, list own requests, download encrypted package. Operations: C35-1 create (POST), C35-2 list (GET), C35-3 download (GET). Contract only; no code yet | P (own) | UC-40 |
| C36 | `GET /api/v1/admin/data-requests`, `PUT /api/v1/admin/data-requests/{id}` | List and approve/reject patient data export requests. Operations: C36-1 list (GET), C36-2 decide (PUT). Contract only; no code yet | DPO | UC-44 |
| C37 | `GET /internal/v1/care-relationships/check` | Check whether a practitioner has care of a patient | services `document`, `ai`, `notification` (§4) | — |
| C38 | `GET /internal/v1/practitioners/{id}/roles` | Roles and specialties of a practitioner | service `scheduling` (§4) | — |
| C39 | `GET /internal/v1/patients/{id}/contact` | Contact information of a patient | service `notification` (§4) | — |
| C40 | `GET /internal/v1/patients/{id}/age-band` | Ten-year age band of a patient | service `scheduling` (§4) | — |
| C41 | `GET /internal/v1/practitioners/{id}/summary` | Display name and primary specialty of a practitioner for `patient_access_log` (A7 / A8) | audit (`svc-audit` with `internal.clinical`) (§4) | — |

## 2. Patient

### C1 `POST /api/v1/registration`
The user has created an OIDC account (role `patient`) but has no record yet. Body:
```json
{
  "name": { "family": "Nguyen", "given": ["Van", "An"] },
  "phone": "0901234567",
  "email": "an.nguyen@example.org",
  "gender": "male",
  "birthDate": "1985-03-14",
  "address": { "city": "Hanoi", "district": "Cau Giay" },
  "language": "vi"
}
```
| HTTP | Condition | `code` |
|---|---|---|
| 201 | Creates the `Patient`, generates the MRN, creates `identity_links` for `sub`; body `{ "patientId", "mrn" }` | |
| 400 | `phone` is not a valid VN number; `birthDate` is in the future or age > 120 | `validation-failed` |
| 409 | This token already has a record | `already-registered` |
| **422** | A record already exists with the **same phone number + date of birth** (AC-01.2): **do not create a new one**, return `{ "code": "duplicate-patient-suspected" }` with the suggestion "I have visited the hospital before" (C27) or instructions to go to the counter so a nurse can verify; do not reveal data from the duplicate record | `duplicate-patient-suspected` |

### C3 `POST /fhir/Patient`
A Nurse creates a record for a patient who has no account. Same duplicate check; the Nurse may send `?forceCreate=true` + the header
`X-Duplicate-Override-Reason` after verifying in person (audited). 201 returns the `Patient` with `identifier[mrn]`.

### C5 `PUT /fhir/Patient/{id}`
`If-Match` required. A Patient may only edit `telecom`, `address`, `contact`, `communication`; editing `name`, `birthDate`,
`gender`, `identifier` → 403. The **CCCD number** (`identifier[cccd]`) may only be set by a Nurse, with a consent `extension` and (when gender or year of birth differs) a reason; 422 `duplicate-patient-suspected` if it already belongs to another record (compared by hash), 400 `validation-failed` if it is not exactly 12 digits. The response returns only the masked version; to see the full number requires `?reveal=national-id` and emits an audit record every time. Each edit creates a new version in `resource_history` (AC-01.3). 412 if the version is old.

### C6 `POST /fhir/Patient/_search` (form-urlencoded)
| Parameter | Note |
|---|---|
| `name` | search without diacritics, last token matches by prefix (AC-06.1); minimum 3 characters |
| `phone` | exact match after E.164 normalization |
| `identifier` | `urn:shp:mrn\|BN-2026-000123` |
| `birthdate` | `eq` by day |
| `_count`, `_page_token` | |

At least one parameter is required. Each `Patient` in the response is **shortened**: `id`, `identifier[mrn]`, `name`, `birthDate` (only the **year** if the caller is a Doctor without Care), `gender`. A Doctor without Care still sees search results but opening the record (C4) gets 403
`no-care-relationship` (AC-06.2). Each search writes a `search` audit record (it does not record the search values).

### C7 `GET /fhir/Patient/{id}/_history`
A Nurse reads the version history in a FHIR history Bundle. Phone and email values in each snapshot (including contact
telecom) are redacted. CCCD identifiers are omitted. The current record (C4) retains its existing contact access rules.

### C8 `POST /fhir/Patient/{id}/$merge`
Body `{ "target": Reference(Patient) }`: `{id}` becomes `active=false`, `link[replaced-by] → target`; the old clinical resources
are moved to `target` by an asynchronous job (emits `patient-merged.v1`; scheduling/notification update references).
409 if either record has already been merged. Both records keep version history.

## 3. Visits and clinical data

`Encounter` is **created automatically** when `appointment-checked-in.v1` is received (status `arrived`); there is no public `POST /fhir/Encounter`.

### C11 `POST /fhir/Encounter/{id}/$start`
`arrived → in-progress`, `attender` = the calling doctor. 403 if the caller is not the appointment's doctor; 409 if the status is not `arrived`.

### C13 `PUT /fhir/Encounter/{id}`
Only `reasonCode`, `extension[clinical-note]`, `diagnosis` may be edited. `If-Match` required. **409 `invalid-state-transition`**
if `status = finished` (AC-04.2) — use `$addendum`.

### C14 `POST /fhir/Encounter/{id}/$finish`
Condition: at least 1 `Condition` of type `encounter-diagnosis` (422 `diagnosis-required`). Effects: `status=finished`,
`period.end`; emits `shp.clinical.encounter-finished.v1` (scheduling moves the Appointment to `fulfilled`; ml updates the outcome).

### C15 `POST /fhir/Encounter/{id}/$addendum`
Body `{ "text": "..." }` (1–4,000 characters). Requires `If-Match` (07 §3) and the `Encounter: update` authorization decision for a finished encounter: doctor with care. The addendum context selects this rule independently of the actual encounter state; the service checks that state and returns 409 when unfinished. Adds an `extension[addendum]` element (author, time); does not modify the original.
Only when `finished`; 409 if the visit has not ended.

### C16 Observation
`POST /fhir/Observation` — validates against the profile ([01](01-domain-model.md) §4.7): vital signs require `encounter`; units
match the table; values within the plausible ranges of the SRS business rule BR vital-ranges (UC-04): temperature 30–43 °C, pulse
20–250 /min, SpO2 50–100 %, systolic blood pressure 50–260 / diastolic 30–160 mm[Hg], weight 0.5–300 kg, height 30–250 cm.
Outside the range → 422 `value-out-of-range`. `interpretation` is computed by the server. Vital signs: N or D (Care); manual
lab tests: D (Care). Search: `patient`, `encounter`, `category`, `code`, `date`; a Patient sees only observations belonging to a `finished` Encounter, of their own record or of a linked profile with records scope ([15](15-authorization.md) §6).

### C17 Condition
Only D with Care (`recorder` = caller) → 403 `no-care-relationship` (AC-04.1). `code` must be a valid ICD-10 code (checked
against the preloaded code table, 422 `invalid-code`). Remove an incorrect diagnosis: `PUT` with `verificationStatus=entered-in-error`, do not delete.

### C19 `GET /api/v1/clinical/patients/{id}/timeline`
| Parameter | Note |
|---|---|
| `types` | `encounter,observation,condition,allergy,document` (default all) |
| `from`, `to` | time range (ISO 8601) |
| `limit` ≤ 50, `cursor` | keyset by (`time desc`, `id`) |

Response:
```json
{
  "items": [
    { "time": "2026-11-20T02:15:00Z", "type": "encounter", "id": "0192...", "title": "Cardiology visit", "summary": "Chest pain on exertion",
      "practitioner": { "id": "0192...", "display": "Dr. Le Minh Quan" }, "ref": "Encounter/0192..." },
    { "time": "2026-11-20T02:20:00Z", "type": "observation", "id": "0192...", "title": "Blood pressure", "summary": "128/82 mmHg", "ref": "Observation/0192..." }
  ],
  "nextCursor": "..."
}
```
The server calls 4 Mongo queries in parallel (by `patientId`) and the document service (`/internal/v1/documents?patient=`) with a
300 ms timeout; if document fails → it still returns the rest with `partial: ["document"]` (controlled degradation). Target p95 ≤ 500 ms (NFR-P3). Writes a `read` audit record.

### C20 `POST /api/v1/clinical/break-glass`
Body `{ "patientId": "0192...", "reason": "Emergency in the department, patient unconscious, no family member present" }` (20–500 characters).
Only D **without** Care. Creates a 60-minute session (`break_glass_sessions`); 201 `{ "expiresAt" }`. Emits `audit-recorded` for action
`break-glass-start` (purpose `ETREAT`) → the audit service notifies the DPO within ≤ 5 minutes (AC-10.1). Every read in the session is audited as
`ETREAT`. 400 if `reason` is too short; 409 if Care already exists or a session is still valid.

### C31 `GET /api/v1/clinical/break-glass`
The calling doctor's **live** break-glass sessions, so that a client does not have to keep them itself. Only D; the server
filters by the caller's own `practitionerId` (there is no parameter), so another doctor's sessions are never visible.
200, soonest expiry first, not paged (a session lasts 60 minutes):
```json
{ "items": [ { "patientId": "0192...", "expiresAt": "2026-11-20T03:15:00Z" } ] }
```
The `reason` is never returned. A session whose `expiresAt` has passed is excluded, even while it still awaits MongoDB's
asynchronous TTL cleanup. Like every authorization decision ([15](15-authorization.md) §1), allow and deny are audited:
action `read` on `BreakGlass`, with no single `patientId` and no purpose of use (no clinical data is returned). It does
not notify the DPO. Rule `BG-READ-DOC`.

## 4. Internal API (not through the gateway)

| Endpoint | Called by | Returns |
|---|---|---|
| `GET /internal/v1/identity/{subject}` (C30) | every service | `{ "fhirUser": "Patient/...", "roles": [...], "disabled": false, "linkedProfiles": [...] }` (`linkedProfiles` as in [§5 C2](#c2-get-apiv1me)); 404 if not linked. Requires a workload-identity token whose `roles` claim holds `internal.clinical` (the role of the target service, 15 §7) and whose `azp` is a known caller client (`svc-scheduling`, `svc-document`, `svc-notification`, `svc-ai`; the same list as `identity/realm/services.json`, configurable). Both are checked by the shared guard `ShpJwt.requireService(jwt, "clinical", callers...)`, the Java twin of `require_service`; a user token, even an Admin's, gets 403, a missing token 401. Always reads the current database row (no cache in clinical): the 60-second cache is on the caller's side. `roles` is empty for a link written before roles were stored |
| `GET /internal/v1/care-relationships/check?practitioner={id}&patient={id}` (C37) | document, ai, notification | `{ "care": true, "via": "...", "validUntil": "..." }`, `via` is `appointment`, `encounter` or `break-glass`; `{ "care": false }` alone when there is none; 400 without two valid ids |
| `GET /internal/v1/practitioners/{id}/roles` (C38) | scheduling | `[{ "id", "specialty", "code", "active" }]`, inactive roles included; 404 for an unknown practitioner |
| `GET /internal/v1/practitioners/{id}/summary` (C41) | audit (`svc-audit` with `internal.clinical`) | `{ "displayName", "department" }` — clinical staff display name and primary active specialty/department for `patient_access_log` display (A7 / A8); 404 if not found; any other caller gets 403 |
| `GET /internal/v1/patients/{id}/contact` (C39) | notification | `{ "phone", "email", "locale" }` — **the only endpoint that returns contact information**; only the caller client `svc-notification`; every authenticated call, including a 403 denial, has a `read` audit record (an unauthenticated request gets 401 before auditing and is not audited); 404 for an unknown patient |
| `GET /internal/v1/patients/{id}/age-band` (C40) | scheduling (when creating the `appointment-booked` event) | `{ "ageBand": "30-39" }`, `unknown` without a birth date; 404 for an unknown patient |
| `GET /internal/v1/patients/{id}/consents/check?purpose=ai-processing` (C34) | ai, ml (`svc-ai`, `svc-ml` with `internal.clinical`) | `{ "patientId", "purpose", "granted": true\|false, "version": 0, "termsVersion": null, "recordedAt": null }` — always reads the current database state (never cached in clinical); absence of a record returns `granted: false, version: 0`; callers must **fail closed** when this endpoint is unreachable |

C37 to C41 follow the same rules as C30: a workload-identity token with the role `internal.clinical` whose `azp` is one of the callers listed for that
endpoint (configurable); another caller gets 403, a missing token 401. C34 is listed in the same table with its own callers.

## 5. Identity: `/me` (C2) and user administration (C21)

### C2 `GET /api/v1/me`
Any authenticated account, including one that is not linked yet (the web app sends it to registration, C1). Returns
`{ "subject", "fhirUser", "roles", "linkedProfiles" }`: `fhirUser` is `Patient/{id}` or `Practitioner/{id}`, `null` before the link exists;
`roles` come from the token; `linkedProfiles` lists the other profiles the account manages
([§9](#9-profile-links-relatives-and-claiming-a-record-c22-to-c29), ADR-0018) as
`[{ "patientId", "relationship": "guardian"|"proxy", "scope": "booking"|"records"|"full", "expiresAt" }]`, ordered by `createdAt` then `patientId`.
Only links with `status=active` that have not expired (`expiresAt` null or in the future) are listed; `pending`, `revoked` and `expired` links are ignored,
and a link whose `expiresAt` has passed is ignored even before a job marks it `expired`. The list is `[]` when there is none. It is read from the current
`profile_links` rows on every call, so a revocation is visible at once in clinical and, through the callers' 60-second identity cache, in at most 60 seconds elsewhere.
A locked account gets 403 (`forbidden`) like on every other endpoint; no token gets 401.

### C21 `/api/v1/admin/users` (Admin only, matrix `User/manage`)
| Call | Behavior |
|---|---|
| `GET ?_count=&_page_token=` | `{ "items": [{ "subject", "fhirUser", "roles", "disabled", "version", "createdAt", "updatedAt" }], "nextPageToken" }`, ordered by `subject`; `_count` 1 to 200 (default 50); no clinical data |
| `POST` `{ "subject": "<OIDC sub>", "fhirUser": "Practitioner/0192...", "roles": ["doctor"] }` | Links the account; 201 with the account and `ETag`. Checks the roles against the profile (below). 400 `validation-failed` (malformed or unknown role); 404 `not-found` (the Patient or Practitioner does not exist); 409 `invalid-state-transition` (the subject or the profile is already linked); **422 `role-mismatch`** |
| `PUT /{subject}` `{ "disabled": true }` | Locks (`true`) or unlocks (`false`) the account; `If-Match` required (07 §3), 200 with the new version in `ETag`; 404 if not linked; 412 if the version is stale |

Role rules (15 §8): a `Patient` link carries exactly `["patient"]`. A `Practitioner` link never carries `patient`; for each of `doctor` and `nurse` the
Practitioner must have an **active** `PractitionerRole` with the same `code`, otherwise 422 `role-mismatch`. `admin` and `dpo` need no `PractitionerRole`.
Writes go to `identity_links` ([03 §2.2](03-db-clinical-document.md)): one account per profile (unique `fhirUser`).
An inactive Practitioner or a merged-away Patient is also reported as 404 `not-found`.

Locking takes effect within <= 60 seconds (AC-08.1): the write is immediate, and every service that resolves identities holds a link for at most 60 seconds
(`IdentityResolver`). Layer 3 checks `disabled` on every request, so an unexpired token (<= 15 minutes) is rejected too. Both calls write audit through the
matrix decision (`update` on `User`, actor = the Admin, allow and deny). Admin **cannot** read clinical data.

`role-mismatch` is listed in the 422 row of the error catalog (07 §5); its shared `ErrorCatalog` entry arrives with SHR-32 (#665).

## 9. Profile links: relatives and claiming a record (C22 to C29)

An account has **one "self" profile** (`identity_links`, as before) and can manage additional profiles through `profile_links`
([ADR-0018](../adr/0018-profile-links-and-claim.md)). Every API in this section runs in clinical; **sending and verifying the OTP code** is
handled by notification (N8, N9). The response **never** reveals whether a record exists before the OTP is correct.

| API | What it does | Main return code |
|---|---|---|
| C22 | Returns `[{ profileId, patientId, displayName, relationship, scope, expiresAt }]`; the relative's name is shortened if the link is not yet active | 200 |
| C23 | Body `{ name, birthDate, gender, declaration: true }`. Checks under 16, at most 10 profiles/account, duplicate prevention; creates `Patient` + `profile_links` (`relationship=guardian`, `scope=full`) | 201; 422 `not-a-dependent`, 422 `profile-limit`, 422 `duplicate-patient-suspected` |
| C24 | Body `{ name, birthDate, email?, phone?, scope: "booking"\|"records" }`. When only email OTP is enabled (`shp.notification.enabled-channels=email`), `email` is required and a phone-only request is refused with 400 `validation-failed` before any record lookup (preserving neutrality). If **exactly one** adult profile matches: create a `pending` link, call N8 to send an OTP to the email (or phone if enabled) **in the record** with content stating the scope. Always returns 200 `{ "requestId" }` when accepted | 200; 400 `validation-failed`; 429 `otp-rate-limited` (5 requests/24 hours/account) |
| C25 | Body `{ otp }`. Calls N9; if correct then `status=active`, `expiresAt=+12 months`, notifies the record owner (if they have their own account) | 200; 422 `otp-invalid`; 429 `otp-locked` |
| C26 | Sets `status=revoked`, clears the permission cache (effective ≤ 60 seconds), notifies the other party. The caller is the manager, the record owner (if they have an account), or a Nurse | 204; 404 if not within their authority |
| C27 | Body `{ name, birthDate, email?, phone? }`. When only email OTP is enabled (`shp.notification.enabled-channels=email`), `email` is required and a phone-only request is refused with 400 `validation-failed` before any record lookup (preserving neutrality). Finds a matching `active` record (full name without diacritics + date of birth + email/phone). If **exactly one** candidate matches, call N8 to the email (or phone if enabled) in the record. Returns 200 `claim-sent` when accepted | 200; 400 `validation-failed`; 429 `otp-rate-limited` (5 times/24 hours/account, 3 codes/24 hours/destination) |
| C28 | Body `{ otp }`. Calls N9; if correct and the record has no "self" `identity_links`, create the link, send the notification "a new account has been linked" to the email (or enabled channel) in the record, write audit | 200; 409 `record-already-linked` (instruct them to go to the counter); 422 `otp-invalid`; 429 `otp-locked` |
| C29 | Nurse enters the authorized account (phone number or email), `scope`, `consentDeclaration: true` after checking documents; effective immediately, writes audit | 201; 404; 422 `profile-limit` |

The same person matching multiple shared phone numbers (family) is distinguished by full name and date of birth; if there are still **more than one**
candidates, do not send a code and instruct them to go to the counter. The phone number and date of birth entered **never** appear in logs or audit
(only a keyed hash is recorded).

## 10. Privacy: consents and data subject requests (C32 to C34 agreed and merged in #1041; C35 and C36 still open, need SA agreement)

Implements Personal Data Protection Law No. 91/2025/QH15 use cases `manage-consent` (AC-CS.1), `export-my-data` (AC-EX.1) and `process-data-request` (AC-DR.1). National-ID consent (C5) and relative authorization declarations (C23, C29) are unchanged.

### C32 `GET /api/v1/clinical/patients/{id}/consents`
Optional query `?purpose=ai-processing`. Permission: `Consent:read` — `P (own)` or `P (guardian)` of a child under 16 (an adult relative delegate with `relationship=proxy` gets **403 `forbidden`**; an unrelated patient gets **404 `not-found`**; staff roles get **403 `forbidden`**; every allow and deny is audited).
Returns `200` with `ETag: W/"<latestVersion>"` (`W/"0"` when no consent record exists yet):
```json
{
  "patientId": "0192...",
  "current": {
    "ai-processing": {
      "consentId": "0192...",
      "purpose": "ai-processing",
      "status": "granted",
      "version": 1,
      "termsVersion": "2026-12-v1",
      "recordedAt": "2026-12-22T09:00:00Z",
      "actorFhirUser": "Patient/0192...",
      "onBehalfOf": null,
      "relationship": null
    }
  },
  "history": [ ]
}
```
When no record exists for `ai-processing`, `current["ai-processing"]` is `null` (not granted by default) and `history` is `[]`. `history` is ordered newest first (`version` descending).

### C33 `POST /api/v1/clinical/patients/{id}/consents`
Appends a new immutable consent version in `consents` (never overwrites prior versions). Permission: `Consent:update` — `P (own)` or `P (guardian)`.
- **Optimistic concurrency**: `If-Match: W/"<expectedVersion>"` is **required** (`W/"0"` for the first decision; missing → **428 `precondition-required`**; stale or concurrent write collision on unique `(patientId, purpose, version)` → **412 `version-conflict`**).
- Body: `{ "purpose": "ai-processing", "status": "granted"|"withdrawn", "termsVersion": "2026-12-v1" }` (`purpose` must be `ai-processing`, `status` in `{granted, withdrawn}`, `termsVersion` 1–64 non-blank chars; invalid → **400 `validation-failed`**).
- In **one MongoDB transaction**: inserts the new `consents` document with `version = expectedVersion + 1`, writes `shp.clinical.consent-changed.v1` (E13) to `outbox`, and writes an `update` audit record (`purposeOfUse = PATRQT`, `onBehalfOf` + `relationship = guardian` when a guardian acts).
- Returns `201` with the created record and `ETag: W/"<newVersion>"`. Takes effect immediately for all new AI/ML requests.

### C34 `GET /internal/v1/patients/{id}/consents/check?purpose=ai-processing`
Internal service-to-service endpoint (`svc-ai`, `svc-ml` with `internal.clinical` role; `ShpJwt.requireService`). Always reads the latest version from `consents` (no cache). Returns `200 { "patientId", "purpose", "granted": true|false, "version", "termsVersion", "recordedAt" }`. Returns `granted: false, version: 0` when no record exists or the patient id is unknown. `purpose` accepts only `ai-processing` (any other value → **400 `validation-failed`**); the endpoint never returns 404. A call from a caller outside `svc-ai`/`svc-ml`, or without the role, gets **403 `forbidden`** and that refusal is **currently not audited**: `InternalLookupFilter` writes audit records only for the contact route (C39). Callers must **fail closed** if this endpoint fails or times out (and log + increment error metrics so out-of-order rollout is visible; see `docs/04-devops/runbooks/consent-rollout.md`). `clinical` is granted in `ml.calls` in `identity/realm/services.json` (apply `tools/identity/grant-ml-clinical.sh` on existing live realms).

### C35 `/api/v1/me/data-requests` (`export-my-data`, AC-EX.1 — design only in Part 1)
- `POST /api/v1/me/data-requests`: Permission `DataRequest:create` (`P (own)`). Requires OIDC `auth_time` within the last 15 minutes (else **403 `reauth-required`**). Enforces at most one `pending` request per patient via unique partial index on `data_requests`: if a `pending` request already exists, returns `200` with that existing request and creates no duplicate (AC-EX.1). Otherwise inserts `status=pending`, emits `shp.clinical.data-request-submitted.v1` (E14) in outbox, writes `create` audit, returns `201`.
- `GET /api/v1/me/data-requests`: Lists the caller's own requests (`patientId` forced to caller's `fhirUser`), newest first.
- `GET /api/v1/me/data-requests/{id}/download`: Permission `DataRequest:download` (`P (own)`). Verifies ownership (other patient → **404 `not-found`**), `status = ready`, and `now < packageExpiresAt` (expired → **410** or **404**; **SA decision needed**). Issues a 5-minute read SAS (or streams encrypted package) and writes an `export` audit record (AC-DR.1).

### C36 `/api/v1/admin/data-requests` (`process-data-request`, AC-DR.1 — design only in Part 1)
- `GET /api/v1/admin/data-requests?status=pending&limit=&cursor=`: Permission `Audit:review` (`DPO` only). Returns metadata only (no clinical content).
- `PUT /api/v1/admin/data-requests/{id}`: Permission `Audit:review` (`DPO` only). Requires `If-Match: W/"<versionId>"` (428/412). Body `{ "decision": "approve"|"reject", "rejectionReason"?: "..." }` (`rejectionReason` required 1–1000 chars on reject).
  - `approve`: transitions `pending → approved` → async package builder gathers administrative record, appointments, finished encounters, vitals, diagnoses, released documents, consent history, and 12-month access history (excluding unreleased internal notes), generates FHIR JSON + summary PDF, encrypts with a one-time password sent via email (notification email channel), stores in `data-exports` blob (24h expiry), sets `status=ready`, emits E15 (`data-request-resolved`), writes `export` audit.
  - `reject`: transitions `pending → rejected`, records `rejectionReason`, emits E15, writes `update` audit.
  - Pending requests older than 48 hours trigger a DPO reminder job.
  - **SA decision needed**: package encryption format (ZIP AES-256 vs age/CMS) and whether clinical or a dedicated export worker orchestrates cross-service data assembly.
