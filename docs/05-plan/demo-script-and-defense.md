# PRD-08: End-to-End Demo Script and Defense Q&A

> **Status:** Draft for rehearsal (`PRD-09`). Grounded in `ADR-0021`..`ADR-0026`, `docs/04-devops/oci-runbook.md`, `docs/04-devops/oci-observability.md`, `docs/02-requirements/access-control-matrix.md`, `docs/02-requirements/workload-analysis.md`, `docs/03-architecture/detailed-design/`, and `tests/performance/k6/find-and-book.js`.
> **Constraint:** Synthetic data only (`docs/00-synthetic-data.md`). Never use real patient data.

---

## Part 1: End-to-End Demo Script (~15 Minutes)

### Pre-Demo Checklist (T-10 minutes)
- Admin workstation has SSH access to the OCI Ampere A1 VM (4 OCPU / 24 GB, arm64, ~50 GB block storage) and `SHP_PUBLIC_HOST` set (e.g., `<vm-ip>.sslip.io`).
- Synthetic seed tokens for `patient`, `doctor`, `nurse`, `admin`, and `dpo` roles are ready in the operator shell (with staff MFA/TOTP configured in Keycloak `shp` realm).
- Backup terminal open for SSH tunnel to Grafana (`kubectl -n monitoring port-forward ...` over SSH, since Grafana is not exposed publicly per `docs/04-devops/oci-observability.md`).

---

### Step 1: Switch VM from LearnGuard to SHP & Verify Platform (2 minutes)

**Goal:** Show that SHP and LearnGuard cleanly share the single OCI A1 VM on ports 80/443 without touching each other's resources (`ENV-08`, `ADR-0021`).

1. **Hand over ports 80/443 and start k3d cluster `shp`:**
   ```bash
   # On the OCI VM (after LearnGuard has been stopped)
   infra/bootstrap/shp-up.sh
   ```
   - Starts (or creates) only `k3d-shp-*` containers and smoke-tests the Envoy Gateway on port 443.

2. **Verify Argo CD GitOps state (`Synced` and `Healthy`):**
   ```bash
   kubectl -n argocd get applications.argoproj.io
   ```
   - Confirm all waves under `shp-gitops/clusters/oci/projects.yaml` are `Synced` and `Healthy`.

3. **Verify public TLS routes and Keycloak OIDC discovery:**
   ```bash
   curl -fsS "https://${SHP_PUBLIC_HOST}/healthz"
   curl -fsS "https://${SHP_PUBLIC_HOST}/idp/realms/shp/.well-known/openid-configuration" | jq -r .issuer
   ```
   - **Talking point:** Envoy Gateway + cert-manager (Let's Encrypt) terminate TLS at the edge; in-cluster traffic also uses mTLS/TLS via an internal CA (`GOP-23`, `ADR-0021`).

---

### Step 2: Patient Flow — OTP Registration, Slot Search, Idempotent Booking & Document Download (4 minutes)

**Goal:** Demonstrate patient onboarding, high-contention booking safety, asynchronous event fan-out, and time-limited document access (`DOC-07`).

1. **Sign up with OTP:**
   - Patient submits registration in the React PWA (`POST /api/v1/registration`).
   - `clinical` calls `notification` internal OTP endpoint (`POST /internal/v1/otp/send`, `N8`) -> 6-digit HMAC-hashed OTP (5-minute TTL, 5 wrong attempts lock for 15 minutes) -> verified via `POST /internal/v1/otp/verify` (`N9`).
   - Patient claims or creates their FHIR `Patient` profile linked to Keycloak `sub`.

2. **Search free slots (`S8`):**
   - Patient searches cardiology slots (`GET /fhir/Slot?status=free&specialty=cardiology`).
   - **Talking point:** Reads hit Redis cache (5 s TTL) first, falling back to PostgreSQL `scheduling` (`ix_slot_free_by_specialty`).

3. **Book appointment with `Idempotency-Key` & demonstrate conflict handling (`S11`):**
   - Patient books a slot (`POST /fhir/Appointment/$book` with `Idempotency-Key: <uuid>`).
   - **Replay same `Idempotency-Key`:** Returns the exact `201 Appointment` without creating a duplicate booking.
   - **Simulate concurrent booking on the same slot (new `Idempotency-Key`):** PostgreSQL conditional `UPDATE slot SET status = 'busy' WHERE id = ... AND status = 'free'` returns 0 rows -> transaction rolls back -> `409 slot-unavailable` with **3 alternative suggested slots**.

4. **Receive reminder & no-show scoring (`E1` -> `E10`):**
   - Outbox relay publishes `shp.scheduling.appointment-booked.v1` (`E1`) to RabbitMQ exchange `shp-events`.
   - `notification` creates confirmation, T-24h, and T-2h reminders; `ml` scores no-show risk and emits `shp.ml.noshow-scored.v1` (`E10`); if high-risk, `notification` schedules an extra T-6h reminder.
   - `clinical` consumes `E1` to establish the `care_relationships` record.

5. **View finished visit & download released document (`DOC-07`):**
   - Patient views their finished encounter (`GET /fhir/Encounter`, `ENC-READ-PAT` requires `own` + `encounter-finished`) and requests a download link for a released document (`POST /api/v1/documents/{id}/download-url`, `D5`).
   - **Talking point:** Returns a **5-minute presigned S3 URL** to OCI Object Storage (`ADR-0023`); every issued link (and any `403` denial for unreleased documents) is audited (`download-url`).

---

### Step 3: Clinical & AI Flow — Encounter, Break-Glass, Document Release, AI Summary & Extraction (4.5 minutes)

**Goal:** Show clinical workflow, ABAC `care` vs emergency `break-glass`, human-in-the-loop AI extraction, and grounded record summarization.

1. **Nurse check-in & vitals, Doctor encounter (`C11`, `C13`, `C14`, `WEB-21`):**
   - Nurse checks in the appointment (`POST /fhir/Appointment/{id}/$check-in`, `S16`), which emits `E4` -> `clinical` creates `Encounter(arrived)` idempotently.
   - Nurse records vital signs (`Observation`, `C16`) and opens the **Patient Timeline** (`WEB-21`, `GET /api/v1/clinical/patients/{id}/timeline`, `C19` — note: `Timeline` is restricted to `Doctor (Care/BG)` and `Nurse`, showing a partial-data warning if document parts are unavailable).
   - Doctor starts the encounter (`POST /fhir/Encounter/{id}/$start`), records an ICD-10 diagnosis (`Condition`, `C17`), and finishes the encounter (`POST /fhir/Encounter/{id}/$finish`, `C14` — requires >= 1 diagnosis), emitting `E6` -> `scheduling` marks appointment `fulfilled`.

2. **Emergency Break-Glass (`C20`):**
   - Doctor attempts to read a patient with **no** `care` relationship (`GET /fhir/Patient/{otherId}`) -> `403 break-glass-required` (denial audited).
   - Doctor invokes `POST /api/v1/clinical/break-glass` with `patientId` and a mandatory `reason` (>= 20 characters).
   - `clinical` creates a **60-minute TTL session**, emits `break-glass-start` (`purposeOfUse: ETREAT`), and `audit` triggers a DPO alert via `notification` within <= 5 minutes.
   - Doctor can now read the patient's record and timeline (`WEB-21`), with every access audited as `ETREAT`.

3. **Document upload, release & AI extraction (`D1`, `D2`, `D6`, `AI5`, `AI6`):**
   - Nurse/Doctor requests an upload URL (`POST /api/v1/documents/uploads`), uploads a synthetic lab PDF directly to OCI Object Storage via the 10-minute presigned PUT URL, and calls `POST /api/v1/documents/uploads/{uploadId}/complete`.
   - `document` verifies size, SHA-256, and magic bytes, then emits `E8` (`document-uploaded`).
   - `ai` consumes `E8`, reads the file via internal 60-second URL, runs OCR + extraction, and queues it as `needs-review`.
   - Doctor opens the extraction queue (`GET /api/v1/ai/extractions`), reviews/edits fields, and approves (`POST /api/v1/ai/extractions/{id}/review`, `AI6`). `ai` writes `Observation` records to `clinical` **using the doctor's exchanged token** (`derivedFrom = DocumentReference`, `AC-13.1`: no AI-extracted field enters the record without human confirmation).
   - Doctor releases the document to the patient (`POST /api/v1/documents/{id}/release`, `D6`).

4. **AI Record Summary (`AI4`, `WEB-32`):**
   - Doctor triggers `POST /api/v1/ai/patients/{id}/summary` (`Idempotency-Key` header).
   - `ai` exchanges the doctor's token (RFC 8693), fetches clinical data, redacts PII, builds numbered `[E1]..[En]` facts, and calls the LLM router (DeepSeek -> Gemini -> Ollama).
   - **Talking point:** Output is labeled `"Generated by AI, requires doctor review"`; any statement without a valid `sources` citation is stripped; if all LLMs fail, it degrades gracefully to `mode: "structured-timeline"`.

---

### Step 4: DPO & Observability Flow — Audit, Hash Chain, Grafana & Runbooks (3 minutes)

**Goal:** Prove non-repudiation, PHI isolation for DPO/Admin, and full-stack observability.

1. **DPO queries audit log & requests CSV export (`A1`, `A2`, `A3`):**
   - DPO queries `GET /api/v1/audit/events?patientId=...&from=...&to=...` (`Audit/read-patient` is DPO-only; `admin` is denied `patientId` filtering and has break-glass `reason` hidden).
   - DPO requests an async CSV export (`POST /api/v1/audit/exports`) and downloads via `GET /api/v1/audit/exports/{id}` (5-minute presigned link).

2. **DPO reviews break-glass session (`A5`, `A6`):**
   - DPO lists pending sessions (`GET /api/v1/audit/break-glass`) and records a review (`PUT /api/v1/audit/break-glass/{id}` with `If-Match` version header and `{ "decision": "justified", "note": "..." }`).

3. **Verify immutable audit hash chain (`AUD-06`):**
   - Query `GET /api/v1/audit/integrity` (`A4`) to show `status: "ok"`, batch count, and zero breaks.
   - **Talking point:** Every 10 minutes `audit-immutable-copy` copies sealed NDJSON batches to an OCI Object Storage bucket with a **locked retention rule** (`ADR-0023`); `audit-immutable-verify` (`0 3 * * *`) walks the SHA-256 chain (`prevHash + lines`) to detect `content-mismatch`, `missing-batch`, `link-mismatch`, or `fork`.

4. **Grafana RED/SLO dashboards & Alert Runbooks (`OBS-07`):**
   - Open Grafana via SSH tunnel and show:
     - **Service RED** (`OBS-01`) & **SLO and error budget** (`OBS-02`, `PRD-04`) dashboards.
     - **Platform** (`/srv/shp` disk budget < 80%) and **Data stores** (RabbitMQ queue & DLQ depth).
   - Show that every Prometheus alert in `docs/04-devops/oci-observability.md` §7 maps 1-to-1 to a runbook under `docs/04-devops/runbooks/<AlertName>.md` (`OBS-07`, validated in CI by `promtool`).

---

### Step 5: Switch Back to LearnGuard (`shp-down.sh`) (1.5 minutes)

**Goal:** Leave the VM clean for LearnGuard with data persisted and off-VM backups taken.

```bash
# Optional: trigger an on-demand backup before stopping
SHP_BACKUP_CRONJOB=data/backup-postgres-scheduling infra/bootstrap/shp-down.sh
```
- `shp-down.sh` optionally runs an on-demand backup Job, scales stateful stores to `0` so PostgreSQL, MongoDB, and RabbitMQ flush cleanly to `/srv/shp/storage`, and stops only `k3d-shp-*` containers—releasing memory and ports 80/443 without data loss (`ADR-0021`, `ADR-0022`).

---

## Part 2: 12 Defense Review Questions & Grounded Answers

### Q1. Why run the entire cloud environment on a single OCI Ampere A1 VM with k3d instead of managed cloud services (AKS/OKE + managed DBs)?
- **Decision (`ADR-0021`, `ADR-0022`):** Cost and account sharing. The 4 OCPU / 24 GB arm64 Ampere A1 VM (~50 GB block storage) is free for the account and shared with LearnGuard (`shp-up.sh` / `shp-down.sh` swap ports 80/443 without touching each other's resources).
- **Why k3d:** The cluster is one declarative file (`infra/bootstrap/k3d-shp.yaml`) with host directories under `/srv/shp/` for state, containerd, and `local-path` volumes, making cluster rebuilds and project switching fast.
- **Honest trade-offs (`ADR-0021`, `CHANGE-REQUEST.md` / `ARC-28`):** Single failure domain—zone redundancy (`NFR-A3`) and RPO <= 5 min (`NFR-A4`) are explicitly revised in `ARC-28` (proposed RPO <= 1 h, RTO <= 4 h). Control-plane or host restarts cause downtime, and disk budget (~40 GB / 50 GB) requires strict retention caps (3 days for Prometheus/Loki/Tempo) and direct GHCR pulls (no `k3d image import` duplicate copies).

### Q2. How do you guarantee booking correctness and cross-service data consistency without distributed transactions (2PC)?
- **Same-transaction guarantees (`02-db-scheduling.md`, `03-db-clinical-document.md`, `14-sequences.md`):**
  - Booking (`POST /fhir/Appointment/$book`) runs in a single PostgreSQL transaction: acquires an `idempotency_key` + patient advisory lock, checks max future appointments (`BR-03`), executes a conditional `UPDATE slot SET status = 'busy' WHERE id = ... AND status = 'free'`, and inserts the `Appointment`, `resource_history`, and `outbox` rows (`E1`, `E11`) together. Concurrent requests get `409 slot-unavailable` + 3 suggested slots.
  - Updates use optimistic concurrency (`If-Match` / `versionId`), returning `412` on version mismatch or `428` if missing.
- **Cross-service eventual consistency:** A 1-second outbox poller (`SELECT ... FOR UPDATE SKIP LOCKED` in PostgreSQL, partial index `published_at IS NULL` in MongoDB) publishes CloudEvents to RabbitMQ. Consumers use an **inbox table/collection** keyed by CloudEvents `id` to deduplicate at-least-once deliveries.

### Q3. Why RabbitMQ in every environment (`ADR-0024`), and how do you handle ordering, retries, and dead letters?
- **Decision (`ADR-0024`):** Replaces Azure Service Bus (which was untested live) so local `kind` and OCI k3d run the exact same broker.
- **Topology & reliability:** Topic exchange `shp-events` (routing key = event `type`), one durable quorum queue `shp-events.<service>` per consumer with publisher confirms and a dead-letter queue (DLQ).
- **Retries & ordering:** Consumers retry 5 times in-process with backoff before dead-lettering; any non-empty DLQ triggers a Prometheus alert (`ShpRabbitMQDeadLetterQueueNotEmpty.md`). Ordering is guaranteed at the consumer by skipping events whose `version` is not newer than the last processed version, rather than relying on broker queue order alone.

### Q4. How does authentication and service-to-service / AI delegation work in Keycloak (`ADR-0017`)?
- **Interactive users:** OIDC via Keycloak (`shp` realm). Staff (`doctor`, `nurse`, `admin`, `dpo`) must have `amr` containing `mfa` (TOTP step, `IAM-10`), enforced at both Envoy Gateway and every backend service (`15-authorization.md` Layer 1).
- **Audience isolation:** Interactive tokens carry `aud: shp-api`; internal service tokens (via Kubernetes ServiceAccount token client auth in Keycloak 26.8) carry `aud: svc-<target>` and require `azp` + `internal.<target>` on `/internal` routes.
- **AI on-behalf-of (`RFC 8693` token exchange, `PY-02`, `IAM-07`):** When `ai` needs patient or scheduling data, it exchanges the user's token with Keycloak (`scope=exchange-<target>`, `audience=svc-<target>`). The exchanged token preserves the caller's `sub` and `amr`, so `ai` never has broader permissions than the calling user (`NFR-SEC8`).

### Q5. How is the Authorization Matrix enforced, and how do you prevent Admin/DPO access to clinical PHI?
- **Defense in depth (`15-authorization.md`, `contracts/authz/matrix.yaml`):**
  - **Default deny:** Every endpoint requires an explicit `@RequireShpAuthz` rule in `contracts/authz/matrix.yaml`; `AuthorizationEngine.decide` allows a request only when exactly one rule matches and all RBAC + ABAC predicates (`own`, `linked`, `care`, `breakglass`, `released`, `encounter-finished`, `before-2h`) hold.
  - **Generated matrix tests (`SHR-26`):** `AuthzTestGenerator` derives allow/deny test cases for every `(resource, action) x 5 roles x condition` cell from `matrix.yaml`, plus a guard test that fails if any endpoint lacks a matrix rule. Every `403` denial is audited.
  - **PHI isolation:** `admin` and `dpo` have **no** rules for `Patient`, `Encounter`, `Observation`, `Condition`, or `Document`. To let `admin` inspect scheduling changes without exposing clinical `Appointment` data, `GET /fhir/Appointment/{id}/_history` is modeled as a separate non-clinical resource `AppointmentHistory` (`SCH-21`). Similarly, `admin` can read general audit logs with `hide: [reason]`, while `Audit/read-patient` and `Audit:review` (break-glass) are DPO-only.

### Q6. How do you guarantee audit log immutability (`AUD-06`) and off-VM backup durability (`ADR-0022`, `ADR-0023`)?
- **Immutable audit & hash chain (`05-storage-audit-blob.md`, `ADR-0023`):**
  - Services emit `shp.audit.recorded.v1` via outbox; `audit` batches records (every 60 s or 5,000 records) into NDJSON append blobs where each batch header includes `prevBatch` and `prevHash = SHA-256(prevHash + recordLines)`.
  - Every 10 minutes, `audit-immutable-copy` copies sealed batches to an OCI Object Storage bucket with a **locked retention rule** (overwrite/delete rejected). Daily `audit-immutable-verify` (and `AuditVerifyTool` / `GET /api/v1/audit/integrity`, `AUD-06`) walks the chain and detects `content-mismatch`, `missing-batch`, `link-mismatch`, `fork`, or `anchor-mismatch`.
- **Off-VM backups (`ADR-0022`, `oci-runbook.md`):** Hourly CronJobs dump both PostgreSQL instances (`scheduling`, `keycloak`) and MongoDB, encrypt archives with `age` (public key from OCI Vault), and upload them with `.sha256` sidecars to OCI Object Storage (keeping 6 local copies and 30 days daily off-VM). `tools/restore-oci-backup.sh` handles checksum/decryption verification (`--verify-only`) and restore.

### Q7. How are sensitive identifiers (national ID / CCCD) and secrets protected and rotated (`ADR-0025`, `CLN-39`)?
- **National ID protection (`03-db-clinical-document.md`, `CLN-31`, `CLN-39`):** Plaintext national IDs are never stored or logged. `clinical` stores `nationalIdEnc` (AES-256-GCM), `nationalIdLast4`, and a unique partial index on `nationalIdHash` (HMAC-SHA-256) for deduplication.
- **Key delivery & rotation (`ADR-0025`, `CLN-39`):** Both encryption and HMAC keys live in **OCI Vault** (never generated at runtime outside `dev`/`test`; startup fails if missing). External Secrets Operator syncs them into `--secrets-encryption`-protected k3s Secrets using the VM's instance principal (with NetworkPolicy + Docker network rules blocking pod access to `169.254.169.254` except ESO). Each record stores the **key version**, enabling zero-downtime key rotation and background re-encryption.
- **Telemetry PII redaction (`OBS-04`):** A PII-redacting enricher in every service plus an OTel Collector `transform` rule strip sensitive fields before logs reach Loki.

### Q8. How is the arm64 container supply chain secured from commit to cluster admission (`ADR-0026`)?
- **Native arm64 builds:** Images are built natively on GitHub-hosted arm64 runners (no QEMU emulation) and pushed to GHCR.
- **Gates before admission:** Every build runs `hadolint`, Trivy vulnerability scanning (blocking fixable `HIGH` and `CRITICAL` CVEs), generates an SPDX SBOM, and signs the image keyless with **cosign** (GitHub OIDC).
- **Cluster enforcement:** GitOps (`shp-gitops`) deploys **by immutable digest** (`@sha256:...`), and **Kyverno** admission policies reject any image not from the project's GHCR path or lacking a valid workflow signature.

### Q9. How do you monitor the system—and how do you know if the VM itself goes down (`OBS-07`, `OBS-08`)?
- **In-cluster observability (`oci-observability.md`):** OTel Collector gathers OTLP metrics/traces/logs and `/var/log/pods` into **Prometheus** (metrics), **Loki** (logs with `trace_id`), and **Tempo** (traces), visualized in 8 provisioned Grafana dashboards (RED, SLO burn rate, Platform `/srv/shp` disk, Data stores, Delivery, Reminder latency, Backup, Self-monitoring).
- **Actionable alerts & runbooks (`OBS-07`):** Alertmanager routes via OCI Email Delivery; a weekly `Watchdog` email proves the SMTP path. CI (`promtool`) fails if any alert rule lacks a `runbook_url` pointing to an existing file in `docs/04-devops/runbooks/`.
- **External probe (`OBS-08`):** Because an in-cluster Alertmanager cannot report a dead VM, `.github/workflows/external-probe.yml` runs every 5 minutes on GitHub-hosted runners, checking `https://${SHP_PUBLIC_HOST}/healthz`, Keycloak OIDC discovery, and TLS cert expiry (> 14 days), emailing the owner and opening an issue on failure (detects a stopped VM within ~15 minutes).

### Q10. How did you validate performance and plan for 5x and 10x traffic surges (`PRD-10`, `workload-analysis.md`)?
- **Workload model (`workload-analysis.md`):** Peak occurs at 07:00 slot opening: **500 RPS** slot search (`NFR-P1` p95 <= 300 ms) and **50 RPS** booking (`NFR-P2` p95 <= 800 ms) with 20% hot-slot contention.
- **k6 suite (`tests/performance/k6/find-and-book.js`, `PRD-10`):** Models `smoke` (2 RPS), `load` (50 RPS combined), `x5` (250 RPS, 2x latency budget), and `x10` (500 RPS, controlled degradation with `429` accepted and `5xx < 0.1%`). PostgreSQL 16 `EXPLAIN ANALYZE` plans against 1.2M slots / 330k appointments are also verified in CI (`SCH-31`).
- **Scaling mitigations:** At **5x**, Redis slot caching + HPA pod scaling + PostgreSQL read replica absorb read load. At **10x**, a virtual waiting room (queue) at slot opening, per-user rate limiting, and PgBouncer protect write contention and DB connection pools.

### Q11. How do you ensure AI safety, prevent prompt injection / data leakage, and evaluate AI quality (`NFR-SEC8`, `NFR-AI1`..`NFR-AI7`)?
- **Security & privacy (`12-api-ai.md`, `NFR-SEC8`):**
  - On-behalf-of RFC 8693 token exchange ensures AI cannot bypass RBAC/ABAC; RAG retrieval filters chunks by caller role/department.
  - PII is redacted to placeholder tokens (e.g., `[PATIENT_1]`) before leaving to external LLMs (DeepSeek / Gemini).
  - Retrieved/clinical text is isolated in `<document>...</document>` blocks with explicit system instructions to ignore embedded commands, plus input injection filtering (`>= 50` attack samples, `NFR-AI3` target: 0 bypasses).
- **Output validation & graceful fallback:** Every RAG answer requires verified chunk quotes; every summary claim requires valid `[Ek]` record citations (unbacked claims are stripped); booking bot actions require explicit user confirmation (`AI8`, `NFR-AI5`); extraction requires human review (`AI6`). If LLMs fail, RAG falls back to `retrieval-only` and summary falls back to `structured-timeline`.
- **Eval harness (`NFR-AI1`..`NFR-AI7`):** Evaluates every model in the fallback chain on Recall@5 >= 0.8, MRR >= 0.6, groundedness/citation accuracy >= 0.9, extraction F1 >= 0.85, and chatbot completion >= 85%.

### Q12. How is the No-Show ML pipeline kept reproducible, and what are its limitations (`16-mlops.md`)?
- **Synthetic data disclosure (`16-mlops.md` §1):** Trained on ~80,000 synthetic appointments (time-split 18 months train / 6 months validation, fixed seed) because real patient datasets cannot be used. The model card explicitly warns `"trained on synthetic data"`—it demonstrates the MLOps lifecycle, not real clinical predictive power.
- **Reproducibility (`MLO-01`, `MLO-02`):** Separate `Dockerfile.train` with pinned base digest, hashed `requirements-train.lock`, single-threaded deterministic LightGBM, and a shared feature package for training and serving. `reproduce.sh` trains twice in isolated containers and fails if `model.txt` hashes differ.
- **Quality gates & drift (`16-mlops.md` §3–4):** Candidate registration in MLflow requires AUC >= 0.75 (beating LR baseline), subgroup AUC parity (<= 0.07 gap), ECE <= 0.05, p95 <= 100 ms, and no regression (> 0.01 AUC) vs `production`. Weekly PSI checks alert when >= 2 main features or prediction scores exceed `PSI > 0.2` (`ShpMlAlert.md`).
