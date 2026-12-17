# Runbook: ShpTelemetryTargetDown

Owner: repository owner. Severity: warning. Last reviewed: 2026-12-17. Not yet exercised on a running cluster.

## Impact

Part of the monitoring is blind: metrics, logs, traces, dashboards or alert delivery, depending on the target.

## Confirm (read only)

```bash
kubectl -n monitoring get pods
kubectl -n observability get pods
kubectl -n <namespace> logs <pod> --tail=200
```

## Fix

| Finding | Action |
|---|---|
| Pod OOMKilled | Follow [ShpContainerOOMKilled](ShpContainerOOMKilled.md) |
| Volume full | Follow [ShpNodeDiskAlmostFull](ShpNodeDiskAlmostFull.md) |
| Bad configuration after a change | Revert that `shp-gitops` pull request |

## Verify

`up` is 1 for the target and the alert resolves.

## Who to tell

The repository owner.
