# OCI Environment Operational Runbook (ENV-04)

Owner: repository owner. Last reviewed: 2026-12-17.

This runbook covers day-0 bootstrap, day-2 operations, off-VM backup/restore, and SHP/LearnGuard switching on the single OCI Always Free Ampere A1 VM (4 OCPU / 24 GB RAM / 200 GB boot volume, k3d) per ADR-0021 through ADR-0026.

## 1. Prerequisites

- OCI tenancy with `shp-infra/oci/bootstrap` (`IAC-22`) and `shp-infra/oci/env` (`IAC-23`) applied by the repository owner.
- Public DNS A record pointing to the VM public IP and `SHP_PUBLIC_HOST` repository variable set (for `external-probe.yml`).
- OCI Vault secrets populated (Keycloak admin/realm clients, DB passwords, RabbitMQ credentials, Object Storage S3 keys, SMTP/Email Delivery credentials, age backup encryption key).
- SSH access restricted to `admin_cidrs` only.

## 2. Bootstrap from Scratch (Rebuild Procedure)

1. SSH to the OCI VM and install k3d + tools (idempotent):
   ```bash
   sudo /opt/shp/bootstrap/install-k3d.sh
   ```
2. Start the SHP cluster (ensures LearnGuard is stopped so ports 80/443 and RAM are exclusive to SHP):
   ```bash
   /opt/shp/bootstrap/shp-up.sh
   ```
3. Bootstrap Argo CD app-of-apps from `shp-gitops` (`clusters/oci/`):
   ```bash
   kubectl apply -k https://github.com/viethung12062005/shp-gitops/bootstrap/oci
   ```
4. Wait for all Argo CD applications to report `Synced` and `Healthy`:
   ```bash
   kubectl -n argocd get applications.argocd.argoproj.io -w
   ```
5. Verify public routes and TLS:
   ```bash
   curl -fsS "https://${SHP_PUBLIC_HOST}/healthz"
   curl -fsS "https://${SHP_PUBLIC_HOST}/idp/realms/shp/.well-known/openid-configuration" | jq -r .issuer
   ```
6. Seed synthetic data (non-production demo/rehearsal only):
   ```bash
   python3 tools/synthetic/seed.py --base-url "https://${SHP_PUBLIC_HOST}"
   ```

## 3. Switching Between SHP and LearnGuard (ENV-08)

Both stacks share one VM and bind ports 80/443; they never run simultaneously.

- **Switch to LearnGuard**:
  ```bash
  /opt/shp/bootstrap/shp-down.sh   # triggers on-demand off-VM backups, then stops k3d cluster shp
  ```
- **Switch back to SHP**:
  ```bash
  /opt/shp/bootstrap/shp-up.sh     # verifies ports 80/443 free, starts k3d cluster shp, waits for readiness
  ```

## 4. Off-VM Backup and Restore (GOP-18 / GOP-19)

- **Scheduled backups**: `shp-backups` CronJobs run `backup-postgres-scheduling`, `backup-postgres-keycloak`, `backup-mongodb`, `backup-rabbitmq`, and `backup-keycloak-realm`, encrypt archives with `age`, and upload to the private OCI `backups` bucket.
- **Immutable audit copy**: `shp-audit-copy` copies new NDJSON audit batches every 10 minutes to the locked OCI `audit` bucket and runs daily full-bucket hash-chain verification (`VERIFY_FULL_BUCKET=true`).
- **Restore**:
  1. Download the target encrypted archive from OCI Object Storage (`backups` bucket) and decrypt with the offline `age` private key.
  2. Run `shp-gitops/platform/charts/shp-backups/scripts/restore.sh --component <postgres-scheduling|postgres-keycloak|mongodb|rabbitmq|keycloak-realm> --file <decrypted-archive>`.
  3. Verify data integrity and re-run `audit` hash-chain verification.

## 5. Rollback

- **Application / GitOps regression**: revert the commit in `shp-gitops` `main` and let Argo CD reconcile (within 3 minutes).
- **Host / k3d corruption**: run `/opt/shp/bootstrap/uninstall-k3d.sh`, re-run section 2, and restore from the latest off-VM backup (section 4).

## 6. Verification & Monthly Checks

- Confirm `external-probe.yml` ran within the last 24 hours (GitHub pauses scheduled workflows after 60 days of inactivity).
- Verify disk usage stays below 80% (`df -h /`) per [oci-disk-budget.md](oci-disk-budget.md).
- Verify `shp-audit-copy` daily verification CronJob succeeded with exit code 0.
