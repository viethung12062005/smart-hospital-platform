# ADR-0022: Data stores run in the cluster, with backups off the VM

## Status
**Proposed (2026-12-08)**: task ARC-23. Depends on [ADR-0021](0021-single-oci-vm-k3s.md). When Accepted it amends
[ADR-0008](0008-polyglot-persistence.md), [ADR-0014](0014-database-per-service-review.md) and
[ADR-0017](0017-keycloak-identity-everywhere.md).

## Context
The engine choices of ADR-0008 and ADR-0014 stand. What changes is who runs them: on OCI there is no managed PostgreSQL,
MongoDB or Redis in this design, so durability, backup and restore become the team's duty, on a single node.

## Decision
| Store | In-cluster form |
|---|---|
| PostgreSQL | StatefulSet with a persistent volume for `scheduling`; a **second, small instance for Keycloak**, keeping the isolation and separate recovery of ADR-0017 |
| MongoDB | One-member replica set (transactions need a replica set) with authentication; initialised idempotently |
| Redis | Password required; cache and quotas only, not backed up |
| RabbitMQ | Persistent volume and declared definitions (ADR-0024) |
| OpenSearch | Security enabled, persistent volume; the index can be rebuilt from the sources, so it is not backed up |
| Documents, knowledge base, audit | Not databases: see [ADR-0023](0023-documents-kb-audit-storage.md) |

- No store has a NodePort or a public endpoint; NetworkPolicy opens only the designed flows. Authentication is by password or
  client credential from OCI Vault ([ADR-0025](0025-secrets-and-keys-oci-vault.md)), in place of Entra workload identity.
- **Backups leave the VM.** CronJobs dump both PostgreSQL instances and MongoDB, export the RabbitMQ definitions and the
  Keycloak realm, encrypt the files (age) and upload them to an Object Storage bucket. The newest copy is also kept locally.
  A restore script is part of the backup task (GOP-18), and a restore drill proves it (PRD-03).
- **Recovery targets** (proposed in the NFR change request, ARC-28, and not approved yet): RPO <= 1 hour, RTO <= 4 hours.

## Alternatives considered
| Option | Conclusion |
|---|---|
| One PostgreSQL instance with two databases and roles | Possible fallback if memory is short; it couples Keycloak recovery to scheduling |
| Continuous archiving (PostgreSQL WAL, MongoDB oplog) for RPO <= 5 minutes | Deferred: more moving parts; revisit if the owner keeps the current RPO |
| Managed databases | Rejected: cost |
| Block volume snapshots only | Rejected: same provider object, not application consistent, and no protection from a wrong delete inside the database |

## Consequences
- The current NFR-A4 target (RPO <= 5 minutes) is **not met** by periodic dumps.
- A single-member replica set and single instances give no failover: a restart is downtime.
- Disk use must be budgeted per volume (IAC-25).
- Backups that have never been restored do not count: the drill is part of the definition of done.
