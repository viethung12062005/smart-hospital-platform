# OCI runtime: k3d on one Ampere A1 VM

Design for [ADR-0021](../03-architecture/adr/0021-single-oci-vm-k3s.md) to [ADR-0026](../03-architecture/adr/0026-arm64-supply-chain.md).
Status: design, accepted by the AI agent under delegation from the repository owner (2026-12-17); no human Solution Architect
review took place. **Nothing here is built or measured yet.** Every number is marked *estimated* or *measured*; today none is
measured. Owner of the document: SA tasks ARC-22, IAC-23, ENV-04, ENV-08. Last reviewed: 2026-12-17.

Observability is specified in [oci-observability.md](oci-observability.md).

## 1. Overview

```mermaid
flowchart TB
  user[Browser / API client] -->|443, 80| lb
  probe[GitHub Actions probe, outside the VM] -->|443| lb
  subgraph vm[OCI Ampere A1 VM, 4 OCPU / 24 GB, Ubuntu arm64]
    subgraph docker[Docker]
      lb[k3d-shp-serverlb :80 :443]
      node[k3d-shp-server-0: k3s server and kubelet]
      lb --> node
    end
    disk[(/srv/shp: server, containerd, storage, backup)]
    node --- disk
  end
  node -->|S3 API| os[OCI Object Storage]
  node -->|instance principal| vault[OCI Vault]
  node -->|SMTP| mail[OCI Email Delivery]
  node -->|pull by digest| ghcr[GHCR]
```

One cluster `shp`, one server node, no agents. Argo CD in the cluster applies `shp-gitops`. LearnGuard shares the account (and
possibly the VM); the two systems take turns ([§8](#8-shp-up-and-shp-down)).

## 2. Install

Target: Ubuntu 22.04 or 24.04 arm64. `bootstrap/install-k3d.sh` (in `shp-infra`, task IAC-28) is idempotent: a second run changes
nothing. It does, in this order, and stops on the first failure:

1. Check preconditions: arm64, free disk at least 20 GB, ports 80 and 443 not in use by another process (otherwise print the
   owner process and exit; never kill it), no existing cluster named `shp` with a different configuration.
2. Install Docker CE from the distribution's Docker repository, pinned major version, `live-restore` on, JSON log driver with
   `max-size=20m`, `max-file=3`. Docker `data-root` stays on the default path on the same volume (one filesystem to watch).
3. Install the **k3d** binary at a pinned version with a checksum check; install `kubectl` and `helm` at pinned versions.
4. Create `/srv/shp/{k3s-server,containerd,storage,backup}`, mode 0700, owned by root.
5. Create the cluster from the file `k3d-shp.yaml` (kept in git, no secrets):

```yaml
apiVersion: k3d.io/v1alpha5
kind: Simple
metadata: {name: shp}
servers: 1
agents: 0
image: rancher/k3s:<pinned>-k3s1          # arm64 manifest, version pinned in git
kubeAPI: {host: 127.0.0.1, hostIP: 127.0.0.1, hostPort: "6443"}
ports:
  - {port: "80:80",   nodeFilters: [loadbalancer]}
  - {port: "443:443", nodeFilters: [loadbalancer]}
volumes:
  - {volume: /srv/shp/k3s-server:/var/lib/rancher/k3s/server,            nodeFilters: [server:0]}
  - {volume: /srv/shp/containerd:/var/lib/rancher/k3s/agent/containerd,  nodeFilters: [server:0]}
  - {volume: /srv/shp/storage:/var/lib/rancher/k3s/storage,              nodeFilters: [server:0]}
options:
  k3d:
    wait: true
    timeout: 180s
    loadbalancer:
      configOverrides:
        - settings.workerConnections=16384
  k3s:
    extraArgs:
      - {arg: --disable=traefik, nodeFilters: [server:*]}
      - {arg: --secrets-encryption, nodeFilters: [server:*]}
      - {arg: --kubelet-arg=image-gc-high-threshold=70, nodeFilters: [server:*]}
      - {arg: --kubelet-arg=image-gc-low-threshold=55, nodeFilters: [server:*]}
      - {arg: --kubelet-arg=eviction-hard=memory.available<500Mi, nodeFilters: [server:*]}
  runtime:
    labels: [{label: app=shp, nodeFilters: [all]}]
    ulimits: [{name: nofile, soft: 65536, hard: 524288}]
```

6. Install Argo CD from the pinned chart and apply the app-of-apps of `shp-gitops` (GOP-17). From here the cluster is
   managed by git; the script does not install workloads.
7. Run the self-test: `kubectl get nodes` Ready; a test pod cannot reach `169.254.169.254` (ADR-0025); `curl -k https://127.0.0.1`
   answers from the gateway (404 is fine before routes exist); a published port list shows only `80`, `443` and `127.0.0.1:6443`.

Docker restart policy: k3d creates its containers with `restart=unless-stopped`, and Docker is enabled in systemd, so the
cluster returns after a VM reboot without a script. A reboot is still a full outage of about the start time of §8.

Removing: `bootstrap/uninstall-k3d.sh` runs `k3d cluster delete shp` and, only with `--purge-data`, removes `/srv/shp`. It
refuses to run `docker system prune` or to touch any container, image, volume or network whose name does not start with
`k3d-shp`. Terraform never destroys the VM or buckets from the script.

### Load balancer connection limits (GOP-11)

- **Setting:** `k3d-shp.yaml` sets `options.k3d.loadbalancer.configOverrides` to `settings.workerConnections=16384` and
  `options.runtime.ulimits` to `nofile` (`soft: 65536`, `hard: 524288`). In k3d `v5.8.3`, `options.runtime.ulimits` has no
  `nodeFilters` and applies to every cluster node container, including `k3d-shp-serverlb` and `k3d-shp-server-0`; keeping
  `hard: 524288` avoids lowering the host's default hard limit.
- **Reason:** Measured on OCI on 2026-12-26: `k3d-shp-serverlb` started with soft `nofile` 1,024 (hard 524,288) and
  `worker_connections 1024`. Each proxied connection consumes two file descriptors; with 552 concurrent client connections,
  one nginx worker logged 561 `socket() failed (24: No file descriptors available)` errors and clients saw resets.
- **Check:**

  ```bash
  docker exec k3d-shp-serverlb sh -c "grep -E 'worker_(processes|rlimit_nofile|connections)' /etc/nginx/nginx.conf; set -- \$(pgrep -f '[n]ginx: worker'); test \$# -gt 0 || exit 1; for p; do grep 'open files' /proc/\$p/limits; done"
  ```

  Expect `worker_connections 16384;` and worker `open files` limits of `65536` (soft) / `524288` (hard). After the in-place
  change below, expect `65536` / `65536`, because `worker_rlimit_nofile` sets both limits.
- **Result:** the in-place change was made on OCI on 2026-12-26. At 114 requests/s the load test then had 0 failed
  requests; two runs before it had 237 and 322.
- **Rollback:** remove both settings from `k3d-shp.yaml`, delete the cluster with `uninstall-k3d.sh` and create it again
  with `install-k3d.sh`. The installer records the hash of the file; a manual `k3d cluster create` does not, and the next
  installer run then refuses to continue.
- **Existing cluster:** the file is read only when the cluster is created, and `install-k3d.sh` stops when the file differs
  from the recorded hash. It never changes or deletes the running cluster. Until the next creation the limits of the
  running container are raised in place: add `worker_rlimit_nofile 65536;` to `/etc/confd/templates/nginx.tmpl`, set
  `workerConnections: 16384` in `/etc/confd/values.yaml`, run `confd -onetime -backend file -file /etc/confd/values.yaml
  -sync-only`, then `nginx -t` and `nginx -s reload`. This survives a container restart, but not a new container.

## 3. Ports and network

| Port | Where | Rule |
|---|---|---|
| 80, 443 TCP | Internet to the VM | OCI security rules allow `0.0.0.0/0`. k3d's `serverlb` container publishes them and forwards to the node's service load balancer (klipper) where **Envoy Gateway** listens. 80 only redirects to 443 and answers ACME HTTP-01 |
| 22 TCP | Admin addresses to the VM | Only listed CIDRs. No other inbound rule |
| 6443 | `127.0.0.1` | Reached by SSH tunnel only |
| everything else | not published | Data stores, Argo CD, Grafana and Alertmanager have no host port. Admins use `kubectl port-forward` through the tunnel |

Docker inserts its own firewall rules for published ports, so the host firewall is not the control: the OCI network security
group is. The bootstrap test scans the public address from the admin machine and expects exactly 22 (from admin), 80 and 443.
Egress: the node needs GHCR, Object Storage, Vault, Email Delivery, the LLM provider hosts and Let's Encrypt; NetworkPolicy
narrows it per service (GOP-13).

## 4. Persistence across restarts

| Data | Host path | Survives `shp-down` / reboot | Survives `k3d cluster delete` |
|---|---|---|---|
| Cluster state (datastore, tokens, certificates, secrets encryption config) | `/srv/shp/k3s-server` | yes | **yes** (the same file makes the new node the same cluster) |
| Image store (containerd) | `/srv/shp/containerd` | yes, no re-pull after a restart | yes |
| Volumes (`local-path`) | `/srv/shp/storage` | yes | yes |
| Local backups | `/srv/shp/backup` | yes | yes |
| Container writable layers, Docker logs | Docker `data-root` | rebuilt | lost (nothing important lives there) |

The node keeps the name `k3d-shp-server-0`, so `local-path` volumes keep their node affinity. A **disk or VM loss** loses all four
rows: recovery is the off-VM backup (§6) plus a rebuild (ENV-07). `local-path` volumes are plain directories and are not
size-limited; each component sets its own limit (§5) and the disk alert fires at 80%.

## 5. Capacity

**Basis.** 4 OCPU / 24 GB. Requests are what the scheduler reserves; limits cap a pod. Memory limits are summed because a
pod above its limit is killed. All numbers below are **estimated** from the vendors' typical idle and small-load use, not
measured; PRD-12 replaces them with a 3-day measurement. Disk: *volume* is the expected use of the data volume after the
synthetic seed and 3 days of operation, with the cap the component enforces; *image* is the unpacked arm64 image in containerd.

| Component | CPU req (m) | Mem req (Mi) | Mem limit (Mi) | Volume (GB, est.) | Image (GB, est.) | Cap that holds the volume |
|---|---|---|---|---|---|---|
| gateway | 50 | 384 | 512 | - | 0.35 | - |
| scheduling | 150 | 512 | 640 | - | 0.35 | - |
| clinical | 100 | 512 | 640 | - | 0.35 | - |
| document | 50 | 384 | 512 | - | 0.35 | - |
| notification | 50 | 384 | 512 | - | 0.35 | - |
| audit | 50 | 384 | 512 | - | 0.35 | - |
| ai (Python) | 100 | 512 | 768 | - | 0.90 | - |
| ml (Python, scoring) | 50 | 512 | 768 | - | 1.60 | training runs as a Job outside this table |
| web (nginx) | 10 | 32 | 64 | - | 0.06 | - |
| PostgreSQL (scheduling) | 150 | 512 | 768 | 1.0 | 0.40 | `shared_buffers` 128 MB |
| PostgreSQL (Keycloak) | 50 | 256 | 512 | 0.3 | (shared) | - |
| MongoDB | 150 | 1024 | 1280 | 1.5 | 0.80 | WiredTiger cache 0.5 GB |
| Redis | 30 | 128 | 256 | 0.1 | 0.10 | `maxmemory` 128 MB |
| RabbitMQ | 100 | 512 | 768 | 0.3 | 0.30 | disk free limit 1 GB |
| OpenSearch | 250 | 1536 | 2048 | 1.0 | 1.30 | heap 1 GB |
| Keycloak | 150 | 768 | 896 | - | 0.50 | - |
| Ollama (bge-m3 only) | 200 | 1536 | 2048 | 1.3 | 2.00 | model cache only |
| MLflow | 50 | 256 | 512 | 0.5 | 0.70 | - |
| Azurite (audit only) | 20 | 128 | 256 | 0.5 | 0.25 | - |
| Prometheus | 100 | 768 | 896 | 1.5 | 0.30 | 3-day retention, 2 GB size limit |
| Alertmanager | 10 | 48 | 96 | 0.1 | 0.10 | - |
| Grafana | 50 | 192 | 320 | 0.3 | 0.50 | - |
| Loki | 100 | 384 | 640 | 2.0 | 0.15 | 3-day retention, compactor on |
| Tempo | 50 | 256 | 512 | 1.0 | 0.15 | 3-day block retention |
| OpenTelemetry Collector | 50 | 128 | 256 | - | 0.15 | - |
| kube-state-metrics | 20 | 96 | 192 | - | 0.05 | - |
| node-exporter | 10 | 32 | 64 | - | 0.05 | - |
| Exporters (PostgreSQL x2, MongoDB, Redis, OpenSearch) | 50 | 160 | 320 | - | 0.25 | - |
| Argo CD (server, repo, controller, applicationset, redis) | 150 | 768 | 896 | - | 0.45 | - |
| cert-manager | 30 | 128 | 256 | - | 0.15 | - |
| Envoy Gateway | 100 | 384 | 640 | - | 0.30 | - |
| External Secrets Operator | 30 | 96 | 192 | - | 0.10 | - |
| Kyverno | 100 | 384 | 512 | - | 0.40 | - |
| KEDA | 30 | 128 | 256 | - | 0.15 | - |
| Argo Rollouts | 20 | 64 | 128 | - | 0.10 | - |
| k3s add-ons (CoreDNS, metrics-server, local-path, klipper) | 100 | 256 | 384 | - | 0.30 | - |
| Backup CronJobs (one at a time) | 50 | 128 | 256 | 2.0 (local copies) | 0.20 | newest 6 copies |
| ClamAV (GOP-22, **off** in the first deployment) | 0 | 0 | 0 | 0 | 0 | adds 300 m / 1.5 GB / 1 GB when enabled |
| **Cluster total** | **2 810** | **14 672** | **21 088** | **13.4** | **14.86** | |
| Host: OS, Docker, k3s server and kubelet, k3d load balancer | 1 000 | 3 072 | 3 072 | (below) | (below) | reserved, not enforced |
| **Total with host** | **3 810 of 4 000 (95%)** | **17 744 of 24 576 (72%)** | **24 160 of 24 576 (98%)** | | | |

The Ollama CPU figures assume two threads per embedding call (`EMBEDDING_NUM_THREAD`, AI service). That value and the
`EMBEDDING_TIMEOUT_SECONDS` / `EMBEDDING_QUERY_TIMEOUT_SECONDS` limits ([06-data-ai](../03-architecture/detailed-design/06-data-ai.md)
section 1.2) can be overridden in `shp-gitops` (`envs/oci/ai/values.yaml`); measure them on the node before changing them.

Reading the totals:
- **CPU.** Requests plus the host reserve are 3.81 of 4.0 OCPU. The repository rule of GOP-14 ("requests within 3.5") is met by
  the cluster alone (2.81). Peaks above the requests are expected (start-up, backup, OpenSearch indexing) and share the 0.19
  spare plus any idle capacity; they are not guaranteed.
- **Memory.** Requests are 72% of 24 GB. Limits can reach 98%, which is only possible if every pod hits its limit at once;
  the kubelet hard eviction at 500 Mi free and the alert in the observability design protect the host. PRD-12 passes only if
  the measured peak working set is within 80% (19.2 GB), with no OOM kill or eviction.
- If PRD-12 fails, the first cuts are, in order: Ollama (use a hosted embedding call, reverses ADR-0013), OpenSearch (smaller
  heap, 1 GB), Tempo, one PostgreSQL instance (ADR-0022 fallback).

### Disk: does it fit in about 50 GB?

| Item | GB | Basis |
|---|---|---|
| Operating system and Docker engine | 6.0 | estimated |
| k3d node image and Docker layers | 0.5 | estimated |
| Application and platform images in containerd, one copy | 14.9 | estimated (table above) |
| Upgrade headroom: old and new image versions until garbage collection | 3.0 | estimated, bounded by the 70% / 55% kubelet thresholds |
| Volumes (table above, including 2.0 of local backups) | 13.4 | estimated |
| Logs of Docker and the node, k3s datastore | 2.0 | estimated |
| **Total** | **39.8** | |
| Available (about 50, boot volume of the free allowance) | 50.0 | stated by the owner, not verified on the account |
| **Use** | **80%** | at the limit of IAC-25 / PRD-12 (80%) |

It fits **only just**, and only because every image exists once. If images were pulled by the host Docker and imported into
the node (`k3d image import`), each would exist twice, plus the tar file during import: about +14.9 GB to +29.8 GB, which
reaches 54 to 70 GB and **does not fit**. That is why ADR-0021 and ADR-0026 forbid it, and why the registry pull happens in
the node's containerd.

Measured vs estimated: **nothing is measured**. To measure (IAC-25, CIT-14, PRD-12):
`crictl images` and `du -sh /srv/shp/containerd` for the image store after the first full sync; `du -sh /srv/shp/storage/*`
and Prometheus's own `node_filesystem_*` for volumes; `docker system df` for Docker; image sizes are logged by the arm64 caller
workflows (CIT-14). Decision rule: if the measured total exceeds 80% (40 GB), add a block volume mounted at `/srv/shp/storage`
(within the free allowance only if the account's remaining free block storage allows it, checked in IAC-24) or cut the items
above. OCI volumes cannot shrink, so a volume is added only after the number is measured.

## 6. Backup

What leaves the VM is defined in ADR-0022 (PostgreSQL x2, MongoDB, RabbitMQ definitions, Keycloak realm, age-encrypted, to
Object Storage). On k3d, two additions:
- **Cluster state:** before every k3s upgrade and weekly, `/srv/shp/k3s-server` is archived (tar, age-encrypted, to the bucket).
  Without it a rebuilt cluster cannot decrypt old Kubernetes Secrets, though all secrets are re-created from Vault (ADR-0025),
  so its loss costs time and is not data loss.
- **Not backed up:** Redis, OpenSearch (rebuilt), Prometheus, Loki, Tempo (telemetry, 3 days), the image store.
- A backup that does not run is an alert (`backup_last_success_timestamp_seconds` older than 2 hours) and a restore drill is
  in the definition of done (PRD-03).

## 7. Upgrade

| What | How | Risk and rollback |
|---|---|---|
| Applications and platform charts | Pull request to `shp-gitops`; Argo CD syncs; Rollouts canary | Revert the pull request |
| k3s / Kubernetes | One minor version at a time. (1) take a backup and the `k3s-server` archive; (2) `shp-down`; (3) change the pinned image in `k3d-shp.yaml`; (4) `k3d cluster delete shp` (host directories stay), `k3d cluster create --config`; (5) wait for all apps healthy | Restore the archive and the previous image. Rehearsed once in ENV-07 before real use |
| k3d, Docker | Bootstrap script with a new pinned version, run in a `shp-down` window | Previous packages kept; reinstall the old version |
| Ubuntu packages | `unattended-upgrades` for security updates, no automatic reboot. A kernel reboot is done by the owner after `shp-down` | Boot volume backup is not taken; rebuild (ENV-07) |
| Images (GC) | kubelet image garbage collection at 70% / 55% disk | Pinned by digest; a removed image is pulled again |

## 8. shp-up and shp-down

Both scripts live in `shp-infra/bootstrap/`, are idempotent, print what they will do, and act only on objects named `k3d-shp-*`
or labelled `app=shp`. They never run `docker stop` on a list of containers, `docker system prune`, or any command that
matches other names, and they never call OCI APIs. LearnGuard's containers, images, volumes, ports and OCI resources are
outside their reach by construction; a test creates a dummy container named `learnguard-canary` and asserts it is untouched.

`shp-down`:
1. Refuse unless the cluster `shp` exists. Print the current backup age.
2. Run one backup job and wait for it (skip with `--no-backup`, which is logged).
3. Suspend Argo CD auto-sync; scale PostgreSQL, MongoDB, RabbitMQ, OpenSearch to zero and wait for pods to terminate, so each flushes.
4. `k3d cluster stop shp`. Confirm ports 80 and 443 are free and memory has been released; print the time taken.

`shp-up`:
1. Refuse if 80 or 443 is held by a process that is not `k3d-shp-serverlb` (print the holder; for example LearnGuard).
2. If the cluster does not exist, run the install of §2; otherwise `k3d cluster start shp`.
3. Re-enable Argo CD auto-sync; stateful sets scale back; wait until every application is Healthy; run the smoke test.
4. Print the time taken. Target (estimated): stop under 3 minutes, start under 10.

## 9. Option: reuse an existing VM

`shp-infra` Terraform takes `existing_instance_id` (default `null`).
- `null`: create a new A1 instance (shape `VM.Standard.A1.Flex`, 4 OCPU / 24 GB), boot volume size variable (default 50 GB), its
  own network group for SHP, and cloud-init that runs the bootstrap.
- set: **no instance, VNIC, subnet or security list is created, changed or imported.** Terraform only reads the instance and
  creates the SHP-owned resources (buckets, Vault, policy, Email Delivery, budget). The owner opens 80/443 by applying the
  separate, reviewed plan `network-reuse` (a new network security group, attached only if `attach_nsg = true`) and runs the
  bootstrap by SSH. Every plan is read for changes to anything not named `shp-*`; the plan check fails the pull request if one exists.
- Both modes tag every resource `project=shp`; no resource is named or tagged like LearnGuard's.
- Before choosing reuse, IAC-24 measures the free RAM, CPU, disk and ports of that VM; reuse is only valid if the
  capacity of §5 fits next to whatever stays running there.

## 10. Ordered implementation tasks

Each task is a task in `tools/plan/` (existing IDs kept; new IDs marked **new**). "Owner only" marks a step that only the
repository owner can run, because it changes the OCI account or needs a credential no agent may hold.

| # | Task | What | Depends on | Runs |
|---|---|---|---|---|
| 1 | ARC-22..27 | ADR-0021..0026 (this change) | - | agent, done |
| 2 | IAC-24 | Measure the account and any existing VM: free allowance, ports, how LearnGuard starts and stops | - | agent reads, **owner** gives console access or output |
| 3 | IAC-22 | OCI bootstrap: compartment, policy, budget alert, Terraform state location | 1 | code by agent; **owner applies** (`terraform apply`) |
| 4 | IAC-23 | Terraform OCI root: VM (or reuse), network rules, buckets, Vault, dynamic group policy, Email Delivery | 3 | code by agent; plan by agent; **owner applies** |
| 5 | **IAC-28** (new) | Bootstrap scripts: `install-k3d.sh`, `uninstall-k3d.sh`, `k3d-shp.yaml`, self-test | 1 | code and shellcheck by agent; **owner runs on the VM** |
| 6 | ENV-08 | `shp-up` / `shp-down`, canary test, timings | 5 | agent writes; **owner runs on the VM** |
| 7 | CIT-14, CIT-03 | arm64 images to GHCR, sizes recorded | 1 | agent (CI) |
| 8 | GOP-17, GOP-14 | Argo CD bootstrap and single-node sizing from §5 | 5 | agent writes; applied by Argo CD after the owner runs step 5 |
| 9 | GOP-16 | External Secrets Operator + Vault; metadata-address block | 4 | agent writes; **owner creates the first Vault secrets and the bootstrap age key** |
| 10 | GOP-11, GOP-12 | Data stores and broker in `shp-gitops` | 8 | agent |
| 11 | GOP-23 | In-cluster TLS | 10 | agent |
| 12 | OBS-05, OBS-06 (**new**), OBS-07 (**new**), OBS-08 (**new**) | Observability stack, alerts and runbooks, external probe, exporters | 8, 10 | agent; **owner** supplies the Email Delivery credential and approved sender |
| 13 | GOP-18 | Off-VM backups, restore script | 10, 4 | agent writes |
| 14 | GOP-13, GOP-21 | Service wiring, public TLS routes | 10, 11 | agent |
| 15 | ENV-07 | Rebuild from scratch, with the k3s upgrade rehearsal of §7 | 5-14 | **owner** runs on a real VM; agent assists read-only |
| 16 | IAC-25, PRD-12 | Disk budget and 3-day capacity measurement; replace the estimates of §5 | 15 | **owner** keeps the VM running; agent reads metrics |
| 17 | PRD-03, PRD-02 | Restore drill and failure tests | 15 | **owner** |
| 18 | ENV-04 | Runbook for provision, rebuild, switch, backup, restore | 15 | agent |

Never run by an agent: `terraform apply` or `destroy`, any `oci` command that changes the account, the first Vault
secrets, SSH to the VM as an administrator, and anything that touches LearnGuard.
