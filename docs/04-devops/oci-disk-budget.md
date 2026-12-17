# OCI Single-VM Disk Budget and Mitigation (IAC-25)

Owner: repository owner. Last reviewed: 2026-12-17.

The OCI Always Free Ampere A1 VM has a **200 GB** boot volume shared across the host OS, Docker/k3d container image store, Kubernetes PVCs (`local-path`), and LearnGuard (when stopped). Per ADR-0021, steady-state usage must stay **below 80% (160 GB)**, with Prometheus alerts firing at 75% (`ShpNodeDiskFillingUp`), 80% (`ShpNodeDiskAlmostFull`), and 90% (`ShpNodeDiskCritical`).

## 1. Per-Component Storage Budget

| Component | Namespace / Path | Allocation / Cap | Retention / Cleanup |
|---|---|---:|---|
| Host OS + Docker + k3d runtime | `/` | 15 GB | `journald` max 500 MB; Docker log max 10m x 3 |
| SHP arm64 container images (10 services + Keycloak + MLflow + platform add-ons) | `/var/lib/docker` + k3d containerd | 22 GB | kubelet image GC (`imageGCHighThresholdPercent=75`, `imageGCLowThresholdPercent=65`) |
| LearnGuard (stopped, retained on disk) | `/opt/learnguard` + images | 25 GB | Unused images pruned during switch |
| PostgreSQL (`scheduling` + `keycloak`) | `shp-data` PVC | 10 GB | WAL capped; off-VM `pg_dump` to OCI Object Storage |
| MongoDB (`clinical` + `document` + `notification` + `ai`) | `shp-data` PVC | 15 GB | WiredTiger cache capped; off-VM `mongodump` |
| Redis + RabbitMQ | `shp-data` / `shp-brokers` PVC | 4 GB | Quorum queue max-length + TTL policies |
| Audit Azurite (local buffer before OCI WORM copy) | `shp-data` PVC | 10 GB | Copied every 10 min by `shp-audit-copy` (GOP-19); 30-day local retention |
| Observability (`Prometheus` 3 GiB + `Loki` 3 GiB + `Tempo` 2 GiB + `Grafana` 1 GiB + `Alertmanager` 1 GiB) | `observability` PVCs | 10 GB | Strict **3-day** retention (OBS-05) |
| Optional ClamAV signatures (`enabled: false` by default) | `shp-apps` PVC | 2 GB | Disabled by default (GOP-22) |
| Scratch / backup staging / upgrades headroom | `/tmp` + PVCs | 15 GB | `shp-audit-copy` streams per-batch O(1) disk |
| **Total planned steady-state** | | **128 GB** | **64% of 200 GB** (32 GB headroom below 80% threshold) |

## 2. arm64 Image Size Budget (CIT-14 / CIT-15)

| Image Group | Target Max Compressed Size | Uncompressed Budget |
|---|---:|---:|
| 6 Java Spring Boot services (`gateway`, `clinical`, `scheduling`, `document`, `audit`, `notification`) | <= 180 MB each | ~2.5 GB total |
| 2 Python services (`ai`, `ml`) + `ml-train` | <= 450 MB each | ~3.0 GB total |
| `web` (nginx static SPA) | <= 35 MB | ~0.1 GB |
| `shp-keycloak` + `mlflow` | <= 500 MB each | ~2.0 GB total |
| Platform add-ons (Envoy, Argo CD, cert-manager, Kyverno, Prometheus/Loki/Tempo, DBs, RabbitMQ) | — | ~14.4 GB total |

## 3. Mitigation Controls

1. **Kubelet image garbage collection**: configured in `infra/bootstrap/k3d-shp.yaml` / k3s kubelet args (`image-gc-high-threshold=75`, `image-gc-low-threshold=65`).
2. **Observability retention**: capped at 3 days across Prometheus, Loki, and Tempo (`envs/oci/addons/`).
3. **Off-VM blob & backup offloading**: Documents, quarantine, KB, backups, and long-term WORM audit logs live in OCI Object Storage, never on the VM boot volume.
4. **Disk alerts & runbooks**:
   - `ShpNodeDiskFillingUp` (75%): run `docker system prune --volumes=false` and inspect PVC growth.
   - `ShpNodeDiskAlmostFull` (80%): prune old container images and verify observability retention.
   - `ShpNodeDiskCritical` (90%): free space immediately or attach a 50 GB OCI Block Volume (Always Free allows up to 200 GB total block storage across boot + data volumes).
5. **Expansion decision**: Current planned usage is **128 GB (64%)**, well within the 80% (160 GB) budget. No additional block volume is required unless `PRD-12` 3-day arm64 soak test measures sustained usage above 75%.
