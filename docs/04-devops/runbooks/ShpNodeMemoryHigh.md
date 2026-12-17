# Runbook: ShpNodeMemoryHigh

Owner: repository owner. Severity: warning. Last reviewed: 2026-12-17. Not yet exercised on a running cluster.

## Impact

The VM has used more than 80% of its memory for 15 minutes. Below 500 MiB free the kubelet evicts pods.

## Confirm (read only)

```bash
kubectl top nodes
kubectl top pods -A --sort-by=memory | head -15
```

## Fix

| Finding | Action |
|---|---|
| One pod far above its request | Check for a leak or a load peak; restart it only through its normal rollout |
| Steady use above 80% | Apply the cuts of the [capacity section](../oci-k3d-runtime.md) in their order, through a `shp-gitops` pull request |

## Verify

Memory use is below 80% and the alert resolves.

## Who to tell

The repository owner.
