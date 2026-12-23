# 15 — Authorization design

Implements the [access control matrix](../../02-requirements/access-control-matrix.md) (NFR-SEC2) and BR-05, BR-06, BR-07.
Combines **RBAC** (roles in the token) and **ABAC** (the relationship between the caller and the data).

## 1. Control layers

| Layer | What it does | Where |
|---|---|---|
| 1. Authentication | Verify signature, `iss`, `aud`, `exp`; staff must have `amr` containing `mfa` (NFR-SEC1; Keycloak emits it after the staff TOTP step, IAM-10) | Gateway **and** each service |
| 2. Role | `roles` ∈ {`patient`,`doctor`,`nurse`,`admin`,`dpo`} from the claim; missing → 403 | Service (common library) |
| 3. FHIR identity | `sub` → `identity_links` → `fhirUser` (60-second cache) and valid `profile_links` → `linkedProfiles[]` (profile, scope); not linked or `disabled` → 403 `forbidden` | Service, calls clinical |
| 4. Resource policy | Decision function by (role, action, resource type, relationship) — section 3 | Owning service |
| 5. Data filtering | Filter enforced in the query (for example `patient = self`) so data outside the scope is never read | Query layer |
| 6. Audit | Every decision (both allow and deny) emits `audit-recorded` | Common library |

The gateway **does not** decide business permissions (only layer 1 and rate limiting). Services do not trust headers added by the gateway.

`aud` inside layer 1 is an **isolation boundary** (ADR-0017): a user (interactive) token carries `shp-api`, a service token
carries only the target's `svc-<name>`. A service sets `OIDC_AUDIENCE=svc-<name>` and accepts that value or `shp-api`
(`ShpJwt.acceptedAudiences`, Python `AuthSettings.accepted_audiences`), so a token minted for another service never reaches
layer 2 — and `/internal` endpoints additionally require `azp` + `internal.<target>` (section 7).

## 2. Decision model

```
Decision = Authorize(principal, action, resourceType, resourceContext)
principal       = { subject, roles[], fhirUser, mfa }
resourceContext = { patientId?, practitionerId?, encounterStatus?, releasedToPatient?, ... }
Decision        = Allow(purpose) | Deny(code)       purpose ∈ TREAT | ETREAT | HOPERAT | PATRQT
```
**Deny by default.** A request is allowed only when **exactly one rule** matches and all of its conditions hold.

**Combined admin/dpo roles (decided by the project owner).** On a resource with `clinical: true`, a caller who holds
`admin` or `dpo` together with any other role is refused: the rules of the other roles are not evaluated, and when a rule of
one of them names the action the decision is `Deny(clinical-role-barred)`, whether or not the conditions of that rule
hold, answered as `403 forbidden`. Rules that the matrix
gives to `admin` or `dpo` themselves still apply, and a caller with only one of them is handled as before. In
either case the clinical service answers `403 forbidden` for `Patient/{id}` and its history whether or not the record exists, so
the answer never reveals which ids exist, and the refusal is audited. Non-clinical resources are unchanged.
The Java `AuthorizationEngine` enforces this rule for every clinical resource. The Python library refuses the same
callers on routes that declare `require_roles(..., clinical=True)`; the deny reason there may be `forbidden-role`. The
matrix (`contracts/authz/matrix.yaml`) is not changed by it. Consequence: a nurse who is also `admin` loses access to
clinical resources that the nurse role alone allows, for example the nurse's appointment operations; `AppointmentHistory`
stays `clinical: false`, so the combined admin and nurse keep it.

### Predicates used in rules

| Predicate | Definition |
|---|---|
| `own` | `resourceContext.patientId == principal.fhirUser` (Patient) |
| `linked` | `resourceContext.patientId` is in the caller's `linkedProfiles` with an `active`, unexpired link, scope from `booking` and above (book, cancel, reschedule, view appointments and administrative records) |
| `linked-records` | like `linked`, scope `records` or `full` (also visit results and released documents) |
| `guardian` | link has `relationship=guardian` (father, mother, guardian of a person under 16) |
| `self-practitioner` | `resourceContext.practitionerId == principal.fhirUser` |
| `care` | Has a care relationship (section 4) between `principal.fhirUser` (Practitioner) and `resourceContext.patientId` |
| `breakglass` | Has an unexpired break-glass session for the pair (practitioner, patient) |
| `released` | The document has `released-to-patient` |
| `encounter-finished` | The Encounter of the resource is in `finished` status |
| `before-2h` | `appointment.start - now ≥ 2 hours` |
| `unfinished-encounter` | Encounter is not yet `finished` |
| `not-care` | The doctor **does not** have `care` with the patient (condition for starting break-glass) |

## 3. Matrix as data (source for test generation)

The matrix is stored in the repo at `contracts/authz/matrix.yaml`, and is **both configuration for the policy library and input for automatic
test generation** (each cell → at least one test: Allow and Deny). Excerpt:

```yaml
rules:
  - { id: PAT-READ-OWN,   resource: Patient,     action: read,   role: patient, when: [own],                purpose: PATRQT }
  - { id: PAT-READ-DOC,   resource: Patient,     action: read,   role: doctor,  when: [care],               purpose: TREAT }
  - { id: PAT-READ-DOC-BG,resource: Patient,     action: read,   role: doctor,  when: [breakglass],         purpose: ETREAT }
  - { id: PAT-READ-NUR,   resource: Patient,     action: read,   role: nurse,   when: [],                    purpose: TREAT }
  - { id: PAT-UPD-OWN,    resource: Patient,     action: update, role: patient, when: [own], fields: [telecom, address, contact, communication] }
  - { id: APPT-BOOK-OWN,  resource: Appointment, action: book,   role: patient, when: [own] }
  - { id: APPT-BOOK-NUR,  resource: Appointment, action: book,   role: nurse,   when: [] }
  - { id: APPT-CANCEL-PAT,resource: Appointment, action: cancel, role: patient, when: [own, before-2h] }
  - { id: APPT-CANCEL-NUR,resource: Appointment, action: cancel, role: nurse,   when: [] }
  - { id: APPT-RESCHED-PAT, resource: Appointment, action: reschedule, role: patient, when: [own, before-2h] }
  - { id: APPT-RESCHED-NUR, resource: Appointment, action: reschedule, role: nurse,   when: [] }
  - { id: APPT-READ-DOC,  resource: Appointment, action: read,   role: doctor,  when: [self-practitioner] }
  - { id: APPT-HIST-NUR, resource: AppointmentHistory, action: read, role: nurse, when: [] }
  - { id: APPT-HIST-ADM, resource: AppointmentHistory, action: read, role: admin, when: [] }
  - { id: ENC-READ-PAT,   resource: Encounter,   action: read,   role: patient, when: [own, encounter-finished], purpose: PATRQT }
  - { id: ENC-WRITE-DOC,  resource: Encounter,   action: update, role: doctor,  when: [care, unfinished-encounter] }
  - { id: COND-WRITE-DOC, resource: Condition,   action: create, role: doctor,  when: [care] }
  - { id: DOC-DL-PAT,     resource: Document,    action: download, role: patient, when: [own, released], purpose: PATRQT }
  - { id: DOC-DL-DOC,     resource: Document,    action: download, role: doctor,  when: [care] }
  - { id: DOC-REL-DOC,    resource: Document,    action: release,  role: doctor,  when: [care] }
  - { id: AUDIT-READ-DPO, resource: Audit,       action: read,   role: dpo,     when: [], purpose: HOPERAT }
  - { id: AUDIT-READ-PATIENT-DPO, resource: Audit, action: read-patient, role: dpo, when: [], purpose: HOPERAT }
  - { id: AUDIT-READ-ADM, resource: Audit,       action: read,   role: admin,   when: [], hide: [reason] }
  - { id: BG-START-DOC,   resource: BreakGlass,  action: start,  role: doctor,  when: [not-care] }
```
Beyond the rows above: **admin has no row for clinical data** (`AppointmentHistory` is declared `clinical: false`, see
below), `dpo` only has rows for `Audit`. A caller who holds `admin` or `dpo` together with another role is barred from
every `clinical: true` resource (section 2, `clinical-role-barred`): for example a nurse who is also `admin` gets `403` on
`Appointment` reads and writes, while `AppointmentHistory` (`clinical: false`) keeps working for them. The barred caller
also gets `403 forbidden` on `Patient/{id}` whether or not the record exists, so the answer does not reveal existence. `Appointment/reschedule` has its own rules (`APPT-RESCHED-PAT`, `APPT-RESCHED-LINKED`, `APPT-RESCHED-NUR`) and records audit action `reschedule` rather than reusing `cancel`.

**Patient-filtered audit queries (GOV-22).** `Audit` is `clinical: false`. A1 queries with a patient filter
require a separate `Audit/read-patient` decision in addition to `Audit/read`. Only the DPO has a grant.
Record the allow or deny decision with audit action `audit-query`. The `hide: [reason]` obligation controls
response redaction.

**Appointment history and admin (SA decision, SCH-21).** `Appointment` is `clinical: true`, so there is no `admin` rule for
`Appointment/read`: an admin cannot read an appointment directly. The change history is a **separate resource**,
`AppointmentHistory` (`clinical: false`, action `read`), with `APPT-HIST-NUR` and `APPT-HIST-ADM`: Nurse and Admin may call
`GET /fhir/Appointment/{id}/_history` (S17), which returns every stored version of that appointment from
`scheduling.resource_history` (`meta.versionId`, `meta.lastUpdated`, `meta.source` = the user who changed it), newest first.
Patient, Doctor and DPO have no rule and receive `403` without learning whether the appointment exists. Modelling the
decision as its own resource instead of widening `Appointment/read` for admin keeps it deny-by-default, gives it its own
allow/deny test grid from `AuthzTestGenerator`, and audits it like every other decision.

**Patient timeline (proposal, CLN-23; needs the SA's agreement).** C19 is listed for D (Care/BG) and N only, so it is its own
resource `Timeline` (`clinical: true`, action `read`) with `TL-READ-DOC` (`care`, `TREAT`), `TL-READ-DOC-BG` (`breakglass`,
`ETREAT`) and `TL-READ-NUR` (`TREAT`). Gating it on `Patient/read` would also let a patient (`PAT-READ-OWN`,
`PAT-READ-LINKED`) open the timeline. The three rules already read every item type, so one `Timeline` decision covers the
items it returns; every call writes one `read` audit record (09 C19).

**Privacy rights (proposal; needs the SA's agreement):**
- `Consent` (`clinical: true`, actions `read`, `update`): C32/C33. Rules `CONSENT-READ-OWN`, `CONSENT-READ-GUARDIAN`, `CONSENT-UPD-OWN`, `CONSENT-UPD-GUARDIAN` (all `role: patient`, `purpose: PATRQT`). Adult delegates (`relationship=proxy`) have no rule and receive `403 forbidden`; unrelated patients receive `404 not-found` (audited as `denied`, §6); staff (`doctor`, `nurse`, `admin`, `dpo`) have no rule and receive `403 forbidden`. Guardian decisions are audited with `onBehalfOf` and `relationship=guardian`.
- `PatientAccessLog` (`clinical: false`, action `read`): A7. Rule `PALOG-READ-PAT` (`role: patient`, `when: []`, `purpose: PATRQT`); the service always forces `patientId = caller's fhirUser`.
- `DataRequest` (`clinical: false`, actions `create`, `read`, `download`): C35. Patient rules `DREQ-CREATE-PAT`, `DREQ-READ-PAT`, `DREQ-DL-PAT` (`when: [own]`, `purpose: PATRQT`).
- DPO processing of data requests (C36) uses `Audit:review` (`AUDIT-REVIEW-DPO`, `purpose: HOPERAT`), which is DPO-only and preserves the `validate_authz.py` invariant that `dpo` only holds rules on `Audit` (metadata only, no clinical content) as well as `AuditTest`'s action mapping.

**Test generation (SHR-26):** `AuthzTestGenerator` in `libs/java/shp-authz` derives the test grid from the matrix itself: every
declared `(resource, action)` × each of the 5 roles × every combination of conditions that pair's rules use (honouring the
`care`/`not-care` and encounter-status complements). Each `AuthzTestCase` states the expected outcome — Allow with the matching
rule id, or Deny (including roles with no rule and the `denyAll` actions). `AuthzTestGenerator.principal(...)` and
`.context(...)` build the engine inputs, so a service test can run the grid through `AuthorizationEngine.decide` and narrow it
to the endpoints it owns with `generateFor("<Resource>")`. Changing `matrix.yaml` changes the cases; no test source is rewritten.
`AuthzTestGeneratorTest` runs the real matrix and asserts that every rule has Allow and Deny cells and that every cell matches
the engine. For the endpoint level, the owning service calls the corresponding endpoint with **all 5 roles × combinations of
conditions**; Allow is expected only in the matching row, every other cell must be 403 or 404 and have a `denied` audit record.
Adding a new endpoint without a row in `matrix.yaml` → the test "every endpoint must have a rule" fails (blocks forgetting
authorization).

## 4. Care relationship (`care`)

A doctor has `care` with a patient when **a valid source** exists in `care_relationships` (clinical):

| Source | Created by | Validity |
|---|---|---|
| `appointment` | E1 (booking with that doctor) | from booking to `start + 365 days` |
| `encounter` | E4/`$start` (doctor is the attender) | to `period.start + 365 days` |

- E2/E3 (cancel/reschedule) remove the corresponding `appointment` source; if other sources remain, the relationship remains.
- `validUntil = max(validity of the sources)`. Lookup: `findOne({_id: "<prac>|<pat>", validUntil > now})` — one read by `_id`.
- A Nurse **does not** use `care` (may view any patient within the operational scope at the counter); every access is still audited.
- Consistency: the projection updates from events, so it may lag a few seconds after booking; this is acceptable (after booking, a doctor
  does not need to open the record immediately). If it is needed immediately, the doctor uses break-glass.

## 5. Break-glass (UC-10)

1. A doctor without `care` reads a record → **403 `break-glass-required`** (already audited as `denied`).
2. `POST /break-glass` with `reason` of 20–500 characters → **60-minute** session (TTL), `purpose = ETREAT`.
3. During the session, the `*-READ-DOC-BG` rules allow **reading** (writing diagnoses/vital signs is not allowed — writing still requires `care`).
4. Every read is audited with `purposeOfUse = ETREAT` and `reason`; the audit service notifies the DPO within ≤ 5 minutes (AC-10.1); the DPO marks
   it justified/unjustified (A5). The `unjustified` rate is a monitored indicator.
5. No automatic extension; after expiry it must be started again with a new reason.
6. A doctor may list their **own** live sessions (`BG-READ-DOC`, 09 C31: patient id and expiry, never the reason), so a
   client need not store them. The other roles have no rule.

## 6. Patients accessing their own data

- `own` matches `fhirUser` with the resource's `patientId`; **never** take `patientId` from the client's body/query.
- Search is always **forced** with the filter `patient = fhirUser` (do not report an error if the client sends a different value; override it and write audit). The one exception is the clinical searches (C12, C16, C17, C18) for a linked profile, below.
- **Linked profiles** (ADR-0018; matrix `*-READ-LINKED`; SA decision, CLN-33, taken by the implementing agent under the repository owner's delegation): when the `patient` parameter of a clinical search names a profile in the caller's `linkedProfiles` whose link is active, unexpired and of scope `records` or `full`, the search is filtered to that profile, with the same finished-visit restriction, and audited with `onBehalfOf`. Without the parameter, or with any other value (scope `booking`, expired or unknown link, another patient), the filter stays `patient = fhirUser`. Reads by id (`Encounter`, `Observation`, `Condition`) follow the same link facts; a link never grants a clinical write.
- You only see: records, appointments, `Encounter`/`Observation`/`Condition` belonging to a **finished** visit, **released** documents (AC-05.3).
- Accessing a resource that is not yours → **404** (does not reveal existence). `admin` and `dpo` get **403** on `Patient/{id}`, also for a missing record (section 2).

## 7. Service-to-service and AI

| Case | Mechanism |
|---|---|
| Call to `/internal/*` | Keycloak service-account token (client credentials, client `svc-<caller>`): realm role `internal.<target>` in `roles`, requests scope `call-<target>`, `aud` = that target only (`svc-<target>`; never `shp-api`), `azp` = the caller. The client proves itself with its Kubernetes ServiceAccount token (IAM-02, [keycloak.md](../../04-devops/keycloak.md)). Each internal endpoint has a **list of allowed callers** (`azp`) and requires `internal.<target>` (`require_service`; Java `ShpJwt.requireService`); NetworkPolicy blocks at the network layer. The table of who may call whom is `identity/realm/services.json` |
| AI reads patient data | **RFC 8693 token exchange** (Keycloak) → a token carrying the user's identity and `aud` = `svc-clinical` or `svc-scheduling` only (no `shp-api`, ADR-0017), `azp` = `shp-api` (exchange-only client bound to AI), `amr` kept (a staff user's exchanged token still has `mfa`); the matrix rules apply unchanged to that user |
| AI writes (creates `Observation` from extraction, books via chatbot) | Same mechanism, **only after the user confirms** (AI6, AI8) |
| Background jobs (slot generation, no-show, cleanup) | Service identity; audit `actor.role = system`, `purposeOfUse = HOPERAT` |

Keycloak separates the `calls` and `exchange` lists into disjoint client scopes. For exchange, AI selects
`exchange-<target>` with `audience=svc-<target>`. Neither grant can mint a token for multiple targets.

## 8. Identity management

- Staff: accounts invited by Admin via email in Keycloak, TOTP or WebAuthn required (do not use SMS as a second factor); `identity_links` links `sub` ↔ `Practitioner`, checking that `PractitionerRole.code` matches the role (`doctor`↔`doctor`, `nurse`↔`nurse`).
- Patients: self-register on the Keycloak page using a phone number (SMS OTP) or email (default role `patient`), then link the `Patient` via `POST /registration` (C1).
- Relative profiles: `profile_links` (ADR-0018). Children under 16: the guardian declares, with full authority until the 16th birthday. Adults: only when **they themselves consent** (reading an OTP sent to their number, or at the counter with documents), scope `booking` or `records`, expires after 12 months, revocation within ≤ 60 seconds. A delegate cannot view unreleased notes, cannot change full name, date of birth, or gender, and cannot change AI consent. Audit every access through the link with `onBehalfOf`.
- Consuming `linkedProfiles` (SHR-33): `IdentityResolver` keeps the whole identity link, profiles included, for 60 seconds; a profile whose `expiresAt` passes inside that window is dropped on the next call (the client also drops entries that are already expired, incomplete or have an unknown relationship/scope, and treats a response without the field as none). If clinical is unavailable after that 60-second window, the longer identity fallback never carries delegated profiles, so revocation remains bounded to 60 seconds. `Principal.linkedProfiles()` carries them; a service's `ResourceContextResolver` calls `ResourceContext.builder().linkedFrom(principal, patientId, now)` to set `linked`, `linked-records` (scope `records`/`full`) and `guardian` for the record being accessed. The `onBehalfOf` and `relationship` audit fields are filled by `AuthzInterceptor` from `ResourceContext.delegation(principal)` (SHR-30): when one of the link facts holds for a patient who is not the caller, every decision on that context, allow or deny, records `onBehalfOf: Patient/<id>` and `relationship` (`guardian` when the `guardian` fact holds, otherwise `proxy`); the actor stays the signed-in account. The caller's own profile and decisions without a link fact carry neither key. A service that writes its own audit record through `AuthzAudit.fromDecision` passes the same delegation; inside an `@RequireShpAuthz` handler (a field-rule refusal of C5, a refused `reveal`) it is `AuthzInterceptor.delegation(request)`.
- Requesting and confirming a link to an adult relative (C24, C25; proposal, CLN-35, needs the SA's agreement): resource `ProfileLink` (`clinical: true`) with `PLINK-CREATE-PAT` and `PLINK-UPD-PAT` for the patient role and no condition, like `RecordClaim`: the account always comes from the token, the relative is found only through the OTP sent to the number in their record, and a link id of another account answers 404. Revoking (C26) and the counter authorization (C29) add their rows with CLN-38.
- Claiming an existing record (C27, C28): only link "self" when the OTP sent to the number **stored in the record** is correct, the record is not yet linked to any account, and a notification is sent to that number.
- Locking: `PUT /admin/users/{sub} {disabled:true}` → writes `identity_links.disabled`; within at most 60 seconds (cache expiry) every service rejects; an unexpired token (≤ 15 minutes) is still rejected because layer 3 checks `disabled`.
- Changing a role: takes effect on the next token (≤ 15 minutes); locking is immediate (60 seconds) as above.

## 9. Points to verify (included in tests and demo scenarios)

| Scenario | Expectation |
|---|---|
| Patient A reads `Patient/B`, B's `Appointment`, B's documents | 404, audit `denied` |
| Patient cancels with 90 minutes left | 422 `cancellation-too-late`; a Nurse can cancel |
| Doctor without Care opens a record | 403 `break-glass-required` → break-glass → can read, DPO receives an alert within ≤ 5 minutes |
| Admin reads `Encounter` | 403 |
| Nurse who is also `admin` reads or cancels an `Appointment`; reads `AppointmentHistory` | 403 `forbidden` (`clinical-role-barred`) for the appointment; `AppointmentHistory` allowed (sections 2 and 3) |
| Patient or doctor who is also `admin`/`dpo` reads `Patient/{id}` for an existing and for a missing id | Both 403 `forbidden`, the same answer (sections 2 and 6) |
| Doctor writes `Condition` for a patient without Care (even during break-glass) | 403 |
| Expired token / missing MFA (staff) | 401 / 403 |
| Locked account, unexpired token | 403 within ≤ 60 seconds |
| AI summarizes a patient's record that the doctor is not authorized for | 403, no data enters the prompt |
| Adding an endpoint not in `matrix.yaml` | CI test fails |
