# Runbook: ShpContainerOOMKilled

Owner: repository owner. Severity: warning. Last reviewed: 2026-12-17. Not yet exercised on a running cluster.

## Impact

A container went over its memory limit and was restarted. Requests it was serving were lost.

## Confirm (read only)

Use the namespace and pod from the alert.

```bash
kubectl -n <namespace> describe pod <pod>
kubectl -n <namespace> logs <pod> --previous --tail=200
```

`describe` shows `Last State: Terminated, Reason: OOMKilled`. Do not copy log lines with personal data into issues or chat.

## Fix

| Finding | Action |
|---|---|
| Started with a release | Revert that `shp-gitops` pull request |
| Load peak | Raise the limit through a `shp-gitops` pull request, within the [capacity table](../oci-k3d-runtime.md) |
| Memory grows without load | Open a defect for the service |

## Verify

No new restart for 15 minutes; the alert resolves.

## Who to tell

The repository owner.
