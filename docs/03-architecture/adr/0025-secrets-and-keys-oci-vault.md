# ADR-0025: Secrets and keys in OCI Vault, delivered as Kubernetes Secrets

## Status
**Accepted (2026-12-17)**, decided by the AI agent under delegation from the repository owner. No human Solution Architect
review took place. Task ARC-26. Depends on [ADR-0021](0021-single-oci-vm-k3s.md).

## Context
- Azure Key Vault, the Secrets Store CSI driver and Entra workload identity leave with Azure.
- The user allowed OCI Vault on 2026-12-08.
- NFR-SEC4: no secrets in code, configuration or images; rotation without a redeploy.
- The national ID number is encrypted with a key supplied to `clinical` (CLN-31); losing or silently replacing it makes
  every stored number unreadable.

## Decision
- **OCI Vault holds the master copy** of every secret: database and broker passwords, client secrets, LLM and SMTP
  credentials, the Object Storage key, the backup encryption key and the national ID encryption and hash keys.
- **External Secrets Operator** copies them into Kubernetes Secrets, signing in as the VM's instance principal. The policy
  grants that principal read access to SHP's secrets only. Git holds references, never values.
- **On k3d:** pods reach the instance metadata address (169.254.169.254) through the node container's Docker bridge, so the
  same NAT path applies. The block is therefore a NetworkPolicy (egress deny except the operator) **and** a host rule on the
  `k3d-shp` Docker network, both verified by a pod test in the bootstrap (IAC-23). If the instance principal cannot be
  limited this way, the fallback below is used.
- NetworkPolicy blocks the instance metadata address for every pod except the operator, because on one VM any pod that reaches
  it can act as the instance. While LearnGuard runs on the same VM it shares that identity: the switch (ENV-08) and the
  policy scope must be reviewed in the threat model (ARC-29).
- Kubernetes Secrets are encrypted at rest by k3s (`--secrets-encryption`). The encryption config sits in
  `/srv/shp/k3s-server`, which is backed up before each upgrade (encrypted with age) and never leaves the VM unencrypted.
- **Bootstrap secrets** (the age key, the Argo CD repository credential if any) are created once by the owner with a script
  that reads them from standard input; they are not in git or Terraform state.
- **Rotation:** a new version in Vault is synced automatically. A service that reads a mounted file picks it up; one that
  reads environment variables is restarted by the rollout. Database passwords are rotated with a two-user overlap.
- **National ID keys:** stored in Vault, backed up with it, never generated at runtime outside `dev` and `test`; the key
  version is stored with each record so a new key can be introduced and old rows re-encrypted (CLN-39).

## Alternatives considered
| Option | Conclusion |
|---|---|
| sealed-secrets (encrypted secrets in git) | Fallback if the instance principal or Vault limits do not work out; no external service, but the cluster's sealing key becomes the thing to protect and back up |
| SOPS with age keys | Same trade-off as sealed-secrets with more manual handling |
| Secrets Store CSI driver with the OCI provider | Rejected: mounts per pod and charts already assume environment variables |
| Plain Kubernetes Secrets created by hand | Rejected: not reproducible, no history |

## Consequences
- Rebuilding the environment needs OCI Vault to be reachable and the policy in place (IAC-23).
- Vault limits and any cost must be checked before use (IAC-22).
- Entra "no password" authentication to data stores is gone: passwords exist and must be rotated.
