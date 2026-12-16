# Runbook: ShpNodeDiskAlmostFull

Owner: repository owner. Severity: warning. Last reviewed: 2026-12-17. Not yet exercised on a running cluster.

## Impact

A disk of the VM is above 80%. At about 100% the data stores stop writing and the kubelet evicts pods.

## Confirm (read only)

On the VM:

```bash
df -h /srv/shp
sudo du -xsh /srv/shp/containerd /srv/shp/storage/* /srv/shp/backup 2>/dev/null
```

## Fix

| Finding | Action |
|---|---|
| Image store is the largest | Wait for the kubelet image collection (starts at 70%); do not import images by hand |
| Backup copies pile up | Check the backup job keeps the newest 6 copies |
| One volume grows past its cap | Lower the retention of that component through a `shp-gitops` pull request ([capacity table](../oci-k3d-runtime.md)) |

Never delete files inside `/srv/shp/storage` or `/srv/shp/k3s-server` by hand.

## Verify

`df -h /srv/shp` shows less than 80% and the alert resolves.

## Who to tell

The repository owner.
