# Runbook: ShpBreakGlassGranted

Owner: repository owner. Severity: critical. Route: `platform-owner` (the DPO reviews the audit record). Last reviewed: 2026-12-23. Not yet exercised on a running cluster.

## Impact

The clinical service granted emergency (break-glass) access: `POST /api/v1/clinical/break-glass` (C20) returned 201,
so a session was persisted for a `doctor` without a care relationship to read one patient's clinical data for 60 minutes
(read-only). Every grant must be reviewed.

## Confirm (read only)

1. Note the time window of the alert (the alert fires on any 201 increase in the last 5 minutes or a new pod's first
   201; a pod restart alone does not re-fire it, though a container restart inside the same pod can miss its first
   grant).
2. A `dpo` lists the sessions awaiting review with `GET /api/v1/audit/break-glass` (A5 in
   [11-api-notification-audit-ml.md](../../03-architecture/detailed-design/11-api-notification-audit-ml.md)).
   Never copy patient data into issues, chat or the alert.
3. Check the record's `reason` (visible only to a `dpo` who does not also hold `admin`), `practitionerRef` /
   `actorSubject`, `patientId` and `occurredAt` (sessions expire automatically 60 minutes after grant; expiry is not
   returned by A5).

## Fix

| Finding | Action |
|---|---|
| Grant has a valid reason and was expected | The DPO records `"decision": "justified"` via A6; no access change |
| Grant has no valid reason, or the doctor was not on duty | Inform the DPO, record `"decision": "unjustified"` via A6 and open an incident. There is no revoke call: the session ends 60 minutes after grant; if access must stop sooner, have an `admin` lock the account via `PUT /api/v1/admin/users/{subject}` (C21 in [09-api-clinical.md](../../03-architecture/detailed-design/09-api-clinical.md)) with `If-Match: W/"<version>"` and `{"disabled": true}` (`subject` is `actorSubject` from A5; `version` is the account version from `GET /api/v1/admin/users`, not the review version), which blocks active tokens within 60 seconds and disables the user in Keycloak when Keycloak Admin sync is configured (best effort: check it, and disable the user in Keycloak if the sync is not configured or failed) |
| Grant repeats without a clinical event | Treat as an incident; review the doctor's access and lock via C21 if needed |

## Verify

1. The alert resolves after 5 minutes without a new 201.
2. The `dpo` has recorded the review with `PUT /api/v1/audit/break-glass/{id}` (A6), sending `If-Match: W/"<version>"`
   (from A5) and `{"decision": "justified"|"unjustified", "note": "..."}` (`note` 1 to 1000 characters), and confirmed
   the item no longer appears in A5 (`GET /api/v1/audit/break-glass`).

## Who to tell

The repository owner (receiver `platform-owner`) and the DPO.
