# ADR-0021: One OCI Ampere A1 VM with k3s as the runtime platform

## Status
**Proposed (2026-12-08)**: task ARC-22. The direction (deploy on OCI, production path) was decided by the user on 2026-12-08;
this record is Accepted when the Solution Architect accepts the design.
When Accepted it supersedes [ADR-0004](0004-azure-first-portable.md) and amends [ADR-0009](0009-cicd-ephemeral-environments.md)
and [ADR-0011](0011-two-environments-local-kubernetes.md). Until then those stay in force.

## Context
- The cloud environments move from Azure to Oracle Cloud Infrastructure (OCI). Traffic is low. The target is still the
  production path, as production-like as one machine allows; a lean demo-only scope was considered and rejected.
- The size is 4 OCPU / 24 GB (Ampere A1, arm64). The team's account holder states that this size is free. Oracle's Always Free
  page, read on 2026-12-08, says 2 OCPU / 12 GB. The difference is **not resolved**: a budget alert and a cost check are
  required (IAC-22, PRD-05).
- LearnGuard, another project, uses the same account. The two systems take turns; they do not run at the same time.
- About 50 GB of block storage is free, and the full stack needs an estimated 40-60 GB. Whether it fits is **not proven**
  until it is measured on arm64 (IAC-25, PRD-12).

## Decision
| Item | Choice |
|---|---|
| Runtime | One OCI Ampere A1 VM running **k3s** (Traefik disabled, NetworkPolicy enforced) |
| Environments | **One** cloud environment on OCI, in place of UAT and prod. Local `kind` stays the development environment |
| Workloads | All services, data stores ([ADR-0022](0022-in-cluster-data-stores-and-backup.md)), Keycloak, RabbitMQ ([ADR-0024](0024-rabbitmq-every-environment.md)), OpenSearch, Ollama (embeddings only), MLflow and observability run in the cluster |
| Exception to "everything in-cluster" | **OCI Object Storage** (documents, knowledge base, audit copy, backups), **OCI Vault** (secrets and keys) and **OCI Email Delivery** (outgoing mail) |
| Delivery | Helm and **Argo CD** (GitOps), Argo Rollouts; **Kyverno** admits only signed images (Audit first, then Enforce) |
| Ingress and TLS | Envoy Gateway and cert-manager (Let's Encrypt). Hostname `<vm-ip>.sslip.io` until a domain exists |
| In-cluster TLS (NFR-SEC3) | An **internal CA in cert-manager** issues certificates to workloads and data stores. Every in-cluster connection uses TLS 1.2+ and the client verifies the server: gateway to service, service to service, and connections to PostgreSQL, MongoDB, Redis, RabbitMQ, OpenSearch, Keycloak, Ollama, MLflow, the audit blob store and the observability back ends. Plaintext listeners are turned off |
| Host and infrastructure | Terraform for the OCI resources SHP owns; an idempotent script installs and removes k3s |
| Sharing the account | A scripted switch (`shp-up` / `shp-down`) releases CPU, memory and ports 80/443 without data loss (ENV-08) |

## Alternatives considered
| Option | Conclusion |
|---|---|
| Stay on ephemeral AKS (ADR-0004, ADR-0009) | Rejected by the user's decision to move to OCI |
| A second VM so the two projects run at once | Rejected for now: it would take A1 quota and block storage from LearnGuard, and OCI block volumes cannot shrink |
| OCI managed Kubernetes (OKE) | Rejected: one node gives no more availability, and its cost and Always Free fit were not checked |
| Managed data services | Rejected: cost; see ADR-0022 |

## Consequences
- **One failure domain.** A VM, disk or availability-domain failure stops the whole system. Zone redundancy (NFR-A3) cannot be
  met; the NFR change request (ARC-28) revises A1, A3, A4, A5, A7, SEC3-SEC8, D3, D4 and C1.
- In-cluster TLS is work to build and operate (GOP-23): trusting the internal CA in every client, renewing certificates and
  reloading them. A service mesh was not chosen, to keep memory and CPU for the workloads. Nothing of this exists yet.
- A public VM replaces private endpoints and a managed control plane: the threat model must be redone (ARC-29).
- The team now operates the host, Kubernetes and the data stores, including patching and restore.
- If the account is charged for the 4/24 size, the owner must choose between paying and reducing to 2/12, which the
  full stack is not sized for.
- A VM's address is part of the hostname, so it must not change; Keycloak's issuer changes if a domain is added later.
