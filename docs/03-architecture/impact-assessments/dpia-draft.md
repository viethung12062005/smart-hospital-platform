# Data processing impact assessment (DPIA) — draft

> **Status: DRAFT, UNSIGNED, NOT SUBMITTED.** Prepared 2026-12-23 from the repository state on branch
> `ENABLER-sec21-privacy-docs`. It is not approved by the DPO, the Solution Architect or legal counsel, and it has not
> been filed with any authority. Required by TC-NFR-SEC21 before real data is used (the test case cites Article 21 of
> Law 91/2025/QH15, filing within 60 days of first processing, and Article 22, updates every 6 months; **to be confirmed by legal counsel**).
>
> **Synthetic data only.** Every environment today (local kind, the single OCI VM) holds synthetic data only
> (NFR-SEC9, [00-synthetic-data.md](../../00-synthetic-data.md)). This assessment describes the processing **as designed**
> for a future real-data use. It does not describe processing of real people, and no statement below says a control has passed.

Related: [cross-border transfer impact assessment](cross-border-transfer-tia-draft.md) (the TIA covers the transfers
in §6 in detail), [personal-data incident runbook](../../04-devops/runbooks/personal-data-incident.md), [threat model](../threat-model.md), [authorization matrix](../detailed-design/15-authorization.md).

Legend for "Evidence": **design** = a design document on this branch; **code** = a file in this repository; **test** = a
test or test case exists in the catalog (existence only, not a result); **planned** = not built. No row says "verified"
unless a run is attached, and none is in this draft.

---

## 1. Scope and description of the processing

| Item | Description | Evidence |
|---|---|---|
| Controller | `[to be confirmed: legal entity and role]`. The repository owner runs the capstone environment. | [AGENTS.md](../../../AGENTS.md) |
| Processor(s) | OCI (VM, Object Storage, Vault, Email Delivery) as infrastructure; external LLM, push and e-mail providers as listed in §6. Whether each is a processor or a separate controller is `[to be confirmed by legal counsel]`. | [ADR-0021](../adr/0021-single-oci-vm-k3s.md), [ADR-0013](../adr/0013-llm-deepseek-gemini-local-embedding.md) |
| Environments | One cloud environment on one OCI Ampere A1 VM (ADR-0021); local kind for development. | design |
| Users | Patients, doctors, nurses, administrators, DPO, booking staff | [threat-model.md](../threat-model.md) §1.2–1.3, [15-authorization.md](../detailed-design/15-authorization.md) |
| Services that process personal data | `scheduling`, `clinical`, `document`, `notification`, `audit`, `ai`, `ml`; the gateway and Keycloak handle identity | [overview.md](../overview.md), [threat-model.md](../threat-model.md) §2 |

### 1.1 Purposes

| Purpose | Processing | Services | Evidence |
|---|---|---|---|
| Outpatient scheduling and booking | Slots, appointments, patient booking | `scheduling`, `clinical` | [08-api-scheduling.md](../detailed-design/08-api-scheduling.md) |
| Clinical record keeping | FHIR Patient, Encounter, Observation, Condition, AllergyIntolerance | `clinical` | [09-api-clinical.md](../detailed-design/09-api-clinical.md) |
| Clinical documents | Upload, quarantine, storage, download by pre-signed URL | `document` | [ADR-0023](../adr/0023-documents-kb-audit-storage.md) |
| Reminders | Push, SMS, e-mail reminders for appointments | `notification` | [ADR-0020](../adr/0020-fcm-http-v1-without-retries.md); [threat-model.md](../threat-model.md) DF-08 |
| AI assistant, record summaries, document extraction, booking chatbot | Retrieval over the knowledge base and patient records, LLM answers with citations | `ai` | [ADR-0013](../adr/0013-llm-deepseek-gemini-local-embedding.md); [threat-model.md](../threat-model.md) DF-07 |
| No-show prediction (ML) | Scores appointments from de-identified features (IDs and age band) | `ml` | [threat-model.md](../threat-model.md) §1.3, DF-11 |
| Accountability and audit | Who read or changed what; break-glass review | `audit` | [05-storage-audit-blob.md](../detailed-design/05-storage-audit-blob.md); DF-10 |
| Operations and security | Logs, traces, metrics with no PII (NFR-SEC13) | all | [oci-observability.md](../../04-devops/oci-observability.md); DF-12 |

**Gap:** the purpose and legal basis of each purpose are not recorded in one place in the repository. This draft is the
first place that lists them, and counsel must confirm them (§4).

---

## 2. Data subjects

| Group | Why they are in scope | Evidence |
|---|---|---|
| Patients | Clinical records, contact data, documents, appointments, AI conversations | threat-model §1.3 |
| Clinicians and staff (doctors, nurses, administrators, DPO) | Account, role, break-glass reason, audit actor | [15-authorization.md](../detailed-design/15-authorization.md) §5 |
| Third persons named in free text (relatives, other clinicians) | Names can appear in notes and documents and are not always masked (see §5, risk R-7) | [pii.py](../../../libs/python/shp_platform/pii.py) module docstring |

---

## 3. Data categories

From the asset table in [threat-model.md](../threat-model.md) §1.3, with the service that holds each category.

| Category | Examples | Classification | Held in | Sensitive? |
|---|---|---|---|---|
| Clinical records (FHIR) | Conditions, observations, allergies, encounters | PHI + identifiers | MongoDB `clinical` | Yes (health data) |
| Patient contact data | Phone, e-mail, national ID when consented | PII | MongoDB `clinical`, the only service that stores contact | Yes (national ID is more sensitive; see §8, key handling) |
| Clinical documents | PDF, JPEG, PNG of clinical documents | PHI | Object Storage bucket `documents` + MongoDB `document` metadata | Yes |
| Schedules and appointments | Slot, booking, outcome | PII / operational | PostgreSQL `scheduling`; Redis cache | Yes (reveals a visit) |
| AI conversations, extraction jobs, knowledge base | Questions, answers, extracted fields | PHI-derived | MongoDB `ai`, OpenSearch, Object Storage `kb` | Yes |
| ML features and predictions | Patient ID, age band, no-show score | De-identified (per the design) | MongoDB `ml`, Parquet files, MLflow | Pseudonymous (not anonymous) |
| Audit records | Actor, time, action, masked IP, trace ID; no clinical content | Operational | Append blobs + retention-locked bucket | Personal data about staff |
| Authentication data | Tokens, OTP (HMAC-hashed), client credentials | Secret | Keycloak DB; OCI Vault; Kubernetes Secrets | Security data |
| Backups | Database dumps, realm export, broker definitions | PHI + secrets | `/srv/shp/backup` and an Object Storage bucket, age-encrypted | Yes |

Health data is processed. Whether it falls under a separate legal category with stricter rules is `[to be confirmed by legal counsel]`.

---

## 4. Legal basis, necessity and proportionality

| Item | Position in the repository | Status |
|---|---|---|
| Legal basis for clinical record keeping and scheduling | Not stated in the repository | `[to be confirmed by legal counsel]` |
| Legal basis for AI processing | `[to be confirmed by legal counsel]`. What the system implements is consent: an AI-processing consent, versioned (`C32`–`C34`, `E13`), checked before summary, extraction and retries; seeded for synthetic demo patients only | design: [keycloak.md](../../04-devops/keycloak.md) line 143; [consent-rollout.md](../../04-devops/runbooks/consent-rollout.md); code: `services/ai/tests/test_consent.py`, `tools/synthetic/seed_consent.py`. Whether the consent check covers every AI path is not verified in this draft. |
| Legal basis for ML training | Design says training uses de-identified data only (IDs and age band); a consent filter is **missing from the design** per gap G3. A test fixture seeds consent for the training export (`services/ml/tests/test_monitor_retrain.py`); **the export code's filter was not verified in this draft**, so G3 stays open. | open |
| Legal basis for reminders | Not stated in the repository | `[to be confirmed by legal counsel]` |
| Necessity of each category | Not assessed in the repository | open: the owner should justify each field in §3 against its purpose |
| Data minimisation (AI) | Redaction before any external LLM call (§6); push content is minimal (threat-model DF-08) | design + test |
| Data minimisation (ML) | IDs and age band only | design (threat-model DF-11) |

Article numbers are not cited in this draft except those the repository already cites (Articles 21 and 22 of Law
91/2025/QH15 in TC-NFR-SEC21). All other articles are `[to be confirmed by legal counsel]`.

---

## 5. Risks to data subjects

Likelihood and impact are the owner's judgement for this draft: **L** low, **M** medium, **H** high. They are not measured.

| ID | Risk | Source | L / I | Controls in the design (evidence) | Gap or open point |
|---|---|---|---|---|---|
| R-1 | Health data sent to an external LLM without redaction | DF-07-T1 | M / H | Redaction before every external call; the router forces it for external providers ([router.py](../../../libs/python/shp_platform/llm/router.py) module docstring); only `ai` has egress (threat-model) | Known limits of pattern redaction: §6.3. Production callers passing the known names were **not verified** in this draft. |
| R-2 | AI answers reveal records the caller may not see | DF-07-T3/T4 | M / H | Token exchange (RFC 8693) carries the user's identity; security trimming inside the retrieval query | Test exists (TC-SEC-19); result not in this draft |
| R-3 | Prompt injection leads to disclosure or a write | DF-07-T2 | M / H | Input and output validation; tool allowlist; human confirmation for writes | Attack suite target (≥ 50 samples) not shown as run |
| R-4 | Doctor reads a patient without a care relationship (break-glass) | DF-14-T1 | M / H | Reason of 20–500 characters; 60-minute read-only session; DPO review | No revoke call for a session; review is manual |
| R-5 | Audit trail altered | DF-10-T1 | L / H | Append-only; retention lock on the copy; hash chain | Newest batches can change before the locked copy (ADR-0023) |
| R-6 | Personal data in logs or traces | DF-12-T1 | M / M | PII-redacting enricher; collector transform; log-scan tests | Log-scan tests use synthetic values; telemetry retention about 3 days |
| R-7 | Names of third persons in free text are sent to an external provider | §6.3 | H / M | Known names are masked only when the caller passes them | **Not masked** unless listed (§6.3). Open. |
| R-8 | Consent withdrawn but data still scored or trained on | NFR-SEC11/20, gap G3 | M / H | AI consent check (design, tests) | ML path not confirmed (G3); no consent resource in the matrix (G2) |
| R-9 | Backups read or destroyed by a host compromise | DF-16-T2 | M / H | Age encryption; backups off the VM (ADR-0022) | No delete protection specified (G18) |
| R-10 | Single VM failure loses data written since the last backup | R2, G16 | M / M | Backups; restore drill planned | RPO/RTO proposal not approved (G16) |
| R-11 | Shared VM with another project's workloads | R1 (threat-model §6.1) | M / H | None beyond the accepted residual risk; the VM is not isolated by design | Accepted by the owner for synthetic data only; needs a new decision before real data |
| R-12 | Push or e-mail provider receives reminder content or contact data | DF-08 | M / M | Minimal content; TLS; secrets in Vault | Provider region and processing terms not documented; G10 |
| R-13 | Database operators or host administrators read data without an audit | DF-05-T7, DF-15-T8, G7 | M / H | Access controls on the VM (SSH from `admin_cidrs`) | Not covered by the application audit (G7) |
| R-14 | Data subject cannot exercise rights (access history, copy, withdrawal) | NFR-SEC11/12 | M / M | Consent and access-history features are designed | No `Consent` or `DataSubjectRequest` resource in the matrix (G2) |
| R-15 | Non-production data becomes real | NFR-SEC9 | L / H | Synthetic-only rule; local cluster without NetworkPolicy (G5) | Enforcement is by process; no technical gate on real data is documented |

---

## 6. Recipients and transfers

The full transfer analysis is in the [TIA draft](cross-border-transfer-tia-draft.md). Summary:

| Recipient | What it receives | Outside Vietnam? | Evidence |
|---|---|---|---|
| DeepSeek API | Redacted prompts and retrieved chunks (primary LLM) | Yes, the endpoint is `api.deepseek.com`; hosting location not documented | [settings.py](../../../services/ai/src/shp_ai/settings.py); [ADR-0013](../adr/0013-llm-deepseek-gemini-local-embedding.md) |
| Gemini (free tier) | Redacted prompts (fallback) | Yes, `generativelanguage.googleapis.com`; ADR-0013 notes that data may be used to improve the product | same |
| Firebase Cloud Messaging (Google) | Push reminders via `fcm.googleapis.com` | Yes (location not documented) | [ADR-0020](../adr/0020-fcm-http-v1-without-retries.md) |
| SMS provider | None in production: the SMS channel is a fake only | Not decided | [status.py](../../../tools/plan/status.py) NTF-12 |
| E-mail | OCI Email Delivery (ADR-0021); a Gmail SMTP adapter exists behind the channel port (NTF-12) | Region not documented for OCI Email Delivery; Google's location not documented for Gmail | ADR-0021; status.py NTF-12 |
| OCI (VM, Object Storage, Vault) | All stored data | The region value is **not in this repository** (Terraform variable `region`) | ADR-0021, ADR-0023, ADR-0025 |
| Let's Encrypt | Domain name for certificates; no personal data | Location not documented | ADR-0021 |
| GitHub, GHCR | Source and images; synthetic data only | Location not documented | [threat-model.md](../threat-model.md) DF-13 |

Ollama (self-hosted, in-cluster) receives unredacted text only in the dev profile; on OCI it runs embeddings only
([ADR-0013](../adr/0013-llm-deepseek-gemini-local-embedding.md)). It is not a recipient outside the platform.

---

## 7. Retention

| Data | Retention in the design | Evidence | Status |
|---|---|---|---|
| AI conversations and messages | 30 days (TTL) | [dod-audit.md](../../05-plan/dod-audit.md) AI-12 | Stated; not verified in this draft |
| Audit records (TTL index) | 365 days on `occurredAt` | [services/audit/README.md](../../../services/audit/README.md) line 42 | Stated; the locked copy's retention period is **not stated** |
| Reminders | TTL index `ttl_reminder_90d` (90 days) | [dod-audit.md](../../05-plan/dod-audit.md) line 592 | Stated |
| Break-glass session | 60 minutes, then expires | threat-model DF-14-T1 | Stated |
| Telemetry (logs, traces) | About 3 days | threat-model DF-12-T4 | Stated |
| Clinical records | "Retention periods per record type" (NFR-SEC19); the retention table **was not found** in this repository | threat-model §5, NFR-SEC19 | **Open** |
| Documents | Not stated | — | **Open** |
| Backups | Not stated | threat-model G18 | **Open** |
| ML training data and predictions | Not stated | — | **Open** |
| Keycloak event logs | Not stated | threat-model G6 | **Open** |

---

## 8. Controls and their evidence

Evidence is the existence of a design, code or test. **No row below is marked passed.**

| Control | Design | Code or test present | Run result |
|---|---|---|---|
| Synthetic-only rule | [00-synthetic-data.md](../../00-synthetic-data.md) | `tools/synthetic/` generators | not applicable to real data |
| Authentication and authorization on every endpoint | [15-authorization.md](../detailed-design/15-authorization.md) | `@RequireShpAuthz` (CI blocks endpoints without it, [AGENTS.md](../../../AGENTS.md)) | not in this draft |
| Redaction before external LLM | [06-data-ai.md](../detailed-design/06-data-ai.md), ADR-0013 | `libs/python/tests/test_pii_*.py` | not in this draft |
| Break-glass with reason and review | [break-glass-review.md](../../04-devops/runbooks/break-glass-review.md) | (see catalog) | not in this draft |
| Audit hash chain and locked copy | threat-model DF-10; ADR-0023 | `security.yaml` line 55 | not in this draft |
| National ID encryption and key versioning | ADR-0025 | status.py CLN-39 (reports a PR) | not in this draft |
| Secrets in OCI Vault, delivered by External Secrets | ADR-0025 | — | not in this draft |
| Pre-signed URLs for documents (short expiry) | ADR-0023 | not checked in this draft | not in this draft |
| Consent check for AI processing | consent-rollout runbook | `services/ai/tests/test_consent.py` | not in this draft |
| Log scanning for PII | NFR-SEC13 | catalog TC-SEC-01/11/12 | not in this draft |

---

## 9. Remaining gaps (from the threat model and this review)

| Gap | Summary | Owner (proposed) |
|---|---|---|
| G2 | No consent or data-subject-request resource in the authorization matrix | SA / IAM |
| G3 | ML design has no consent filter described; a test fixture seeds consent but the export filter was not verified | SA / ML |
| G4 | Model artifacts in MLflow are not described as signed | SA / MLOps |
| G6 | Keycloak event-log retention not recorded | SA / DevOps |
| G7 | Database and host operator access not in the application audit | SA / DevOps |
| G8 | No third-party penetration test before real data | PM / SA |
| G9 | Cross-border transfer impact assessment (this draft is the start) | SA / DPO |
| G10 | Push and e-mail sender configuration not specified in this repository | DevOps |
| G13 | Export size limits for the audit export | SA / DPO |
| G14 | Controls designed with tests, but runs not attached | PRD-06 review |
| G16 | RPO/RTO proposal not approved | SA / owner |
| G18 | Backup bucket has no delete protection | SA / DevOps |
| New | Retention table for clinical records and documents not found | SA / DPO |
| New | Legal basis per purpose not recorded (§4) | DPO / counsel |
| New | Production callers of the known-name map were not verified (§5, R-7) | SA |

---

## 10. Conclusion and approvals

**Conclusion: not yet possible.** The processing cannot be judged acceptable for real data until the open items in §4,
§7 and §9 are closed and the controls in §8 have run results attached. Real data is not to be used in any environment until this assessment is approved.

| Role | Name held outside the repository | Date | Decision |
|---|---|---|---|
| DPO | | | |
| Solution Architect | | | |
| Legal counsel | | | `[to be confirmed by legal counsel]` |
| Repository owner | | | |

*This draft is unsigned. Nothing in it has been submitted to any authority.*
