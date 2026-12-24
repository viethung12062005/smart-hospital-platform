# Runbook: ShpPodCrashLooping

Owner: repository owner. Severity: warning. Last reviewed: 2026-12-17. Not yet exercised on a running cluster.

## Impact

A container restarted more than 3 times in 15 minutes. The service may be partly or fully unavailable.

## Confirm (read only)

```bash
kubectl -n <namespace> get pods
kubectl -n <namespace> describe pod <pod>
kubectl -n <namespace> logs <pod> --previous --tail=200
```

## Fix

| Finding | Action |
|---|---|
| Started with a release | Revert that `shp-gitops` pull request |
| Missing Secret or setting | Restore it in the secret store or the values |
| A dependency is down | Restore the dependency first |
| OOMKilled | Follow [ShpContainerOOMKilled](ShpContainerOOMKilled.md) |

## Verify

The pod stays `Running` for 15 minutes and the alert resolves.

The alert can resolve while the pod is still failing. A slow restart loop, with a back-off of up to 5 minutes, adds fewer
than 4 restarts in 15 minutes. If the pod is not Ready, see [ShpStatefulSetNotReady](ShpStatefulSetNotReady.md).

## Who to tell

The repository owner.
