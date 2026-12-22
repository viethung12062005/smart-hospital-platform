# OCI environment operational runbook (ENV-04)

Owner: repository owner. Last reviewed: 2026-12-19. Not yet exercised on the VM.

Day-0 bootstrap, day-2 operations, off-VM backup and restore, post-deploy verification, and the SHP / LearnGuard switch on
the single OCI Ampere A1 VM (4 OCPU / 24 GB, arm64, about 50 GB of free block storage, one k3d cluster `shp`), per ADR-0021
to ADR-0026. Install details are in [oci-k3d-runtime.md](oci-k3d-runtime.md); the disk budget is in
[oci-disk-budget.md](oci-disk-budget.md).

Every command below exists in one of the repositories; paths are relative to a checkout of the repository named in each step.

## 1. Prerequisites

- OCI resources from `shp-infra/oci/bootstrap` (IAC-22) and `shp-infra/oci/env` (IAC-23), applied by the repository owner.
- OCI Vault holds all secrets referenced by `shp-gitops/envs/oci/*.yaml` and `shp-gitops/platform/charts/shp-secrets` (secret
  names only in git; create every Vault secret before the first Argo CD sync so External Secrets Operator reconciles cleanly
  without `SecretSyncedError`, GOP-16, ADR-0025):
  - **In-cluster data stores, brokers & search (`shp-data`, `shp-secrets`):** `keycloak-db-password`,
    `scheduling-db-password`, `mongodb-root-password`, `mongodb-keyfile`, `redis-password`, `rabbitmq-default-user`,
    `rabbitmq-default-pass`, `azurite-audit-account`, `azurite-audit-key`, `smtp-relay-username`, `smtp-relay-password`,
    `opensearch-username`, `opensearch-password`.
  - **Keycloak & OIDC service client secrets (`shp-keycloak`, `shp-secrets`):** `keycloak-admin-password`,
    `keycloak-smtp-password`, `keycloak-client-secret-svc-gateway`, `keycloak-client-secret-svc-scheduling`,
    `keycloak-client-secret-svc-clinical`, `keycloak-client-secret-svc-document`, `keycloak-client-secret-svc-notification`,
    `keycloak-client-secret-svc-audit`, `keycloak-client-secret-svc-ai`, `keycloak-client-secret-svc-ml`.
  - **Service connection URIs, clinical keys, Object Storage & LLM providers (`shp-secrets`):** `clinical-mongodb-uri`,
    `audit-mongodb-uri`, `document-mongodb-uri`, `notification-mongodb-uri`, `ai-mongodb-uri`, `ai-rabbitmq-url`,
    `ml-mongodb-uri`, `ml-rabbitmq-url`, `national-id-enc-key`, `national-id-hash-key`, `s3-access-key`, `s3-secret-key`,
    `deepseek-api-key`, `gemini-api-key`.
  - **Off-VM backups, immutable audit copy & observability (`shp-backups`, `shp-audit-copy`, `shp-secrets`):**
    `backup-age-public-key`, `backup-s3-access-key`, `backup-s3-secret-key`, `audit-s3-access-key`, `audit-s3-secret-key`,
    `grafana-admin-user`, `grafana-admin-password`.
  - Do **not** create `monitoring/grafana-admin` manually with `kubectl create secret`: External Secrets Operator owns
    `monitoring/grafana-admin` (`creationPolicy: Owner`), so a pre-existing unmanaged Secret causes `SecretSyncedError`.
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
   `main`); `SHP_SKIP_ARGOCD=1` skips the Argo CD step. During initial bootstrap before the Gateway `https` listener and
   TLS certificate are programmed, `self_test` logs a skip notice for `https://127.0.0.1` (`SHP_REQUIRE_HTTPS_PROBE=1`
   enforces the probe once DNS and TLS are active).
2. Wait until External Secrets Operator syncs `monitoring/grafana-admin` and all service Secrets from OCI Vault, and every
   Argo CD Application is `Synced` and `Healthy` (waves are listed in `shp-gitops/clusters/oci/projects.yaml`):
   ```bash
   kubectl -n external-secrets get clustersecretstore,externalsecret -A
   kubectl -n argocd get applications.argoproj.io -w
   ```
3. Check the public routes and TLS:
   ```bash
   curl -fsS "https://${SHP_PUBLIC_HOST}/healthz"
   curl -fsS "https://${SHP_PUBLIC_HOST}/idp/realms/shp/.well-known/openid-configuration" | jq -r .issuer
   ```
4. Seed synthetic data only (never real patient data) using role-separated tokens (`--nurse-token` for clinical `Patient`
   and scheduling endpoints C3/S1/S5/S7/S11; `--admin-token` for staff directory endpoints C10, because a single `--token`
   fails with HTTP 403 since `admin` is denied clinical patient data and `nurse` is denied practitioner creation):
   ```bash
   python3 tools/synthetic/seed.py --env cloud --base-url "https://${SHP_PUBLIC_HOST}" \
     --nurse-token "<nurse-access-token>" \
     --admin-token "<admin-access-token>"
   ```

Rebuild after host or cluster corruption: `infra/bootstrap/uninstall-k3d.sh` deletes the cluster and keeps `/srv/shp`
(only `--purge-data` removes it); then repeat this section and, if data is lost, restore (section 4).

## 3. Switching between SHP and LearnGuard (ENV-08)

The two systems take turns on ports 80/443 and never run at the same time. The scripts act only on `k3d-shp-*` objects.

- **Hand the VM to LearnGuard:**
  ```bash
  infra/bootstrap/shp-down.sh --plan
  infra/bootstrap/shp-down.sh          # runs on-demand backup jobs, scales stateful stores to 0, stops cluster shp
  ```
  The on-demand backup iterates `SHP_BACKUP_CRONJOBS` sequentially across the deployed CronJobs
  (`data/backup-postgres-scheduling`, `data/backup-postgres-keycloak`, `data/backup-mongodb`, skipping disabled jobs such as
  `data/backup-rabbitmq` and `data/backup-keycloak-realm`). `--no-backup` skips it.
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
  (`keepLocal`). Nothing renders until the bucket fields and the tool image (`ghcr.io/<owner>/shp-backups`) are filled in.
- **Immutable audit copy** (`shp-gitops/platform/charts/shp-audit-copy`, namespace `data`): CronJob `audit-immutable-copy` every 10 minutes
  copies new audit batches to the locked bucket using `ghcr.io/<owner>/shp-audit-copy`; CronJob `audit-immutable-verify`
  (`verifySchedule`, default `0 3 * * *`) runs the same script (`copy-audit.sh`) with `VERIFY_FULL_BUCKET=true` to verify the full hash chain.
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

## 5. Post-deploy verification (performance & live AI evaluation)

Run after seeding synthetic data (section 2, step 4) from a workstation or CI runner outside the VM:

1. **k6 load and SLO verification (`tests/performance/k6/`, PRD-01 / PRD-10):**
   Export the synthetic role bearer token as `TOKEN` in your shell (never pass tokens in history-logged arguments if avoidable),
   start with `SCENARIO=smoke` (1 minute, 2 RPS), then run `SCENARIO=load` (10 minutes) against the seeded synthetic dataset:
   ```bash
   # With TOKEN set in the shell to a synthetic patient access token:
   k6 run -e BASE_URL="https://${SHP_PUBLIC_HOST}" -e SCENARIO=smoke tests/performance/k6/slots-search.js
   k6 run -e BASE_URL="https://${SHP_PUBLIC_HOST}" -e SCENARIO=smoke tests/performance/k6/booking.js
   k6 run -e BASE_URL="https://${SHP_PUBLIC_HOST}" -e SCENARIO=load tests/performance/k6/find-and-book.js
   # With TOKEN set in the shell to a synthetic nurse access token:
   k6 run -e BASE_URL="https://${SHP_PUBLIC_HOST}" -e PATIENTS="<patient-id-1>,<patient-id-2>" -e SCENARIO=load tests/performance/k6/timeline.js
   ```
   Expected thresholds: `GET /fhir/Slot` p95 < 300 ms (NFR-P1), `POST /fhir/Appointment/$book` p95 < 800 ms (NFR-P2),
   `GET /api/v1/clinical/patients/{id}/timeline` p95 < 500 ms (NFR-P3), HTTP error rate < 0.1%.
2. **Live AI extraction evaluation (`AI-28`, NFR-AI4):**
   With `DEEPSEEK_API_KEY` and `GEMINI_API_KEY` exported in your shell, evaluate the real extraction model chain against the
   labelled synthetic document dataset:
   ```bash
   PYTHONPATH=services/ai/src python3 -m shp_ai.eval.extraction_eval \
     --out docs/05-qa/ai-extraction-eval-report.md --live
   ```
   Expected result: both classification Macro-F1 and field-level F1 report `PASS` (>= 0.85) for the active provider chain.

## 6. Rollback

- **Application or GitOps regression:** revert the commit on `shp-gitops` `main` through a pull request; Argo CD reconciles
  (automated sync with prune and self-heal on `root-oci`).
- **Host or k3d corruption:** section 2, rebuild.

## 7. Checks (monthly and after changes)

- `external-probe.yml` ran within the last 24 hours (GitHub pauses scheduled workflows after 60 days without activity).
- Disk below 80%: `df -h /srv/shp /`, see [oci-disk-budget.md](oci-disk-budget.md).
- The last `audit-immutable-verify` Job completed: `kubectl -n data get cronjob audit-immutable-verify` and `kubectl -n data get jobs`.
- Every alert has a runbook: the `obs-runbooks` workflow (daily) is green.

## 8. GitHub Actions OCI Lifecycle Workflows (`CIT-18`)

All VM operations can be triggered from GitHub Actions without opening port 22 to the internet. Runners dispatch
compressed commands over HTTPS via **OCI Instance Agent Run Command** (`tools/ops/oci-run-cmd.sh` ->
`tools/ops/oci-vm-lifecycle.sh`), serialized by concurrency group `oci-vm-ops` (`cancel-in-progress: false`) and gated to
the repository owner.

### 8.1 Workflows

| Workflow | File | Purpose | Key inputs |
|---|---|---|---|
| `oci-deploy` | `.github/workflows/oci-deploy.yml` | Bootstrap VM, trigger Argo CD deploy/rollout, or sync latest `linux/arm64` GHCR digests into `shp-gitops` via PR | `action` (`bootstrap`, `deploy`, `sync-images-from-main`), `target_app`, `gitops_ref`, `dry_run` |
| `oci-ops` | `.github/workflows/oci-ops.yml` | Day-2 VM & cluster operations with Markdown output in `$GITHUB_STEP_SUMMARY` | `action` (`status`, `start`, `stop-apps`, `stop-cluster`, `logs`, `backup-now`, `smoke-test`), `namespace`, `service`, `tail_lines`, `skip_backup`, `dry_run` |
| `oci-cleanup` | `.github/workflows/oci-cleanup.yml` | Safe prune or guarded teardown (never touches `/opt/shp/_learnguard_archive` or `/opt/shp/backups`) | `scope` (`docker-prune`, `apps-only`, `cluster-keep-data`, `cluster-purge-all`), `confirm` (`CLEANUP-SHP-OCI` or `DESTROY-SHP-OCI`), `dry_run` (default `true`) |

### 8.2 GitHub Environment `oci`, Secrets & Variables

Configure everything in one command from a workstation with `~/.oci/config` and `gh auth login`:

```bash
tools/ops/setup-github-oci-cicd.sh --instance-ocid "<ocid1.instance...>" --public-host "<host>" --dry-run
tools/ops/setup-github-oci-cicd.sh --instance-ocid "<ocid1.instance...>" --public-host "<host>"
```

Required configuration:

- **GitHub Environment:** `oci`
- **Environment `oci` Variables:** `OCI_TENANCY_OCID`, `OCI_COMPARTMENT_OCID`, `OCI_REGION`, `OCI_INSTANCE_OCID`, `GITOPS_APP_ID` (optional, for `sync-images-from-main`; placed in Environment `oci` by default)
- **Environment `oci` Secrets:** `OCI_USER_OCID`, `OCI_FINGERPRINT`, `OCI_PRIVATE_KEY`, `GITOPS_APP_PRIVATE_KEY` (optional, for `sync-images-from-main`; placed in Environment `oci` by default)
- **Repository Variables:** `SHP_PUBLIC_HOST` (also enables `external-probe.yml`)

`OCI_*` secrets must be stored only in the protected `oci` environment (`main` branch only). `setup-github-oci-cicd.sh` places `GITOPS_APP_ID` and `GITOPS_APP_PRIVATE_KEY` in Environment `oci` by default; pass `--gitops-repo-level` to also place them at repository level if `svc-*.yml` `promote-oci` requires repository-level access.

### 8.3 Interactive SSH & Port-Forwarding via OCI Bastion (`CIT-19`)

When interactive debugging or local port-forwarding is needed from an operator workstation (with `~/.oci/config` and an SSH key pair), use `tools/ops/oci-bastion-ssh.sh`. It automatically reuses an existing `ACTIVE` `PORT_FORWARDING` session targeting `<target-private-ip>:22` (if remaining TTL >= `--min-remaining`, default 300s) or creates a new session (default TTL 10800s), and auto-reads Bastion/Instance OCIDs and region from `../oci-vm-handover/OCI_VM_HANDOVER.md` when present (overridable via flags or `OCI_*` env vars):

```bash
# Interactive SSH shell (auto-reuses or creates Bastion session)
tools/ops/oci-bastion-ssh.sh

# One-shot remote command execution (returns the remote command's exit code)
tools/ops/oci-bastion-ssh.sh -- 'kubectl get nodes && df -h /srv/shp'

# Local port-forwarding (repeatable -L, e.g. k3d API or Grafana)
tools/ops/oci-bastion-ssh.sh -L 8443:127.0.0.1:6443

# Print session OCID and copy-pasteable SSH command without connecting (or preview with --dry-run)
tools/ops/oci-bastion-ssh.sh --session-only
tools/ops/oci-bastion-ssh.sh --dry-run
```

### 8.4 Idempotent OCI Vault Secret Bootstrap (`CIT-19`)

Before the first Argo CD sync, populate all 48 OCI Vault secrets referenced by `shp-gitops/envs/oci/secrets.yaml` using `tools/ops/bootstrap-oci-vault-secrets.sh`. By default, re-runs skip existing `ACTIVE` Vault secrets when all related parent and derived secrets already exist so completed bootstraps never overwrite running database credentials; if a partial retry would create derived secrets (`*-mongodb-uri`, `*-rabbitmq-url`, `keycloak-audit-rabbitmq-url`, `azurite-audit-connection-string`, `keycloak-smtp-password`) while their parent password/key secret already exists in Vault, the script refuses loudly to prevent URI/password desync unless `--rotate` is explicitly passed (or the missing derived secret is created using the existing parent value). Secret values are streamed via stdin into `umask 077` temporary JSON files (`file://...`) removed on `EXIT`, so they never appear in `ps` output or terminal logs:

```bash
# Preview the 48-secret CREATE / SKIP plan (never writes or prints secret values)
tools/ops/bootstrap-oci-vault-secrets.sh --vault-ocid "<ocid1.vault...>" --allow-placeholder-external --dry-run

# Day-0 bootstrap with real external credentials exported in the shell
# (SMTP_RELAY_USERNAME, SMTP_RELAY_PASSWORD, S3_ACCESS_KEY, S3_SECRET_KEY, DEEPSEEK_API_KEY, GEMINI_API_KEY)
tools/ops/bootstrap-oci-vault-secrets.sh --vault-ocid "<ocid1.vault...>"

# Initial bring-up with placeholder external SMTP/S3/LLM values (prints a warning listing secrets to replace)
tools/ops/bootstrap-oci-vault-secrets.sh --vault-ocid "<ocid1.vault...>" --allow-placeholder-external
```

Key behaviors:
- Auto-discovers the first `ENABLED` Vault master key if `--key-ocid` is omitted and defaults `--compartment-ocid` to `tenancy` in `~/.oci/config`.
- Generates an `age` backup keypair at `~/.config/shp/backup-age.key` (`0600`, never overwritten if present) when `age-keygen` is installed, or accepts `BACKUP_AGE_PUBLIC_KEY=age1...`.
- Offline verification: `tools/ops/bootstrap-oci-vault-secrets.sh --self-test` (also executed in `.github/workflows/oci-deploy.yml` `lint-and-test`).
