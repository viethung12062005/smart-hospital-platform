# OCI environment operational runbook (ENV-04)

Owner: repository owner. Last reviewed: 2026-12-17. Not yet exercised on the VM.

Day-0 bootstrap, day-2 operations, off-VM backup and restore, and the SHP / LearnGuard switch on the single OCI Ampere A1 VM
(4 OCPU / 24 GB, arm64, about 50 GB of free block storage, one k3d cluster `shp`), per ADR-0021 to ADR-0026. Install details
are in [oci-k3d-runtime.md](oci-k3d-runtime.md); the disk budget is in [oci-disk-budget.md](oci-disk-budget.md).

Every command below exists in one of the repositories; paths are relative to a checkout of the repository named in each step.

## 1. Prerequisites

- OCI resources from `shp-infra/oci/bootstrap` (IAC-22) and `shp-infra/oci/env` (IAC-23), applied by the repository owner.
- OCI Vault holds the secrets listed in `shp-gitops/README.md` and in `shp-gitops/envs/oci/*.yaml` (names only in git),
  for example `keycloak-db-password`, `scheduling-db-password`, `mongodb-root-password`, `mongodb-keyfile`, the backup
  secrets `backup-age-public-key`, `backup-s3-access-key`, `backup-s3-secret-key` (GOP-16, ADR-0025).
- SSH is limited to the admin addresses by the OCI security rules.
- For the external probe: repository variable `SHP_PUBLIC_HOST` set; until then `.github/workflows/external-probe.yml` is off.

## 2. Bootstrap from scratch (also the rebuild procedure)

On the VM, as root, from a checkout of this repository (the same scripts are in `shp-infra/scripts/bootstrap/`, IAC-28):

1. Preview, then install Docker, k3d, kubectl, helm, create `/srv/shp/*`, create the cluster from
   `infra/bootstrap/k3d-shp.yaml`, install Argo CD with `shp-gitops/bootstrap/argocd-values-oci.yaml` and apply the root
   Application `shp-gitops/bootstrap/root-oci.yaml` (app-of-apps over `clusters/oci`, GOP-17). Idempotent; it refuses to run
   if ports 80/443 are taken (stop LearnGuard first, section 3) or less than 20 GB is free:
   ```bash
   infra/bootstrap/install-k3d.sh --plan
   infra/bootstrap/install-k3d.sh
   ```
   The gitops source is `SHP_GITOPS_REPO` / `SHP_GITOPS_REF` (default `https://github.com/viethung12062005/shp-gitops.git`,
   `main`); `SHP_SKIP_ARGOCD=1` skips the Argo CD step.
2. Create the Grafana admin Secret that the observability wave waits for (from `shp-gitops/README.md`, "Argo CD on the OCI VM"):
   ```bash
   kubectl create namespace monitoring
   read -rsp "Grafana admin password: " pw; echo
   printf '%s' "$pw" | kubectl -n monitoring create secret generic grafana-admin --from-literal=admin-user=admin --from-file=admin-password=/dev/stdin; unset pw
   ```
3. Wait until every Application is `Synced` and `Healthy` (waves are listed in `shp-gitops/clusters/oci/projects.yaml`):
   ```bash
   kubectl -n argocd get applications.argoproj.io -w
   ```
4. Check the public routes and TLS:
   ```bash
   curl -fsS "https://${SHP_PUBLIC_HOST}/healthz"
   curl -fsS "https://${SHP_PUBLIC_HOST}/idp/realms/shp/.well-known/openid-configuration" | jq -r .issuer
   ```
5. Synthetic data only (never real patient data), with a token for the roles:
   ```bash
   python3 tools/synthetic/seed.py --env cloud --base-url "https://${SHP_PUBLIC_HOST}" --token "<access token>"
   ```

Rebuild after host or cluster corruption: `infra/bootstrap/uninstall-k3d.sh` deletes the cluster and keeps `/srv/shp`
(only `--purge-data` removes it); then repeat this section and, if data is lost, restore (section 4).

## 3. Switching between SHP and LearnGuard (ENV-08)

The two systems take turns on ports 80/443 and never run at the same time. The scripts act only on `k3d-shp-*` objects.

- **Hand the VM to LearnGuard:**
  ```bash
  infra/bootstrap/shp-down.sh --plan
  infra/bootstrap/shp-down.sh          # optional on-demand backup, scales the stateful stores to 0, stops cluster shp
  ```
  The on-demand backup runs a Job from the CronJob named by `SHP_BACKUP_CRONJOB` (default `backup/shp-backup`). The deployed
  CronJobs are `data/backup-postgres-scheduling`, `data/backup-postgres-keycloak` and `data/backup-mongodb`, so set for example
  `SHP_BACKUP_CRONJOB=data/backup-postgres-scheduling`; with the default the script logs "not found" and continues.
  `--no-backup` skips it.
- **Take the VM back for SHP:**
  ```bash
  infra/bootstrap/shp-up.sh            # starts or creates cluster shp, smoke-tests the gateway on 443
  ```

## 4. Off-VM backup and restore (GOP-18, GOP-19)

- **Scheduled backups** (`shp-gitops/platform/charts/shp-backups`, values in `envs/oci/backups.yaml`): one CronJob per
  enabled job in namespace `data`, hourly and ten minutes apart: `backup-postgres-scheduling` (`5 * * * *`),
  `backup-postgres-keycloak` (`15 * * * *`), `backup-mongodb` (`25 * * * *`). `backup-rabbitmq` and `backup-keycloak-realm` exist in the
  chart but are **disabled** on OCI. Archives are encrypted with `age` (public key from Vault) and uploaded to the bucket set in
  `envs/oci/backups.yaml`; 2 days of hourly and 30 days of daily copies stay in the bucket, the newest 6 stay locally
  (`keepLocal`). Nothing renders until the bucket fields and the tool image are filled in.
- **Immutable audit copy** (`shp-gitops/platform/charts/shp-audit-copy`, namespace `data`): CronJob `audit-immutable-copy` every 10 minutes
  copies new audit batches to the locked bucket; CronJob `audit-immutable-verify` (`verifySchedule`, default `0 3 * * *`)
  runs the same script (`copy-audit.sh`) with `VERIFY_FULL_BUCKET=true` to verify the full hash chain.
- **Check backups:** `kubectl -n data get cronjobs,jobs`; procedure and expected output in `shp-gitops/docs/backup-restore-oci.md` §1.
- **Restore** with `shp-gitops/tools/restore-oci-backup.sh` (full drill in `shp-gitops/docs/backup-restore-oci.md` §2).
  Destructive steps are run by the human operator; for a drill, point the target variables at a scratch instance.
  1. Download the archive and its `.sha256` sidecar from the bucket (`aws --endpoint-url <s3-endpoint> s3 cp ...`).
  2. Preview, then check the checksum and that the archive decrypts, then restore:
     ```bash
     ./tools/restore-oci-backup.sh --file ./<archive>.age --identity <age-identity-file> --dry-run
     ./tools/restore-oci-backup.sh --file ./<archive>.age --identity <age-identity-file> --verify-only
     ./tools/restore-oci-backup.sh --file ./<archive>.age --identity <age-identity-file>
     ```
     `--component` (`postgres`, `mongodb`, `rabbitmq`, `keycloak`) defaults to the one in the file name; the target is taken
     from the environment (`PGHOST PGPORT PGUSER PGDATABASE PGPASSWORD` for PostgreSQL, `MONGO_URI` for MongoDB).
  3. Expect `done: <component> restored`, then check the data and let the next `audit-immutable-verify` run succeed.

## 5. Rollback

- **Application or GitOps regression:** revert the commit on `shp-gitops` `main` through a pull request; Argo CD reconciles
  (automated sync with prune and self-heal on `root-oci`).
- **Host or k3d corruption:** section 2, rebuild.

## 6. Checks (monthly and after changes)

- `external-probe.yml` ran within the last 24 hours (GitHub pauses scheduled workflows after 60 days without activity).
- Disk below 80%: `df -h /srv/shp /`, see [oci-disk-budget.md](oci-disk-budget.md).
- The last `audit-immutable-verify` Job completed: `kubectl -n data get cronjob audit-immutable-verify` and `kubectl -n data get jobs`.
- Every alert has a runbook: the `obs-runbooks` workflow (daily) is green.
