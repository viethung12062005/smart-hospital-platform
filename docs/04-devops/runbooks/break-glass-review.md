# Runbook: ShpBreakGlassGranted

Owner: repository owner. Severity: critical. Route: `platform-owner` (the DPO reviews the audit record).

## Impact

The clinical service granted emergency (break-glass) access: `POST /api/v1/clinical/break-glass` returned 201, so a
session was persisted for a user to read clinical data outside their normal role. Every grant must be reviewed.

## Confirm (read only)

1. Note the time window of the alert (the alert looks back 5 minutes; a pod restart can re-arm it).
2. A DPO lists the sessions awaiting review with `GET /api/v1/audit/break-glass` (A5 in
   [11-api-notification-audit-ml.md](../../03-architecture/detailed-design/11-api-notification-audit-ml.md)).
   Never copy patient data into issues, chat or the alert.
3. Check that the grant has a reason, a named user and an expiry.

## Fix

| Finding | Action |
|---|---|
| Grant has a valid reason and was expected | Close the alert with the DPO; no change |
| Grant has no valid reason, or the user was not on duty | Inform the DPO and open an incident. There is no revoke call: the session ends at its expiry; if access must stop sooner, disable the account in Keycloak |
| Grant repeats without a clinical event | Treat as an incident; review the user's access |

## Verify

The alert resolves after 5 minutes without a new 201. The DPO has recorded the review with
`PUT /api/v1/audit/break-glass/{id}` (A6).
