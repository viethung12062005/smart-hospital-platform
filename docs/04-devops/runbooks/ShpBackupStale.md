# Runbook: ShpBackupStale

Owner: repository owner. Severity: critical (stale backup or audit copy) / warning (verification, suspended). Last reviewed: 2026-12-22. Not yet exercised on a running cluster.

This page covers four alerts from `shp-gitops` (`platform/observability/rules/backup-alerts.yaml`):

| Alert | Severity | Fires when |
|---|---|---|
| `ShpBackupTooOld` | critical | A `backup-*` CronJob has not succeeded for 3 hours |
| `ShpAuditCopyTooOld` | critical | `audit-immutable-copy` has not succeeded for 1 hour |
| `ShpAuditCopyVerifyTooOld` | warning | `audit-immutable-verify` has not succeeded for 26 hours |
| `ShpBackupCronJobSuspended` | warning | One of these CronJobs has been suspended for 1 hour |

## Impact

- Backup: a data loss now would lose more than the one-hour recovery point (NFR-A4).
- Audit copy: new audit records have no immutable copy yet.
- The application keeps working. Users see nothing.

## Confirm (read only)

```bash
kubectl -n data get cronjobs
kubectl -n data get jobs --sort-by=.metadata.creationTimestamp
kubectl -n data describe job <job>
kubectl -n data logs job/<job> --tail=200
```

## Fix

| Finding | Action |
|---|---|
| `SUSPEND` is `True` | Resume it through a `shp-gitops` pull request, or record why it stays suspended |
| Cannot connect to the database | Check that the database pod is Ready. The next scheduled run should then succeed |
| `audit-immutable-copy` cannot read its source | Check that the Azurite pod in `data` is Ready |
| `audit-immutable-verify` reports a broken hash chain | Do not rerun or overwrite anything. Follow `docs/audit-immutable-copy-oci.md` in `shp-gitops` and tell the data protection officer |
| Object storage refuses the request | Check the ExternalSecret in `data` (`backup-credentials` for `backup-*`, `audit-copy-credentials` for `audit-immutable-*`), then `docs/secrets-rotation-oci.md` in `shp-gitops` |
| Job ends with `DeadlineExceeded` | Compare the dump size and duration with earlier runs before raising the deadline |
| Pod OOMKilled | Follow [ShpContainerOOMKilled](ShpContainerOOMKilled.md) |
| Failure started after a change | Revert that `shp-gitops` pull request |

Do not delete old archives to make room before a newer archive has been verified.

## Verify

1. `kubectl -n data get cronjobs` shows a recent `LAST SCHEDULE`, and `kubectl -n data get jobs` shows the newest Job as `Complete`.
2. For `backup-*`: the new archive and its `.sha256` file are in object storage (`docs/backup-restore-oci.md`, section 1, in `shp-gitops`). For `audit-immutable-copy`: a new `.ndjson` batch is there (`docs/audit-immutable-copy-oci.md`). `audit-immutable-verify` writes nothing, so its completed Job is the evidence.
3. The alert resolves.

## Who to tell

The repository owner. If the audit copy was stale, also tell the data protection officer.
