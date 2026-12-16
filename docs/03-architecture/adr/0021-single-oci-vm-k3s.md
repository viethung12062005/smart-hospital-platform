# ADR-0021: One OCI Ampere A1 VM running k3d (k3s in Docker) as the runtime platform

## Status
**Accepted (2026-12-17)**, decided by the AI agent under delegation from the repository owner. No human Solution Architect
review took place. Task ARC-22. The direction (deploy on OCI, production path) was decided by the owner on 2026-12-08; on
2026-12-17 the owner fixed the size, the runtime (k3d) and the telemetry scope below.
It supersedes [ADR-0004](0004-azure-first-portable.md) and amends [ADR-0009](0009-cicd-ephemeral-environments.md) and
[ADR-0011](0011-two-environments-local-kubernetes.md). The file name keeps `k3s` so existing links stay valid.

## Context
- The cloud environments move from Azure to Oracle Cloud Infrastructure (OCI). Traffic is low. The target is still the
  production path, as production-like as one machine allows.
- The size is **4 OCPU / 24 GB (Ampere A1, arm64)**. The owner confirmed on 2026-12-17 that this size is free for this account;
  the earlier 2 OCPU / 12 GB cost risk is closed. The budget alert and the Cost Analysis record (IAC-22, PRD-05) stay as a
  check, no longer as a gate.
- Runtime is **k3d** (k3s nodes as Docker containers) on that VM. It replaces plain k3s: the cluster is one declarative file,
  can be stopped and recreated with one command, and its ports and volumes are explicit, which makes the SHP / LearnGuard
  switch and the rebuild drill simple. The price is one more layer (Docker) and a second copy of images if used carelessly
  (see Disk).
- LearnGuard, another project, uses the same account. **Never touch its resources.** The two systems take turns on 80/443.
- About 50 GB of block storage is free. The design in [oci-k3d-runtime.md](../../04-devops/oci-k3d-runtime.md) §5 estimates
  about 40 GB used (80%, at the limit); nothing is measured yet. It is called proven only by PRD-12.
- Telemetry must be complete: metrics, logs, traces, dashboards, SLO alerts with runbooks, email alerts and one check from
  outside the VM ([oci-observability.md](../../04-devops/oci-observability.md)).

## Decision
| Item | Choice |
|---|---|
| Runtime | One OCI Ampere A1 VM (4 OCPU / 24 GB) running Docker and **one k3d cluster `shp`**: 1 server node, 0 agents, pinned `rancher/k3s` arm64 image, Traefik off (Envoy Gateway replaces it), metrics-server kept, NetworkPolicy enforced, `--secrets-encryption` |
| Environments | **One** cloud environment on OCI, in place of UAT and prod. Local `kind` stays the development environment |
| Workloads | All services, data stores ([ADR-0022](0022-in-cluster-data-stores-and-backup.md)), Keycloak, RabbitMQ ([ADR-0024](0024-rabbitmq-every-environment.md)), OpenSearch, Ollama (embeddings only), MLflow and the observability stack run in the cluster |
| Exception to "everything in-cluster" | **OCI Object Storage** (documents, knowledge base, audit copy, backups), **OCI Vault** (secrets and keys) and **OCI Email Delivery** (outgoing mail). One probe runs **outside the VM** (GitHub Actions) |
| Ports | k3d's load balancer container publishes host **80 and 443** to the cluster's service load balancer, where Envoy Gateway listens. The Kubernetes API listens on `127.0.0.1:6443` only. SSH is limited to admin addresses by the OCI security rules |
| Persistence | The server state, containerd image store and local-path volumes are **host directories** under `/srv/shp/` mounted into the node. Stopping, rebooting or recreating the cluster keeps data |
| Delivery | Helm and **Argo CD** (GitOps), Argo Rollouts; **Kyverno** admits only signed images (Audit first, then Enforce) |
| Ingress and TLS | Envoy Gateway and cert-manager (Let's Encrypt). Hostname `<vm-ip>.sslip.io` until a domain exists |
| In-cluster TLS (NFR-SEC3) | An internal CA in cert-manager issues certificates to workloads and data stores; clients verify servers; plaintext listeners off (GOP-23) |
| Host and infrastructure | Terraform for the OCI resources SHP owns, with an option to **reuse an existing VM**; an idempotent bootstrap script installs Docker, k3d and the cluster |
| Sharing the account | `shp-up` / `shp-down` start and stop **only** the `k3d-shp-*` containers and release memory and ports 80/443 without data loss (ENV-08). They never act on other containers, images, volumes or OCI resources |
| Images | Nodes pull from GHCR themselves. `k3d image import` and a host-side `docker pull` of application images are **not used** because they keep a second copy on the same disk |

Install, ports, persistence, backup, upgrade and the switch are specified step by step in
[oci-k3d-runtime.md](../../04-devops/oci-k3d-runtime.md).

## Alternatives considered
| Option | Conclusion |
|---|---|
| Plain k3s on the host (the previous version of this ADR) | Replaced by the owner's choice of k3d: simpler recreate and switch; costs Docker memory (about 0.3 GB) and the disk rule above |
| Stay on ephemeral AKS (ADR-0004, ADR-0009) | Rejected by the decision to move to OCI |
| k3d with several agent nodes | Rejected: one machine, no extra isolation, more memory |
| A second VM so the two projects run at once | Rejected: it would take A1 quota and block storage from LearnGuard, and OCI block volumes cannot shrink |
| OCI managed Kubernetes (OKE) | Rejected: one node gives no more availability, and its cost fit was not checked |
| Managed data services | Rejected: cost; see ADR-0022 |

## Consequences
- **One failure domain.** A VM, disk or availability-domain failure stops the whole system. Zone redundancy (NFR-A3) cannot be
  met; the NFR change request (ARC-28) revises A1, A3, A4, A5, A7, SEC3-SEC8, D3, D4 and C1.
- The control plane is one container: restarting Docker or the node is downtime for every service.
- In-cluster TLS is work to build and operate (GOP-23). A service mesh was not chosen, to keep memory and CPU.
- A public VM replaces private endpoints and a managed control plane: the threat model must be redone (ARC-29). Docker's
  published ports bypass host firewall rules written for the INPUT chain; only the OCI security rules and the two published
  ports count, and this is part of the bootstrap test.
- The team now operates the host, Docker, k3d, Kubernetes and the data stores, including patching and restore.
- A k3s upgrade means recreating the k3d node from the same file and the same host directories, one minor version at a time.
- A VM's address is part of the hostname, so it must not change; Keycloak's issuer changes if a domain is added later.
- Capacity is estimated, not measured: PRD-12 may force a change (drop a component or add a volume).
