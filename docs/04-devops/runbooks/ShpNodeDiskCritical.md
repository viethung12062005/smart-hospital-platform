# Runbook: ShpNodeDiskCritical

Owner: repository owner. Severity: critical. Last reviewed: 2026-12-17. Not yet exercised on a running cluster.

## Impact

A disk of the VM is above 90%. Data stores may stop writing and pods may be evicted within hours.

## Confirm and fix

Follow [ShpNodeDiskAlmostFull](ShpNodeDiskAlmostFull.md) now. If no safe cut frees space, stop non-essential workloads
through a `shp-gitops` pull request (for example set the AI and MLflow replicas to 0) and take a backup before anything else.
Never delete data volumes by hand.

## Verify

`df -h /srv/shp` is below 90% and the alert resolves.

## Who to tell

The repository owner, at once.
