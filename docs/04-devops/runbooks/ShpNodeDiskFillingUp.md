# Runbook: ShpNodeDiskFillingUp

Owner: repository owner. Severity: warning. Last reviewed: 2026-12-17. Not yet exercised on a running cluster.

## Impact

At the growth rate of the last 6 hours a disk of the VM is full within 24 hours.

## Confirm (read only)

In Prometheus:

```promql
predict_linear(node_filesystem_avail_bytes{fstype=~"ext4|xfs"}[6h], 86400)
```

A negative value confirms it. A one-off copy (a restore, an image upgrade) can cause a short false prediction.

## Fix

Find what grows with the commands in [ShpNodeDiskAlmostFull](ShpNodeDiskAlmostFull.md) and apply its table.

## Verify

The query is positive again and the alert resolves.

## Who to tell

The repository owner.
