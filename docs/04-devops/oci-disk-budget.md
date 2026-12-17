# OCI single-VM disk budget and mitigation (IAC-25)

Owner: repository owner. Last reviewed: 2026-12-17.

> [!IMPORTANT]
> Nothing on this page is measured yet. Every size marked *est.* is an estimate from
> [oci-k3d-runtime.md](oci-k3d-runtime.md) §5; the free space itself (about 50 GB) is stated by the owner and not verified
> on the account (IAC-24). The fit is called proven only by the PRD-12 report. Replace the estimates with measured values
> (section 6) when IAC-24, CIT-14 and PRD-12 report.

## 1. Basis

| Item | Value | Source |
|---|---|---|
| Free block storage for SHP | about **50 GB** (boot volume of the free allowance) | [ADR-0021](../03-architecture/adr/0021-single-oci-vm-k3s.md) Context; owner statement, not verified |
| Budget limit | **80% = 40 GB** steady state | ADR-0021, IAC-25 / PRD-12 acceptance |
| Estimated use | **39.8 GB (80%)**, "fits only just" | [oci-k3d-runtime.md](oci-k3d-runtime.md) §5 "Disk: does it fit in about 50 GB?" |
| Alerts | `ShpNodeDiskAlmostFull` above 80% for 15 min, `ShpNodeDiskCritical` above 90% for 5 min, `ShpNodeDiskFillingUp` when the 6 h trend reaches 0 free within 24 h | `shp-gitops/platform/observability/rules/host-alerts.yaml` |

LearnGuard shares the VM but its disk is outside this budget: SHP never touches its containers, images or volumes (ADR-0021).

## 2. Volume layout on the VM

The k3d node keeps all state in host directories under `/srv/shp/` ([ADR-0021](../03-architecture/adr/0021-single-oci-vm-k3s.md)
Persistence, [ADR-0022](../03-architecture/adr/0022-in-cluster-data-stores-and-backup.md)). The mounts are in
`infra/bootstrap/k3d-shp.yaml` (this repository) and `scripts/bootstrap/k3d-shp.yaml` (`shp-infra`); `install-k3d.sh`
creates the directories (step 4, `make_dirs`).

| Host path | Mounted in the node as | Holds |
|---|---|---|
| `/srv/shp/k3s-server` | `/var/lib/rancher/k3s/server` | k3s datastore, server state |
| `/srv/shp/containerd` | `/var/lib/rancher/k3s/agent/containerd` | the only copy of every image (nodes pull from GHCR; `k3d image import` is forbidden by ADR-0021 / ADR-0026) |
| `/srv/shp/storage` | `/var/lib/rancher/k3s/storage` | every `local-path` PersistentVolume (one directory per PVC) |
| `/srv/shp/backup` | not mounted (created by `install-k3d.sh` only) | read by `shp-down.sh` for the age of the last local copy; the backup CronJobs write to their `local-path` PVC under `/srv/shp/storage` |
| `/` (outside `/srv/shp`) | - | OS, Docker engine, the k3d node image, Docker container logs, journald |

All of these are on one filesystem unless a block volume is added (section 5), so the kubelet image thresholds and the disk
alerts see the whole disk.

## 3. Per-component budget

*Estimate* is the expected use after the synthetic seed and 3 days of operation (oci-k3d-runtime.md §5). *Limit in config*
is what the repositories set today. `local-path` does **not** enforce a PVC size: the PVC request is only a label, and the
limit that actually holds a volume is the component's own retention or cap (ADR-0022). The *budget cap* is the allocation
this page accepts; the caps sum to 39.8 GB, within 40 GB.

### 3.1 Host and image store

| Component | Path | Estimate (GB) | Limit in config | Budget cap (GB) |
|---|---|---:|---|---:|
| OS and Docker engine | `/` | 6.0 est. | none in the repositories; journald is not limited by the bootstrap (gap, section 7) | 6.0 |
| k3d node image and Docker layers | `/var/lib/docker` | 0.5 est. | - | 0.5 |
| Docker container logs, node logs, k3s datastore | `/var/lib/docker/containers`, `/srv/shp/k3s-server` | 2.0 est. | Docker `json-file`, `max-size 20m`, `max-file 3` per container (`infra/bootstrap/install-k3d.sh` `install_docker`; same in `shp-infra/scripts/bootstrap/install-k3d.sh`) | 2.0 |
| Application and platform images, one copy | `/srv/shp/containerd` | 14.9 est. (section 4) | kubelet image GC `image-gc-high-threshold=70`, `image-gc-low-threshold=55` (`infra/bootstrap/k3d-shp.yaml`, `shp-infra/scripts/bootstrap/k3d-shp.yaml`) | 14.9 |
| Upgrade headroom: old and new image versions until GC | `/srv/shp/containerd` | 3.0 est. | same GC thresholds: GC starts when the disk is 70% used (35 GB) and frees unused images down to 55% (27.5 GB) | 3.0 |
| **Subtotal** | | **26.4** | | **26.4** |

### 3.2 Volumes under `/srv/shp/storage`

| Component | PVC in `shp-gitops` (request, not enforced) | Estimate (GB) | Limit that holds the volume (file) | Budget cap (GB) |
|---|---|---:|---|---:|
| Prometheus | 3Gi | 1.5 est. | `retention: 3d`, `retentionSize: 2GB` (`envs/oci/addons/kube-prometheus-stack.yaml`) | 1.5 |
| Alertmanager | 1Gi | 0.1 est. | - | 0.1 |
| Grafana | 1Gi | 0.3 est. | - | 0.3 |
| Loki | 3Gi | 2.0 est. | `retention_period: 72h`, `retention_enabled: true` (compactor) (`envs/oci/addons/loki.yaml`); no size limit | 2.0 |
| Tempo | 2Gi | 1.0 est. | `retention: 72h` (`envs/oci/addons/tempo.yaml`); no size limit | 1.0 |
| PostgreSQL `scheduling` | 2Gi (chart default, `platform/charts/shp-data/values.yaml`) | 1.0 est. | none on disk (synthetic data volume) | 1.0 |
| PostgreSQL `keycloak` | 2Gi (same default) | 0.3 est. | none on disk | 0.3 |
| MongoDB | 5Gi (`platform/charts/shp-data/values.yaml`) | 1.5 est. | none on disk (`wiredTigerCacheSizeGB: 0.25` limits memory, not disk) | 1.5 |
| RabbitMQ | 1Gi (`platform/charts/shp-brokers/templates/rabbitmq.yaml`) | 0.3 est. | `disk_free_limit.absolute = 1GB` blocks publishers when free disk drops under 1 GB (`templates/rabbit-config.yaml`) | 0.3 |
| Azurite (audit only) | 1Gi (`templates/azurite.yaml`) | 0.5 est. | batches copied every 10 min to the locked OCI bucket by `audit-immutable-copy` (`platform/charts/shp-audit-copy`); no local deletion is configured | 0.5 |
| Redis | none | 0.1 est. | no persistence configured: `--save ""`, `--appendonly no`, `--maxmemory 128mb` (`templates/redis.yaml`); the §5 estimate is kept | 0.1 |
| Backup CronJobs, local copies | 2Gi (`platform/charts/shp-backups/values.yaml`) | 2.0 est. | `keepLocal: 6` newest copies per component (same file) | 2.0 |
| OpenSearch (planned, no Application in `clusters/oci` yet) | - | 1.0 est. | heap 1 GB (memory) | 1.0 |
| Ollama, bge-m3 only (planned) | - | 1.3 est. | model cache only | 1.3 |
| MLflow (planned on OCI) | - | 0.5 est. | - | 0.5 |
| ClamAV (`enabled: false`, GOP-22) | 2Gi when enabled (`platform/charts/shp-clamav/values.yaml`) | 0 | off in the first deployment | 0 |
| **Subtotal** | | **13.4** | | **13.4** |

### 3.3 Total

| | GB | Share of 50 GB |
|---|---:|---:|
| Host and image store | 26.4 | |
| Volumes | 13.4 | |
| **Total (estimate = budget)** | **39.8** | **80%** |
| Sum of PVC requests in `shp-gitops` (not enforced, for comparison) | 23 GiB | |

The budget has **no headroom**: it equals the 80% limit. The PVC requests in `shp-gitops` add up to more than the volume
budget; that is harmless on `local-path` (not enforced) but must not be read as an allocation.

## 4. Image store per component (estimates)

Unpacked arm64 sizes in containerd, from the *Image* column of oci-k3d-runtime.md §5. CIT-14 (own services and `ml-train`)
and CIT-15 (`shp-keycloak`, `mlflow`) define no size target; their workflows record the real sizes, which replace this table.

| Group | Images | Estimate (GB) |
|---|---|---:|
| Java services (CIT-14) | gateway, scheduling, clinical, document, notification, audit: 0.35 each | 2.10 |
| Python services (CIT-14) | ai 0.90, ml 1.60 | 2.50 |
| web (CIT-14) | nginx static SPA | 0.06 |
| Keycloak and MLflow (CIT-15) | shp-keycloak 0.50, mlflow 0.70 | 1.20 |
| Data stores | PostgreSQL 0.40 (shared by both), MongoDB 0.80, Redis 0.10, RabbitMQ 0.30, Azurite 0.25, OpenSearch 1.30 | 3.15 |
| Ollama | 2.00 | 2.00 |
| Observability | Prometheus 0.30, Alertmanager 0.10, Grafana 0.50, Loki 0.15, Tempo 0.15, OTel Collector 0.15, kube-state-metrics 0.05, node-exporter 0.05, exporters 0.25 | 1.70 |
| Platform add-ons | Argo CD 0.45, cert-manager 0.15, Envoy Gateway 0.30, External Secrets 0.10, Kyverno 0.40, KEDA 0.15, Argo Rollouts 0.10, k3s add-ons 0.30 | 1.95 |
| Backup tool image | 0.20 | 0.20 |
| **Total** | | **14.86** |

`ml-train` runs as a Job and is not in this total; while its image is present it uses image-store headroom (section 3.1).

## 5. Decision and mitigation

**Decision (2026-12-17):** keep the single boot volume for the first deployment. The estimate is at the 80% limit, not above
it, and OCI block volumes cannot shrink, so no volume is added before the number is measured
([oci-k3d-runtime.md](oci-k3d-runtime.md) §5 decision rule).

**If the measured total (IAC-24, PRD-12) exceeds 40 GB, or the free space turns out smaller than 50 GB**, apply in this order
and record the choice in the PRD-12 report:

1. **Add an OCI block volume mounted at `/srv/shp/storage`**, only if IAC-24 shows the account's remaining free block storage
   allows it. This moves the 13.4 GB of volumes off the boot volume. Never take block storage from LearnGuard (ADR-0021).
2. **Otherwise reduce retention** through `shp-gitops` pull requests: Loki and Tempo 72h to 48h, Prometheus `retentionSize`
   2GB to 1GB, backups `keepLocal` 6 to 3 (the off-VM copies in the bucket are unchanged).
3. **Then cut components** in the order of oci-k3d-runtime.md §5: Ollama (2.0 image + 1.3 volume), OpenSearch (1.3 + 1.0).

Enabling ClamAV (GOP-22) is not inside this budget: do it only after step 1 or 2 has made room.

## 6. Day-to-day controls

1. **Image GC:** kubelet thresholds 70% / 55% (section 3.1). Never `k3d image import` or `docker pull` application images on
   the host: each image would exist twice (+14.9 GB to +29.8 GB, does not fit).
2. **Retention:** the values in section 3.2. Change them only in `shp-gitops`.
3. **Off-VM data:** documents, knowledge base, the immutable audit copy and backups live in OCI Object Storage
   ([ADR-0023](../03-architecture/adr/0023-documents-kb-audit-storage.md), ADR-0022), not on the VM.
4. **Alerts and runbooks:** [ShpNodeDiskAlmostFull](runbooks/ShpNodeDiskAlmostFull.md) (80%),
   [ShpNodeDiskCritical](runbooks/ShpNodeDiskCritical.md) (90%), [ShpNodeDiskFillingUp](runbooks/ShpNodeDiskFillingUp.md) (trend).
5. **Measure** (IAC-25, CIT-14, PRD-12), on the VM:
   ```bash
   df -h /srv/shp /
   sudo du -sh /srv/shp/containerd /srv/shp/k3s-server /srv/shp/storage/*
   docker system df
   ```
   and `crictl images` inside the node for per-image sizes; Prometheus `node_filesystem_*` for the trend.

## 7. Known gaps

- journald is not limited by `install-k3d.sh`; its default can grow to several GB on a small disk. Add `SystemMaxUse` in the
  bootstrap (IAC-28) or count it in the OS line after measuring.
- Loki and Tempo are limited by time only; a log or trace burst can exceed their caps within 72 h. The 80% alert is the guard.
- Azurite has no local deletion; it grows with audit volume until a local retention is implemented (GOP-19 follow-up).
- The PVC requests in `shp-gitops` do not match the budget caps; align them when measured values exist.
