# STRIDE threat model — Smart Hospital Platform

> Tasks: **ARC-08** (first version, depends on ARC-04) and **ARC-29** (redone for one public OCI VM). The C4 views this
> model walks through are in [architecture-diagrams.md](architecture-diagrams.md) §1–§4.
>
> Status: **Draft for review.** This is a design-level threat model, not a penetration-test report. It covers the
> accepted OCI design ([ADR-0021](adr/0021-single-oci-vm-k3s.md) to [ADR-0026](adr/0026-arm64-supply-chain.md),
> [oci-k3d-runtime.md](../04-devops/oci-k3d-runtime.md)), which is **not built or measured yet** and had no human
> Solution Architect review. Every control below is a design requirement until the test catalog and the PRD-06
> security review hold the evidence.
>
> The platform processes health data, so the model assumes real patient data even though every environment uses
> synthetic data only (NFR-SEC9). Requirements are taken from
> [non-functional-requirements.md](../02-requirements/non-functional-requirements.md) §4 (NFR-SEC1–SEC9) and from
> the SRS source [60-nfr.yaml](../02-requirements/srs/content/60-nfr.yaml) (NFR-SEC10–SEC21, added in SRS v0.9).
> Test cases are the ones in [security.yaml](../06-testing/catalog/security.yaml) and
> [nfr.yaml](../06-testing/catalog/nfr.yaml).

Contents: [1. Method and scope](#1-method-and-scope) · [2. Data flows](#2-data-flows) ·
[3. Threat tables per flow](#3-threat-tables-per-data-flow) · [4. STRIDE coverage](#4-stride-coverage) ·
[5. Traceability to NFR-SEC](#5-traceability-to-nfr-sec) · [6. Residual risks and gaps](#6-residual-risks-assumptions-and-gaps) ·
[7. Review](#7-review-and-maintenance)

---

## 1. Method and scope

### 1.1 Method

The model uses the C4 container view ([architecture-diagrams.md](architecture-diagrams.md) §2) and the trust zones
in §4. Every arrow that carries data across a boundary becomes a **data flow** (DF-01 … DF-14). For each flow the
table lists the credible **S**poofing, **T**ampering, **R**epudiation, **I**nformation-disclosure, **D**enial-of-service
and **E**levation-of-privilege threats, the control that resists it, and the requirement/test that proves the control.

A mitigation is only listed when it exists in a design document in this repository. Where a threat has no mapped
NFR-SEC item, the row says so instead of inventing one. Section 6 records the gaps this review found.

### 1.2 Scope and shared responsibility

| In scope (this repository) | Out of scope / provider responsibility |
|---|---|
| Browser ↔ edge ↔ gateway ↔ service requests; OIDC login | Physical security, hypervisor, OCI network fabric |
| Service ↔ service `/internal` calls; event bus (RabbitMQ); in-cluster data stores | OCI Object Storage, Vault and Email Delivery service internals |
| The VM host, Docker, k3d, SHP's OCI network and IAM rules, backups | LearnGuard's application (in scope only as a co-tenant threat, DF-15) |
| Object Storage pre-signed upload/download; audit pipeline; AI/LLM egress | The external LLM provider's model integrity and training data |
| Notification provider egress; ML training/serving; telemetry | Upstream security of Keycloak's own dependencies (patched by the team, ADR-0017) |
| CI/CD supply chain; break-glass; admin/DPO operations | Third-party penetration test (recommended before real data, Master Test Plan) |

The local kind cluster is a **development** environment: NetworkPolicy is disabled and there is no retention-locked
store (architecture-diagrams §9). The controls in this model are those of the single OCI environment; local
environments contain synthetic data only (NFR-SEC9).

### 1.3 Assets and classification

| Asset | Classification | Owner | Where it lives |
|---|---|---|---|
| FHIR clinical records (Patient, Encounter, Observation, Condition, AllergyIntolerance) | PHI + identifiers | clinical | MongoDB `clinical` |
| Patient contact data (phone, email, national ID when consented) | PII | clinical | MongoDB `clinical`; the only service that stores contact |
| Clinical documents (PDF/JPEG/PNG) | PHI | document | Object Storage bucket `documents` + MongoDB `document` metadata |
| Schedules, slots, appointments | PII / operational | scheduling | PostgreSQL `scheduling`; Redis slot cache |
| Audit records | Operational, no clinical content | audit | Append blobs on Azurite + retention-locked Object Storage bucket |
| AI conversations, extraction jobs, knowledge base | PHI-derived | ai | MongoDB `ai` + OpenSearch + Object Storage bucket `kb` |
| ML features and predictions | De-identified (IDs + age band) | ml | MongoDB `ml`, Parquet files, MLflow |
| Tokens, client credentials, provider keys | Secret | IdP / OCI Vault | Keycloak DB; OCI Vault; Kubernetes Secrets (copied by External Secrets Operator) |
| Source, images, SBOM, signatures | Supply chain | CI | GitHub, GHCR, Argo CD |
| Database dumps, realm export, broker definitions, cluster state | PHI + secrets | operations | `/srv/shp/backup` and an Object Storage bucket, age-encrypted |
| VM, Docker daemon, `/srv/shp`, instance principal | Everything above | repository owner | One OCI Ampere A1 VM, shared with LearnGuard |

### 1.4 Trust boundaries

| Zone | Contains | Crossing control |
|---|---|---|
| Z0 untrusted | Browser, the Internet, the external probe | OCI security rules (80/443 from anywhere, 22 from `admin_cidrs` only), TLS, rate limiting. There is **no WAF** |
| Z1 edge | k3d load balancer, Envoy Gateway (Let's Encrypt certificate) | Only `/`, `/fhir`, `/api` (and Keycloak at `/idp`) routed; `/internal` has no gateway route |
| Z2 application | web, gateway, business services, `/internal` APIs, Keycloak | Services re-validate the token; label-based NetworkPolicy; Keycloak service credentials |
| Z3 data | PostgreSQL, MongoDB, Redis, RabbitMQ, OpenSearch, Azurite | No NodePort or host port; NetworkPolicy; per-store credentials; TLS from the cert-manager internal CA |
| Z4 controlled external | LLM API, push/SMS/email, OCI Object Storage, Vault, Email Delivery, GHCR | Egress narrowed per service by NetworkPolicy |
| ZH host | Ubuntu, Docker daemon, `/srv/shp`, instance metadata, LearnGuard containers | SSH keys and `admin_cidrs`; API server on `127.0.0.1:6443`; metadata address blocked for pods |

### 1.5 Rating and priority

Priorities reuse the Master Test Plan definitions instead of introducing a second rubric
([10-test-plan.yaml](../06-testing/content/10-test-plan.yaml), "Testing strategy"):

| Priority | Meaning in this model |
|---|---|
| **P0** | Patient-data disclosure, authorization bypass, audit integrity, AI safety or patient safety. A failing control blocks release. |
| **P1** | Remaining Must functions and the performance/availability NFRs. Fix before the end of the sprint. |
| **P2** | Should/Could functions and secondary UI. May move to a later sprint. |

The threat ID carries the priority, for example `DF-01-T4` **(P0)**.

### 1.6 Reading a threat row

`Trace` uses `NFR-SECn` for the requirement and `TC-…` for a catalog test. `n/a` in the trace column means the design
has no NFR-SEC item for that threat; the control still exists and is named in the mitigation. Section 6 records those
cases as gaps rather than silently assigning a requirement.

---

## 2. Data flows

```mermaid
flowchart LR
  U(["User browser"])
  EDGE["Envoy Gateway / api-gateway"]
  IDP["Keycloak OIDC"]
  SVC["Business services<br/>scheduling · clinical · document<br/>notification · audit"]
  AI["ai"]
  ML["ml"]
  INT["/internal/v1/**"]
  DATA[("Postgres · MongoDB · Redis<br/>OpenSearch · MLflow")]
  OS[("OCI Object Storage<br/>private buckets")]
  VAULT["OCI Vault"]
  HOST["VM host · Docker<br/>LearnGuard co-tenant"]
  BUS[["RabbitMQ<br/>CloudEvents"]]
  LLM["External LLM<br/>DeepSeek / Gemini"]
  PROV["Push / SMS / Email"]
  OBS["OTel Collector<br/>Loki · Tempo · Prometheus · Grafana"]
  CICD["GitHub Actions + GHCR + Argo CD"]

  U -- "DF-01 HTTPS API" --> EDGE
  U -. "DF-02 OIDC + PKCE" .-> IDP
  EDGE -- "DF-03 JWT forward" --> SVC
  SVC -- "DF-04 service token" --> INT
  SVC -- "DF-05 read/write" --> DATA
  SVC -- "DF-06 outbox → inbox" --> BUS
  AI -- "DF-07 redacted prompts" --> LLM
  AI -- "DF-07 retrieval / OBO" --> DATA
  SVC -- "DF-08 reminders" --> PROV
  U -. "DF-09 pre-signed upload/download" .-> OS
  SVC -- "DF-10 audit events" --> BUS
  BUS -- "DF-10 audit" --> SVC
  ML -- "DF-11 features / predictions" --> DATA
  SVC -- "DF-12 OTLP" --> OBS
  CICD -- "DF-13 signed image" --> SVC
  SVC -- "DF-14 break-glass / admin" --> IDP
  HOST -. "DF-15 host and co-tenant" .-> SVC
  DATA -- "DF-16 encrypted backups" --> OS
  VAULT -- "DF-17 secrets via ESO" --> SVC
```

| Flow | From → to | Data | Boundary crossed | Primary controls |
|---|---|---|---|---|
| DF-01 | Browser → Envoy Gateway → gateway → service | FHIR/API requests and responses, PII/PHI | Z0 → Z1 → Z2 | TLS, OIDC bearer token, gateway + service validation, rate limits |
| DF-02 | Browser ↔ Keycloak | Credentials, OTP, authorization code, tokens, profile | Z0/Z2 → IdP | PKCE, MFA for staff, short token lifetime, lockout |
| DF-03 | Gateway → business services | Authenticated request, token, PII/PHI | Z1 → Z2 | Re-validation at the service, route allowlist, NetworkPolicy |
| DF-04 | Service ↔ service `/internal/v1/**` | Identity/role/age band, contact data, care check, OBO token | Z2 internal | Keycloak service token `aud`/role, per-endpoint allowlist, NetworkPolicy |
| DF-05 | Service ↔ own data store | FHIR documents, metadata, cache entries, outbox/inbox | Z2 → Z3 | No host port, per-store credential, in-cluster TLS, per-service store |
| DF-06 | Service ↔ bus | CloudEvents: IDs, codes, times, statuses, audit records | Z2 → Z3 | Outbox/inbox, schema validation, TLS, broker identity |
| DF-07 | ai ↔ external LLM and ai ↔ OpenSearch/MongoDB/clinical | Redacted prompts, retrieved chunks, answers, OBO requests | Z2 → Z4 and Z2 → Z3 | Mandatory PII redaction, egress only `ai`, security trimming, OBO |
| DF-08 | notification → push/SMS/email | Reminder text, phone/email, delivery status | Z2 → Z4 | Minimal content, egress only `notification`, retry/DLQ |
| DF-09 | Browser ↔ Object Storage direct | Documents and object paths | Z0 → Z4 | Pre-signed URL: one object, one operation, short expiry |
| DF-10 | Services → audit → Azurite → locked bucket | Audit records, trace IDs, masked IP | Z2 → Z3 → Z4 | Append-only, retention lock, hash chain, DPO/Admin-only read |
| DF-11 | ml ↔ event bus, Mongo, Parquet, MLflow | De-identified features, predictions, model artifacts | Z2 → Z3 | IDs/age band only, synthetic training data, registry aliases |
| DF-12 | Services → OTel Collector → observability | Traces, metrics, structured logs | Z2 → observability | PII filtering, internal OTLP, log scans |
| DF-13 | GitHub Actions → GHCR → Argo CD → k3d | Source, dependencies, images, SBOM, manifests | CI → Z2 | Scan, sign, SBOM, digest pinning, Kyverno, GitOps |
| DF-14 | Doctor/Admin/DPO → privileged operations | Break-glass session, role assignment, audit export | Z2 → Z3 | Matrix, 60-minute scope, DPO alert, second-person approval |
| DF-15 | Internet/admin/LearnGuard → VM host and cluster | Shell access, kernel, Docker, disk, instance identity | Z0 → ZH → Z2 | `admin_cidrs`, loopback API, metadata block, `k3d-shp-*`-only scripts |
| DF-16 | Stores → local copy and Object Storage | Database dumps, realm export, broker definitions, cluster state | Z3 → Z4 | age encryption, private bucket, freshness alert, restore drill |
| DF-17 | OCI Vault → External Secrets Operator → pods | Passwords, client secrets, provider and encryption keys | Z4 → Z2 | Instance principal read-only policy, operator-only metadata access |

---

## 3. Threat tables per data flow

### DF-01 — User browser ↔ edge and gateway

Authenticated API traffic: slot search, booking, records, documents, AI assistant. This is the largest attack surface
and the only path an external user has to the application.

| ID | STRIDE | Threat | Impact | Mitigation (where) | Trace |
|---|---|---|---|---|---|
| DF-01-T1 (P0) | Spoofing | A stolen or replayed bearer token is used from another device or by another person | Read/write patient data as the victim | Authorization Code + PKCE, access token ≤ 15 minutes kept in memory, staff MFA (`amr`), signature/`iss`/`aud`/`exp` checked at the gateway **and** the service (15-authorization §1; 07-api-conventions §2) | NFR-SEC1, NFR-SEC14; TC-SEC-04, TC-SEC-06, TC-SEC-28 |
| DF-01-T2 (P1) | Tampering | A man-in-the-middle changes a request or response, or TLS is downgraded | Altered appointment or clinical data; leaked response | Let's Encrypt certificate at Envoy Gateway; TLS from the internal CA inside the cluster (GOP-23, not built yet); HSTS, strict CSP; no WAF rule set (gap G15) | NFR-SEC3, NFR-SEC15; TC-SEC-09, TC-SEC-22 |
| DF-01-T3 (P0) | Repudiation | A patient or staff member denies booking, cancelling or viewing a record | No accountability; a privacy incident cannot be reconstructed | Every allow **and** deny emits `shp.audit.recorded.v1` with subject, action, purpose and `traceId` (05-storage-audit-blob §1.1); immutable WORM original | NFR-SEC5; TC-SEC-26 |
| DF-01-T4 (P0) | Information disclosure | IDOR: a patient or doctor reads another patient's record, appointment or document by changing an ID | PHI disclosure | Matrix + object-level `own`/`care`/`breakglass`; another person's resource returns **404**, not 403; `patient` filter forced at the query layer (15-authorization §6) | NFR-SEC2, NFR-SEC13; TC-SEC-01, TC-SEC-02, TC-SEC-16 |
| DF-01-T5 (P0) | Information disclosure | Stored XSS steals a token or renders PHI; a verbose error leaks table names or stack traces | Session hijack, data leak, useful reconnaissance | Strict CSP, token never in `localStorage`, in-memory only; output encoding; standard Problem Details/OperationOutcome without internals (07-api-conventions §5) | NFR-SEC13, NFR-SEC14, NFR-SEC15; TC-SEC-08, TC-SEC-09, TC-SEC-12, TC-SEC-27 |
| DF-01-T6 (P1) | Denial of service | A flood or a scraper exhausts the gateway or enumerates patients | Booking outage; bulk patient discovery | Per-`sub` rate limits at the gateway, no edge DDoS protection (gap G15) (default 120/min, booking 10/min, patient search 60/min, AI 20/min, registration 5/hour/IP), waiting room with 429, minimum search conditions (07-api-conventions §6; 15-authorization §6) | NFR-SEC16, NFR-S3; TC-SEC-15 |
| DF-01-T7 (P0) | Elevation of privilege | A patient calls a staff/admin endpoint, or a hidden menu is treated as a permission | Privilege escalation | Menus are navigation only; every endpoint has `@RequireShpAuthz`; the matrix is deny-by-default and tested per cell; missing rule fails CI (15-authorization §1–§3) | NFR-SEC2; TC-SEC-02, TC-SEC-03 |
| DF-01-T8 (P1) | Information disclosure | On a shared clinic machine, patient data remains visible after logout or with the Back button | PHI disclosed to the next user | Logout clears the SPA state; no token or patient data in `localStorage`/`sessionStorage`; idle logout (staff 15 min, patient 30 min) | NFR-SEC14; TC-SEC-27, TC-SEC-28 |

### DF-02 — User browser ↔ Keycloak (OIDC and registration)

Identity is the root of every authorization decision. Keycloak is operated by the team in every environment
(ADR-0017), so its compromise is equivalent to compromise of the platform.

| ID | STRIDE | Threat | Impact | Mitigation (where) | Trace |
|---|---|---|---|---|---|
| DF-02-T1 (P0) | Spoofing | Credential stuffing or brute force against a patient or staff account | Account takeover | Temporary lock after 5 failures and IP blocking; patient passwords ≥ 12 characters and checked against breached lists; staff MFA (TOTP/WebAuthn, not SMS); Argon2id hashes only in Keycloak (ADR-0017) | NFR-SEC1, NFR-SEC16; TC-SEC-06, TC-SEC-15 |
| DF-02-T2 (P0) | Spoofing | Phishing or a look-alike login page captures credentials or tokens | Account takeover | Login served on the platform's own hostname (`<vm-ip>.sslip.io` until a domain exists) at `/idp` through the gateway, HTTPS only, no CORS; PKCE; users are not redirected to a third-party tenant (ADR-0017; architecture-diagrams §5) | NFR-SEC1, NFR-SEC15; TC-SEC-09 |
| DF-02-T3 (P0) | Tampering | Authorization-code interception or substitution | Attacker exchanges the code for a token | Authorization Code + PKCE (`code_verifier`); access token ≤ 15 minutes; `aud` checked by every service | NFR-SEC1; TC-SEC-04 |
| DF-02-T4 (P0) | Information disclosure | A token is written to browser storage or leaked by an XSS payload | Token theft | The SPA keeps the token in memory; `localStorage` must contain no token; strict CSP (architecture-diagrams §5; NFR-SEC14) | NFR-SEC14, NFR-SEC15; TC-SEC-28, TC-SEC-08 |
| DF-02-T5 (P1) | Information disclosure | OTP brute force or phone-number enumeration during registration/claim | Account or record takeover | OTP limits: 5 codes per hour per number, 20 per hour per IP, 5 requests per 24 hours per account; identical response whether or not a record exists (11-api-notification-audit-ml §N8; 09-api-clinical C24/C27) | NFR-SEC16, NFR-SEC13; TC-SEC-15 |
| DF-02-T6 (P0) | Elevation of privilege | Self-registration or a manipulated claim grants a staff role | Unauthorized clinical access | New accounts get role `patient`; staff accounts are invited by an Admin; `identity_links` checks `PractitionerRole.code`; roles come only from the signed claim (15-authorization §8) | NFR-SEC1, NFR-SEC2; TC-SEC-05 |
| DF-02-T7 (P1) | Denial of service | Keycloak is unavailable, so no user can sign in | Platform unusable | A small dedicated PostgreSQL instance, off-VM backups and restore testing; one VM, so no failover (gap G16), digest-pinned scanned image (ADR-0017). The docs do not set a separate IdP availability SLO; see gap G6 | n/a (no NFR-SEC item); NFR-A1 is the closest availability target |
| DF-02-T8 (P1) | Repudiation | A login or account change cannot be attributed | Weak incident reconstruction | The audit action enum includes `login`; account changes are performed through audited Admin APIs; Keycloak's own event log should be retained (not specified in this repo, gap G6) | NFR-SEC5 |

### DF-03 — Gateway → business services (north-south)

The gateway is an enforcement point, not a trust anchor: the services re-check the token and make the business
decision.

| ID | STRIDE | Threat | Impact | Mitigation (where) | Trace |
|---|---|---|---|---|---|
| DF-03-T1 (P0) | Spoofing | A caller bypasses the gateway or forges headers that the service trusts | Unauthenticated access | Services verify the token themselves and do not trust gateway-added headers; `/internal` has no gateway route; NetworkPolicy default-deny (15-authorization §1; architecture-diagrams §4) | NFR-SEC1, NFR-SEC7; TC-SEC-20 |
| DF-03-T2 (P0) | Elevation of privilege | A new endpoint is added without an authorization rule | Silent privilege escalation | `@RequireShpAuthz` on every endpoint; a test fails if an endpoint has no matrix rule; deny-by-default (15-authorization §3) | NFR-SEC2; TC-SEC-02 |
| DF-03-T3 (P1) | Information disclosure | The gateway logs full URLs, bodies or error details containing PII/PHI | PII in observability stores | Structured logs with `traceId` and no PII; standard errors; OTel collector PII filtering (00-conventions §3; architecture-diagrams §6.1) | NFR-SEC13, NFR-O4; TC-SEC-11, TC-SEC-12 |
| DF-03-T4 (P1) | Tampering | Malformed traffic or a framework request-smuggling flaw reaches a service | Request interpreted differently by two layers | WAF OWASP rules; Spring Cloud Gateway route allowlist; schema validation; 10-second gateway timeout (07-api-conventions §7); framework CVEs handled by the image scan | NFR-SEC15, NFR-SEC6; TC-SEC-07, TC-SEC-10, TC-SEC-24 |
| DF-03-T5 (P1) | Denial of service | A burst at the gateway saturates a single service | Partial or full outage | Per-user rate limits, waiting room/429, KEDA within the capacity of one node (07-api-conventions §6; NFR-S3/S4) | NFR-SEC16, NFR-S3; TC-SEC-15 |
| DF-03-T6 (P1) | Elevation of privilege | A request is routed to a service that should not receive it | A service sees data outside its remit | Explicit route table, one application namespace, per-service NetworkPolicy; services never accept a caller-supplied role (07-api-conventions §1) | NFR-SEC7, NFR-SEC2; TC-SEC-21 |

### DF-04 — Service ↔ service `/internal/v1/**`

Internal calls carry identity, role and age band (scheduling → clinical), contact data (notification → clinical),
the care-relationship check (document → clinical) and on-behalf-of user calls (ai → clinical/scheduling).

| ID | STRIDE | Threat | Impact | Mitigation (where) | Trace |
|---|---|---|---|---|---|
| DF-04-T1 (P0) | Spoofing | A pod outside the declared set, or a caller from outside the cluster, calls `/internal` | Impersonation of a trusted service | Keycloak service token (`aud` = target, app role `internal.<service>`), a per-endpoint allowlist, NetworkPolicy by pod label, and no `/internal` route at the gateway (07-api-conventions §8; 15-authorization §7) | NFR-SEC7, NFR-SEC1; TC-SEC-20 |
| DF-04-T2 (P0) | Elevation of privilege | A compromised service uses its internal role to read data beyond its declared purpose | Cross-service data access | Least-privilege per endpoint; `/internal` uses a service token, never a user token; the gateway cannot reach it; NetworkPolicy limits which labels may connect (15-authorization §7) | NFR-SEC7, NFR-SEC2; TC-SEC-20, TC-SEC-21 |
| DF-04-T3 (P1) | Information disclosure | An internal endpoint returns more PII than the caller needs | Unnecessary PII propagation | Clinical is the only service that stores phone/email and exposes one contact endpoint; identity lookup returns identity/role, not clinical content; responses are shaped per use case (architecture-diagrams §6.1; 09-api-clinical §4) | NFR-SEC10, NFR-SEC13; TC-SEC-16 |
| DF-04-T4 (P1) | Repudiation | An internal read of sensitive data is not attributed | An access cannot be investigated | Every sensitive internal read writes an audit record; background jobs use `actor.role=system` and `purposeOfUse=HOPERAT` (05-storage-audit-blob §1.1; 15-authorization §7) | NFR-SEC5; TC-SEC-26 |
| DF-04-T5 (P1) | Tampering | An internal response is modified in transit | A wrong care relationship or identity is trusted | TLS inside the cluster (NFR-SEC3) plus NetworkPolicy; the caller validates the response schema | NFR-SEC3, NFR-SEC7; TC-SEC-22 |
| DF-04-T6 (P2) | Denial of service | A slow or failing internal dependency cascades into the caller | Booking or document flow stalls | Internal calls have a timeout; retry only where the operation is idempotent; failure degrades to a defined error (overview §2.2) | NFR-A6, NFR-P1; no NFR-SEC item |

### DF-05 — Service ↔ its own data store

Each service writes only its own store: PostgreSQL for scheduling/notification/ml, MongoDB for
clinical/document/audit-inbox/ai/ml, Redis for the slot cache, Object Storage for documents, Azurite for audit, OpenSearch for the
knowledge base, MLflow for models (ADR-0008, ADR-0014).

| ID | STRIDE | Threat | Impact | Mitigation (where) | Trace |
|---|---|---|---|---|---|
| DF-05-T1 (P0) | Spoofing | A stolen database password or storage key is used directly | Full data-store compromise | No store has a NodePort or public endpoint; NetworkPolicy opens only designed flows; per-store credentials held in OCI Vault and rotated with a two-user overlap (ADR-0022, ADR-0025); local: dev-only credentials | NFR-SEC4, NFR-SEC7; TC-SEC-23, TC-SEC-21 |
| DF-05-T2 (P0) | Tampering | A direct write bypasses the application invariants (double booking, state machine) | Corrupt appointments or clinical state | The service is the only writer; DB constraints and unique indexes enforce invariants (ADR-0005); no public access | n/a (integrity); ADR-0005, NFR-SEC7; TC-SEC-21 |
| DF-05-T3 (P0) | Information disclosure | A volume, backup or disk copy exposes data at rest | PHI disclosure | Backups are age-encrypted before they leave; buckets are private. Provider-side encryption at rest is still to verify (ADR-0023); `local-path` directories are readable by host root (DF-15-T2) | NFR-SEC3, NFR-SEC7; TC-SEC-21, TC-SEC-22 |
| DF-05-T4 (P1) | Information disclosure | Patient data is cached or logged where it is not expected | PII in Redis or logs | Redis caches free-slot data, not patient PII; logs and traces are PII-free and scanned (architecture-diagrams §6.1; 00-conventions §3) | NFR-SEC13, NFR-O4; TC-SEC-11 |
| DF-05-T5 (P0) | Elevation of privilege | One service reads another service's database | Cross-service access to PHI | Database per service, separate identities, no cross-service joins; references are FHIR `Reference` IDs only; NetworkPolicy (ADR-0008; overview §6) | NFR-SEC7; TC-SEC-21 |
| DF-05-T6 (P1) | Denial of service | A store outage or corruption loses committed data | Data loss / unavailability | Hourly encrypted dumps to Object Storage and a restore drill (ADR-0022). Single instances, no point-in-time recovery: NFR-A4/A5 are not met (gap G16) | n/a (availability); NFR-A4, NFR-A5 |
| DF-05-T7 (P2) | Repudiation | A database operator changes data without an application audit record | An insider change is invisible | Application audit covers API access, not operator access; DB-engine auditing is not specified in this repo (gap G8) | n/a |

### DF-06 — Event bus (outbox → bus → inbox)

Events are the integration mechanism. They carry no PII by contract, but a forged event can still change a
consumer's state.

| ID | STRIDE | Threat | Impact | Mitigation (where) | Trace |
|---|---|---|---|---|---|
| DF-06-T1 (P0) | Spoofing | An attacker publishes an event that looks like it came from a service | Forged booking, merge or audit data | Broker credentials from OCI Vault; RabbitMQ has no host port; TLS from the internal CA (GOP-23); consumers subscribe only to the types they own (13-events §1.1) | NFR-SEC4, NFR-SEC7; TC-SEC-23, TC-SEC-21 |
| DF-06-T2 (P1) | Tampering | An event is modified, replayed or processed twice | Duplicate reminders, double state changes | CloudEvents schema validation at publish and consume; `id` (UUIDv7) recorded in the inbox for exactly-once processing; outbox event and data in the same transaction; `version` skips stale events (13-events §1) | n/a for integrity; ADR-0005 and 13-events are the source |
| DF-06-T3 (P0) | Information disclosure | PII/PHI is put into an event payload | Data leaves the owning service and lands in the bus and consumers | Contract: events contain only IDs, codes, times and statuses; JSON Schema plus the PII scan test enforce it (13-events §1; NFR-SEC13) | NFR-SEC13; TC-SEC-11 |
| DF-06-T4 (P1) | Denial of service | A poison event crashes a consumer, or the DLQ grows unnoticed | Reminders/audit stop; backlog grows | `PoisonEventException` after 1 attempt → DLQ (other errors keep 5 attempts; durable quorum queues, publisher confirms, ADR-0024); alert when the DLQ is non-empty; replay tooling; log only `id`, `type` and the failing field (13-events §1.1) | NFR-A6, NFR-O3 |
| DF-06-T5 (P1) | Elevation of privilege | A consumer acts on events outside its responsibility | A service modifies data it does not own | Consumers only update their own store; sensitive reads go through the audited internal API; subscriptions are per service (13-events §1; 15-authorization §7) | NFR-SEC2, NFR-SEC7; TC-SEC-20 |
| DF-06-T6 (P1) | Repudiation | An event is silently lost, so the audit trail has a hole | An access or state change is unaccounted for | Outbox is written in the same transaction as the data; relay retries; inbox deduplicates; audit events use the same path (05-storage-audit-blob §1.2; 13-events §1) | NFR-SEC5; TC-SEC-26 |

### DF-07 — AI service ↔ external LLM and retrieval

The `ai` service is the only application component allowed to open egress to an LLM provider (ADR-0013). It reads
patient data on behalf of the caller through RFC 8693 token exchange and must redact identifiers before any external
call.

| ID | STRIDE | Threat | Impact | Mitigation (where) | Trace |
|---|---|---|---|---|---|
| DF-07-T1 (P0) | Information disclosure | PII/PHI is sent to DeepSeek or Gemini without redaction | Cross-border disclosure of health data | Every external chain entry has `redactPii: true` and there is no off switch; Ollama on OCI is sized for embeddings only; only `ai` has egress (06-data-ai §"LLM router"; architecture-diagrams §6.1) | NFR-SEC8, NFR-SEC21; TC-SEC-18 |
| DF-07-T2 (P0) | Tampering | Prompt injection in a question or in a knowledge-base document changes the answer or triggers a tool | Unsafe clinical advice, tool misuse, prompt disclosure | Input validation, security trimming, output schema validation, the ≥ 50-sample attack suite, a tool allowlist, and human confirmation before any write (06-data-ai; 15-authorization §7) | NFR-SEC8, NFR-AI3; TC-SEC-17 |
| DF-07-T3 (P0) | Elevation of privilege | AI uses its own broad credentials or a tool to read data the caller cannot see | Data disclosure through the assistant | RFC 8693 token exchange: AI carries the user's identity to clinical/scheduling and has no separate read permission; tools are limited to the declared list; writes need confirmation (15-authorization §7) | NFR-SEC8, NFR-SEC2; TC-SEC-19 |
| DF-07-T4 (P0) | Information disclosure | Retrieval returns a chunk the caller is not allowed to see | PHI in an answer/citation | `allowedRoles` security trimming is applied **inside** the OpenSearch query, not after retrieval; care relationship and patient scope are re-checked by the owning service (06-data-ai §"Index") | NFR-SEC2, NFR-SEC8; TC-SEC-19 |
| DF-07-T5 (P1) | Tampering | A poisoned knowledge-base document is ingested and retrieved | Misleading answers with a valid citation | Knowledge base is managed by Admin only (access matrix); ingestion uses versioned originals and the document malware scan; prompt-injection tests cover documents (06-data-ai; 05-storage-audit-blob §2) | NFR-SEC2, NFR-SEC17, NFR-SEC8; TC-SEC-13, TC-SEC-17 |
| DF-07-T6 (P1) | Repudiation | An AI query or AI-initiated action cannot be attributed | An AI action is unattributable | Every call writes an `ai-query` audit record with model, tokens and cost but **not** the question content; writes run as the confirmed user (05-storage-audit-blob §1.1; architecture-diagrams §11.1) | NFR-SEC5; TC-SEC-26 |
| DF-07-T7 (P1) | Denial of service | The provider times out, rate-limits or returns invalid output | AI feature unavailable | Fallback chain DeepSeek → Gemini → retrieval-only on OCI (no local generative model in the sizing); per-model circuit breaker; daily token quota (ADR-0013; 06-data-ai) | NFR-A2, NFR-C2 |
| DF-07-T8 (P1) | Information disclosure | The answer leaks the system prompt or presents a hallucination as clinical advice | Unsafe or misleading output | Output validation, groundedness/citation thresholds, correct-refusal target, and the rule that AI does not diagnose or prescribe (BR-09) | NFR-AI2, NFR-SEC8; TC-SEC-17 |

### DF-08 — Notification service → push / SMS / email

`notification` is the only service allowed to call messaging providers. The content must be useful without
disclosing clinical details.

| ID | STRIDE | Threat | Impact | Mitigation (where) | Trace |
|---|---|---|---|---|---|
| DF-08-T1 (P1) | Information disclosure | A reminder contains a diagnosis or is sent to the wrong phone/email | PHI/PII disclosure to a third party | Minimal content with no diagnosis; contact data comes from clinical's single internal endpoint; language/preferences per patient; the wrong-recipient path is tested | NFR-SEC10, NFR-SEC13; TC-SEC-16 |
| DF-08-T2 (P1) | Spoofing | A leaked provider credential or spoofed provider endpoint is used | Messages sent as the hospital, or credentials abused | Provider secrets in OCI Vault; email goes through OCI Email Delivery; TLS to the provider; only `notification` has egress (NFR-SEC4; architecture-diagrams §4) | NFR-SEC4, NFR-SEC7; TC-SEC-23 |
| DF-08-T3 (P0) | Elevation of privilege | Patient A receives patient B's reminder or a link to B's document | Direct PHI disclosure | Reminder is built from event IDs and a `patientId` lookup; per-appointment deduplication; no patient PII in the event (13-events §1; 04-db-notification-ml §1) | NFR-SEC2, NFR-SEC5; access matrix |
| DF-08-T4 (P2) | Tampering | A message body is altered or the sender identity is spoofed in transit | Misleading message; phishing appearance | Provider TLS; sender registration/anti-spoofing is a provider configuration not specified in this repo (gap G10) | NFR-SEC3; TC-SEC-22 |
| DF-08-T5 (P1) | Denial of service | The provider is down, so reminders are lost | Missed appointments; NFR-P8 missed | Retry with backoff, DLQ, fallback channel, and a delivery-attempt record (04-db-notification-ml §1; NFR-A6) | NFR-A6, NFR-P8 |
| DF-08-T6 (P2) | Repudiation | A delivery dispute cannot be resolved | Operational/legal uncertainty | `delivery_attempt` rows and audit records record what was sent and when (04-db-notification-ml §1) | NFR-SEC5 |
| DF-08-T7 (P1) | Information disclosure | Phone numbers or message content appear in logs | PII in observability stores | PII-free structured logs and log scans (00-conventions §3; NFR-SEC13) | NFR-SEC13, NFR-O4; TC-SEC-11 |

### DF-09 — Browser ↔ Object Storage (direct pre-signed upload/download)

Documents do not pass through the API. The browser receives a pre-signed URL for exactly one object and talks to OCI
Object Storage through its S3-compatible API (ADR-0023). The S3 adapters (DOC-14, AI-35) are not built yet, and
pre-signed behaviour, expiry and CORS are not verified on a real bucket.

| ID | STRIDE | Threat | Impact | Mitigation (where) | Trace |
|---|---|---|---|---|---|
| DF-09-T1 (P0) | Spoofing | A disclosed or replayed pre-signed URL is used by another person | Document disclosure or replacement | One object, one operation; upload expires in 10 minutes, download in 5 minutes as an attachment (ADR-0023; BR-08) | NFR-SEC2, NFR-SEC5; TC-SEC-14 |
| DF-09-T2 (P0) | Elevation of privilege | A patient obtains a URL for another patient's object | PHI disclosure | Ownership/care/released checks run **before** signing; every issuance writes a `download-url` audit record; the FHIR resource stores no `url` (05-storage-audit-blob §2; 01-domain-model §4.10) | NFR-SEC2, NFR-SEC5; TC-SEC-01, TC-SEC-14 |
| DF-09-T3 (P0) | Tampering | A renamed extension, polyglot, oversized file or `../` file name is uploaded | Malware execution or path traversal | A write URL cannot enforce type or size, so the complete step verifies content type and ≤ 20 MB (DOC-04); system-generated names; `quarantine` bucket. ClamAV is **optional and off** at first (GOP-22, DOC-13): until then synthetic files only | NFR-SEC17; TC-SEC-13 |
| DF-09-T4 (P1) | Information disclosure | A bucket is public or listable | Mass document disclosure | Separate private buckets; one Customer Secret Key limited to them, held in OCI Vault (ADR-0023, ADR-0025) | NFR-SEC7, NFR-SEC3; TC-SEC-21 |
| DF-09-T5 (P1) | Denial of service | Upload abuse exhausts storage or the scan queue | Document flow unavailable; cost overrun | 20 MB check, gateway rate limits, budget alert (07-api-conventions §6; ADR-0021) | NFR-SEC16, NFR-C1; TC-SEC-15 |
| DF-09-T6 (P2) | Repudiation | An upload or download cannot be attributed | A document leak cannot be investigated | `upload_sessions`, SHA-1 content hash, and the audited `download-url` action (05-storage-audit-blob §2; 01-domain-model §4.10) | NFR-SEC5 |
| DF-09-T7 (P0) | Tampering | A quarantined (infected) file is later served | Malware delivered to a user | With scanning enabled, no `document-uploaded` event until the scan is clean; only the Security Admin can read the `quarantine` bucket (05-storage-audit-blob §2; 01-domain-model §5) | NFR-SEC17; TC-SEC-13 |

### DF-10 — Services → audit service → append blobs → retention-locked bucket

The audit path is itself a target: an attacker who can suppress or alter it defeats every other control's
accountability.

| ID | STRIDE | Threat | Impact | Mitigation (where) | Trace |
|---|---|---|---|---|---|
| DF-10-T1 (P0) | Tampering | An audit record is modified or deleted | Loss of evidence; a breach is hidden | `audit` appends to Azurite (persistent volume, not immutable); a job copies each sealed batch within 15 minutes to a bucket with a **locked retention rule** (GOP-19), the immutable original; SHA-256 hash chain plus `audit-verify`. Before the copy, a host or Azurite compromise can alter the newest batches (ADR-0023) | NFR-SEC5; TC-SEC-26 |
| DF-10-T2 (P0) | Spoofing | A forged audit record is injected | A false trail, or a false denial of an action | Records arrive as internal CloudEvents from authenticated services; schema validation; audit is the only consumer (13-events §1.1) | NFR-SEC1, NFR-SEC5, NFR-SEC7; TC-SEC-20 |
| DF-10-T3 (P0) | Repudiation | An access happens but no audit record is written | 100% audit coverage is broken | The common library emits `audit-recorded` for every allow **and** deny; integration tests correlate operations with audit entries; the record schema is fixed (05-storage-audit-blob §1.1) | NFR-SEC5; TC-SEC-26 |
| DF-10-T4 (P1) | Information disclosure | The audit store contains clinical content or unmasked identifiers | A second copy of PHI with different access rules | The schema contains no clinical content; search records only the parameter **name**, not the value; client IP is masked (05-storage-audit-blob §1.1) | NFR-SEC5, NFR-SEC13; TC-SEC-11 |
| DF-10-T5 (P0) | Elevation of privilege | Admin or an attacker reads/export the audit store, or Admin sees the break-glass reason | Unauthorized access to access history | Only DPO and Admin may read; Admin does not see the break-glass `reason`; Admin/DPO cannot read clinical data (access matrix; 15-authorization §3) | NFR-SEC2, NFR-SEC18; TC-NFR-SEC18 |
| DF-10-T6 (P1) | Denial of service | The audit pipeline is down long enough that evidence is delayed or lost | NFR-SEC5's "searchable within 1 minute" is missed; a breach window is unrecorded | Outbox retries, DLQ alert, audit service buffering, locked-bucket original. The query store for audit search on OCI is not decided (gap G17) | NFR-SEC5, NFR-A6, NFR-O3; TC-SEC-26 |

### DF-11 — ML pipeline (events, feature store, predictions, MLflow)

The no-show model is deliberately decoupled from the clinical flow: it consumes events and publishes a score, so
an ML failure cannot block booking or reminders (ADR-0007).

| ID | STRIDE | Threat | Impact | Mitigation (where) | Trace |
|---|---|---|---|---|---|
| DF-11-T1 (P0) | Information disclosure | The training set, feature store or report contains direct identifiers | Re-identification of patients | Only IDs and a 10-year `ageBand`; training data is entirely synthetic; reports are de-identified (04-db-notification-ml §2.1; 16-mlops §1) | NFR-SEC20, NFR-SEC9; TC-NFR-SEC20 |
| DF-11-T2 (P1) | Tampering | A model artifact or training image is replaced | Wrong scores or a malicious serving process | MLflow registry aliases (`candidate` → `production`), quality gates, model card, digest-pinned scanned arm64 training image (16-mlops §2–§3). Artifact signing is not specified — gap G4 | NFR-SEC6, NFR-AI6; TC-SEC-24 |
| DF-11-T3 (P1) | Spoofing | A forged `no-show-scored` event changes reminders | A patient receives the wrong reminder policy | Event arrives on the internal bus from `ml`; schema validation; broker identity (13-events §1) | NFR-SEC7, NFR-SEC1; TC-SEC-21 |
| DF-11-T4 (P1) | Elevation of privilege | The model uses attributes it should not, or performs worse for a subgroup | Unfair or unsafe prioritization | The feature list is fixed and documented; subgroup AUC is a registration gate; no direct identifiers (04-db-notification-ml §2.3; 16-mlops §3) | NFR-SEC20, NFR-AI6; TC-NFR-SEC20 |
| DF-11-T5 (P1) | Denial of service | ML is unavailable or slow | No risk score; notification falls back | Event-driven decoupling: notification does not call ML synchronously; a missing score means the default reminder (ADR-0007; NFR-A2/A6) | NFR-A2, NFR-A6 |
| DF-11-T6 (P2) | Repudiation | A prediction cannot be traced to a model version | An outcome cannot be audited | `predictions` stores `modelName`, `modelVersion`, features and `predictedAt`; MLflow records dataset hash and git SHA (04-db-notification-ml §2.2; 16-mlops §2) | NFR-SEC5, NFR-AI7 |

### DF-12 — Services → OTel Collector → observability backends

Telemetry is a copy of activity and can leak data if it is not filtered.

| ID | STRIDE | Threat | Impact | Mitigation (where) | Trace |
|---|---|---|---|---|---|
| DF-12-T1 (P0) | Information disclosure | Logs, traces or metrics contain names, phone numbers or clinical values | PHI in Loki, Tempo, Prometheus or Grafana | Structured logs with `traceId` and no PII; redacting enricher plus a collector `transform` rule; a log-scan test uses recognizable synthetic values (oci-observability §3; TC-SEC-11) | NFR-SEC13, NFR-O4; TC-SEC-11 |
| DF-12-T2 (P2) | Spoofing | Forged telemetry is injected into the collector | Misleading alerts or dashboards | The OTLP endpoint is internal to the cluster and NetworkPolicy-restricted; Grafana only by SSH tunnel, anonymous access off (oci-observability §5) | NFR-SEC7; TC-SEC-21 |
| DF-12-T3 (P1) | Tampering | The queryable copy of the audit trail is altered | A false audit view | The retention-locked bucket plus hash chain is authoritative; any query copy is secondary (ADR-0023) | NFR-SEC5; TC-SEC-26 |
| DF-12-T4 (P2) | Denial of service | A telemetry flood fills the disk, or the VM is down and cannot alert | Loss of observability during an incident | 3-day retention and size caps, disk alert at 80%, external probe on GitHub-hosted runners (oci-observability §6) | NFR-S3 |

### DF-13 — CI/CD supply chain (GitHub Actions → GHCR → Argo CD → k3d)

Images and manifests are the only way code reaches the cluster; compromise of this flow bypasses every runtime
control.

| ID | STRIDE | Threat | Impact | Mitigation (where) | Trace |
|---|---|---|---|---|---|
| DF-13-T1 (P0) | Spoofing | A compromised dependency or a look-alike image is built into a release | Backdoored service with full data access | Pinned versions; vulnerability scan; `linux/arm64` images built on GitHub-hosted arm runners; SBOM; cosign keyless signature; Kyverno admits only signed images from the project registry path, **Audit first, then Enforce** (ADR-0021, ADR-0026) | NFR-SEC6; TC-SEC-24 |
| DF-13-T2 (P1) | Tampering | A build artifact is replaced between build and deploy | A different image runs than was reviewed | Image digest pinning, GHCR, signature check at admission, GitOps commit as the deploy record (architecture-diagrams §8) | NFR-SEC6, NFR-SEC4; TC-SEC-24 |
| DF-13-T3 (P0) | Information disclosure | A secret or connection string is committed or baked into an image | Credential compromise | gitleaks + push protection, no secrets in code/config/images, OCI Vault + External Secrets Operator (ADR-0025) (NFR-SEC4; architecture-diagrams §8) | NFR-SEC4; TC-SEC-23 |
| DF-13-T4 (P0) | Elevation of privilege | A workflow or PR obtains rights to change the registry, the GitOps state or cloud resources | Infrastructure takeover | CI holds no OCI credential and no self-hosted runner runs on the VM; `terraform apply` is run by the owner; GitHub OIDC for keyless signing, least-privilege token permissions, CODEOWNERS (ADR-0026; architecture-diagrams §8) | NFR-SEC4, NFR-SEC7, NFR-D4; TC-SEC-23 |
| DF-13-T5 (P1) | Repudiation | An unattributed change reaches the cluster | No answer to "who deployed this" | Argo CD is the only path; Git history + signed image + reviewed GitOps PR (architecture-diagrams §8.2) | NFR-SEC6, NFR-D2; TC-SEC-24 |
| DF-13-T6 (P2) | Denial of service | The runner, registry or Argo CD is unavailable | Deployments stop; rollback delayed | Pinned reusable workflows and GHCR; the docs do not specify a CI/registry failover (gap G12) | NFR-D2 |

### DF-14 — Privileged operations: break-glass, role assignment and audit export

These are the operations that can override the normal authorization model, so they need the strongest
accountability.

| ID | STRIDE | Threat | Impact | Mitigation (where) | Trace |
|---|---|---|---|---|---|
| DF-14-T1 (P0) | Elevation of privilege | A doctor uses break-glass without a real emergency, or keeps using it after 60 minutes | Unjustified PHI access | Reason of 20–500 characters; 60-minute TTL, one patient, read-only; no extension; every read audited with `purposeOfUse=ETREAT`; DPO notified within ≤ 5 minutes (15-authorization §5) | NFR-SEC2, NFR-SEC5, NFR-SEC18; TC-SEC-25 |
| DF-14-T2 (P1) | Repudiation | An emergency access cannot be attributed or reviewed | A privacy incident is unprovable | Audit record carries actor, patient, reason, purpose and trace; the DPO marks it justified/unjustified (15-authorization §5; 05-storage-audit-blob §1.1) | NFR-SEC5; TC-SEC-25, TC-SEC-26 |
| DF-14-T3 (P0) | Information disclosure | A DPO or Admin sees clinical content while reviewing audit or managing users | Unauthorized clinical access | Admin/DPO cannot read clinical data; Admin sees audit without the break-glass reason; only DPO has the full audit view (access matrix; 15-authorization §3) | NFR-SEC2, NFR-SEC18; TC-NFR-SEC18 |
| DF-14-T4 (P0) | Elevation of privilege | An Admin grants a privileged role or restores data without a second person | Insider privilege escalation or data resurrection | NFR-SEC18 requires a second approver for privileged role assignment and restore; the matrix denies clinical access to Admin | NFR-SEC18; TC-NFR-SEC18 |
| DF-14-T5 (P0) | Spoofing | An Admin or DPO account is compromised | Broad administrative capability | MFA (TOTP/WebAuthn), short tokens, lockout after 5 failures, session timeout, audit of every action | NFR-SEC1, NFR-SEC14, NFR-SEC16; TC-SEC-06, TC-SEC-15, TC-SEC-28 |
| DF-14-T6 (P1) | Information disclosure | A DPO exports the whole audit store in bulk | Mass metadata disclosure | Export is an audited action; the audit store contains no clinical content; bulk-export limits are not specified (gap G13) | NFR-SEC5, NFR-SEC13; TC-SEC-11 |

### DF-15 — VM host, network and co-tenant

One public VM replaces private networks and a managed control plane. LearnGuard, another project, uses the same
account and possibly the same VM; the two systems take turns on ports 80/443.

| ID | STRIDE | Threat | Impact | Mitigation (where) | Trace |
|---|---|---|---|---|---|
| DF-15-T1 (P0) | Spoofing | SSH brute force or a stolen admin key | Root on the host, so all data and secrets | OCI security rules allow 22 only from `admin_cidrs`; key-based login; no other inbound rule (oci-k3d-runtime §3) | NFR-SEC7; TC-SEC-21 |
| DF-15-T2 (P0) | Elevation of privilege | A container escape, a LearnGuard compromise or Docker daemon access reaches SHP's volumes, Secrets or backups (and the reverse) | Full disclosure and tampering | Partial only: `/srv/shp` root-owned mode 0700, security updates. Shared kernel and Docker daemon are **accepted residual risk** (R1) | n/a |
| DF-15-T3 (P0) | Elevation of privilege | A pod or co-tenant process calls `169.254.169.254` and acts as the instance | Every SHP secret in Vault is readable | NetworkPolicy egress deny except External Secrets Operator **and** a host rule on the `k3d-shp` Docker network, verified by a pod test (IAC-23); policy grants read of SHP secrets only. A LearnGuard process on the VM shares the instance identity and is **not** blocked by these rules (R1) | NFR-SEC4, NFR-SEC7; TC-SEC-23 |
| DF-15-T4 (P0) | Information disclosure | A published port or Docker's own firewall rules expose an internal service | Data store or admin UI reachable from the Internet | Only 80/443 published by `k3d-shp-serverlb`; API on `127.0.0.1:6443`; the OCI network security group is the control (Docker bypasses host INPUT rules); bootstrap scans the public address | NFR-SEC7; TC-SEC-21 |
| DF-15-T5 (P1) | Information disclosure | Plaintext traffic in the node is read, or a data store is impersonated | Credentials and PHI captured | cert-manager internal CA, clients verify servers, plaintext listeners off (GOP-23, not built yet); Kubernetes Secrets encrypted at rest (`--secrets-encryption`) | NFR-SEC3; TC-SEC-22 |
| DF-15-T6 (P1) | Denial of service | VM, disk or availability-domain failure, resource exhaustion, or LearnGuard holding the ports | Whole platform down | Off-VM backups, rebuild runbook (ENV-07), disk and memory alerts, external probe. No hardware failover (R2) | NFR-A1, NFR-A3 (not met) |
| DF-15-T7 (P1) | Tampering | A lifecycle script or Terraform plan changes the other project's resources | Data loss for either project | `shp-up`/`shp-down` act only on `k3d-shp-*`, canary test; the plan check rejects changes to anything not named `shp-*` (ENV-08; oci-k3d-runtime §8–§9) | n/a |
| DF-15-T8 (P2) | Repudiation | Host administrator actions are not in the application audit | An insider change is unexplained | Host auth logs only; no tamper-resistant host audit is specified (gap G7) | n/a |

### DF-16 — Backups leaving the VM

| ID | STRIDE | Threat | Impact | Mitigation (where) | Trace |
|---|---|---|---|---|---|
| DF-16-T1 (P0) | Information disclosure | A backup file or bucket is read by someone else | PHI and secrets disclosed | `age` encryption before upload; private bucket; newest 6 copies under root-only `/srv/shp/backup` (ADR-0022) | NFR-SEC3; TC-SEC-22 |
| DF-16-T2 (P0) | Tampering | An attacker with VM access deletes or replaces backups | No recovery | The locked retention rule is designed for the audit copy only; delete protection of the backup bucket is not specified (gap G18) | n/a |
| DF-16-T3 (P1) | Denial of service | Backups silently stop or cannot be restored, or the `age` key is lost with the VM | Permanent data loss | Alert when older than 2 hours, restore drill (PRD-03), master copy of the key in OCI Vault (ADR-0022, ADR-0025) | NFR-A4, NFR-A5 |

### DF-17 — OCI Vault → External Secrets Operator → pods

| ID | STRIDE | Threat | Impact | Mitigation (where) | Trace |
|---|---|---|---|---|---|
| DF-17-T1 (P0) | Information disclosure | A secret is read from git, Terraform state, logs or a Kubernetes Secret | Credential compromise | Git holds references only; bootstrap secrets are read from standard input; Secrets encrypted at rest; policy limited to SHP's secrets (ADR-0025) | NFR-SEC4; TC-SEC-23 |
| DF-17-T2 (P1) | Tampering | A national ID encryption key is replaced or lost | Stored numbers become unreadable | Held in Vault, version stored per record, never generated outside `dev`/`test` (ADR-0025; CLN-39) | NFR-SEC3 |
| DF-17-T3 (P1) | Denial of service | Vault or the policy is unavailable during a rebuild | The environment cannot start | Existing Kubernetes Secrets keep running workloads; Vault and policy are in Terraform (IAC-23) | NFR-SEC4 |

---

## 4. STRIDE coverage

Each cell names the threat IDs in that flow; `–` means the category has no credible threat on that flow.

| Flow | S | T | R | I | D | E |
|---|---|---|---|---|---|---|
| DF-01 | T1 | T2 | T3 | T4, T5, T8 | T6 | T7 |
| DF-02 | T1, T2 | T3 | T8 | T4, T5 | T7 | T6 |
| DF-03 | T1 | T4 | – | T3 | T5 | T2, T6 |
| DF-04 | T1 | T5 | T4 | T3 | T6 | T2 |
| DF-05 | T1 | T2 | T7 | T3, T4 | T6 | T5 |
| DF-06 | T1 | T2 | T6 | T3 | T4 | T5 |
| DF-07 | – | T2, T5 | T6 | T1, T4, T8 | T7 | T3 |
| DF-08 | T2 | T4 | T6 | T1, T7 | T5 | T3 |
| DF-09 | T1 | T3, T7 | T6 | T4 | T5 | T2 |
| DF-10 | T2 | T1 | T3 | T4 | T6 | T5 |
| DF-11 | T3 | T2 | T6 | T1 | T5 | T4 |
| DF-12 | T2 | T3 | – | T1 | T4 | – |
| DF-13 | T1 | T2 | T5 | T3 | T6 | T4 |
| DF-14 | T5 | – | T2 | T3, T6 | – | T1, T4 |
| DF-15 | T1 | T7 | T8 | T4, T5 | T6 | T2, T3 |
| DF-16 | – | T2 | – | T1 | T3 | – |
| DF-17 | – | T2 | – | T1 | T3 | – |

Coverage: all six STRIDE categories are represented in the model. Flows where a category is not credible do not
carry a padded row.

---

## 5. Traceability to NFR-SEC

Every control in section 3 points to one of these requirements, or the trace column says explicitly that no NFR-SEC
item exists for that threat. SEC1–SEC9 are also in
[non-functional-requirements.md](../02-requirements/non-functional-requirements.md) §4; SEC10–SEC21 were added in
the SRS v0.9 source.

| NFR-SEC | Requirement (short) | Threats mitigated | Test cases |
|---|---|---|---|
| NFR-SEC1 | OIDC + PKCE, staff MFA, token ≤ 15 minutes, no passwords outside the IdP | DF-01-T1, DF-02-T1/T2/T3/T6, DF-03-T1, DF-04-T1, DF-06-T1, DF-10-T2, DF-11-T3, DF-14-T5 | TC-SEC-04/05/06/28 |
| NFR-SEC2 | 100% correct against the authorization matrix; deny by default | DF-01-T4/T7, DF-02-T6, DF-03-T2/T6, DF-04-T2, DF-06-T5, DF-07-T3/T4/T5, DF-08-T3, DF-09-T1/T2, DF-10-T5, DF-14-T1/T3 | TC-SEC-01/02/03/19/20/25 |
| NFR-SEC3 | TLS 1.2+ everywhere; encryption at rest for every store and backup | DF-01-T2, DF-04-T5, DF-05-T3, DF-08-T4, DF-09-T4, DF-15-T5, DF-16-T1, DF-17-T2 | TC-SEC-22 |
| NFR-SEC4 | No secrets in code/config/images; OCI Vault + External Secrets Operator; rotation | DF-05-T1, DF-06-T1, DF-08-T2, DF-13-T1/T3/T4, DF-15-T3, DF-17-T1/T3 | TC-SEC-23 |
| NFR-SEC5 | 100% of patient-data access audited, searchable ≤ 1 minute, immutable | DF-01-T3, DF-04-T4, DF-06-T6, DF-07-T6, DF-08-T3/T6, DF-09-T1/T2/T6, DF-10, DF-11-T6, DF-14-T1/T2/T6 | TC-SEC-26 |
| NFR-SEC6 | Images scanned/signed with an SBOM; only signed images run | DF-03-T4, DF-11-T2, DF-13-T1/T2/T5 | TC-SEC-24 |
| NFR-SEC7 | Deny pod-to-pod by default; no public database endpoint | DF-03-T1/T6, DF-04-T1/T2/T5, DF-05-T1/T2/T5, DF-06-T1/T5, DF-08-T2, DF-09-T4, DF-10-T2, DF-11-T3, DF-12-T2, DF-13-T4, DF-15-T1/T3/T4 | TC-SEC-20/21 |
| NFR-SEC8 | PII redaction, 0 prompt-injection escapes, AI uses only the caller's permissions | DF-07-T1/T2/T3/T4/T5/T8 | TC-SEC-17/18/19 |
| NFR-SEC9 | Synthetic data only in every environment | DF-11-T1; local environments | TC-NFR-SEC9 |
| NFR-SEC10 | Data minimization; lists mask phone numbers and contain no diagnosis | DF-04-T3, DF-08-T1 | TC-SEC-16 |
| NFR-SEC11 | Consent stored with version/timestamp; withdrawal stops AI processing | DF-07 (AI processing); the ML flow has no consent filter yet — gap G3 | TC-NFR-SEC11 |
| NFR-SEC12 | Patients view their access history and request a copy; DPO tracks requests | DF-10 (access history source); the patient-facing row is not in the authorization matrix yet — gap G2 | TC-NFR-SEC12 |
| NFR-SEC13 | No PII/PHI in logs, metrics, traces, events, URLs or errors; 404 does not reveal existence | DF-01-T4/T5, DF-02-T5, DF-03-T3, DF-04-T3, DF-05-T4, DF-06-T3, DF-08-T1/T7, DF-10-T4, DF-12-T1, DF-14-T6 | TC-SEC-01/11/12 |
| NFR-SEC14 | Session timeouts; tokens not in `localStorage` | DF-01-T1/T5/T8, DF-02-T4, DF-14-T5 | TC-SEC-27/28 |
| NFR-SEC15 | CSP, HSTS, clickjacking protection, secure cookies; ZAP clean | DF-01-T2/T5, DF-02-T2/T4, DF-03-T4 | TC-SEC-08/09/10 |
| NFR-SEC16 | Per-user rate limits; lock after 5 failures; no bulk patient listing | DF-01-T6, DF-02-T1/T5, DF-03-T5, DF-09-T5, DF-14-T5 | TC-SEC-15 |
| NFR-SEC17 | Upload type/size/malware checks; quarantine infected files | DF-07-T5, DF-09-T3/T7 | TC-SEC-13/14 |
| NFR-SEC18 | Admin/DPO cannot read clinical data; privileged change needs a second person | DF-10-T5, DF-14-T1/T3/T4 | TC-NFR-SEC18 |
| NFR-SEC19 | Retention periods per record type; temporary data deleted on schedule | DF-05 (store retention), DF-07 (conversation TTL), DF-10 (audit retention) | TC-NFR-SEC19 |
| NFR-SEC20 | Training/analytics data has no direct identifiers; only consenting patients | DF-11-T1/T4 | TC-NFR-SEC20 |
| NFR-SEC21 | 72-hour breach notification; impact assessments before real data | DF-07-T1 (cross-border LLM); incident process: [runbook](../04-devops/runbooks/personal-data-incident.md), [notice template](../04-devops/runbooks/personal-data-incident-72h-notification.md), [DPIA draft](impact-assessments/dpia-draft.md), [TIA draft](impact-assessments/cross-border-transfer-tia-draft.md) (drafts, unsigned) | TC-NFR-SEC21 |

NFR-SEC19 (retention) and NFR-SEC21 (incident and impact assessments) are largely process controls. The table lists
the nearest runtime evidence (store/document/AI-conversation retention and the LLM egress path) and the associated
test case, so the trace is not lost.

---

## 6. Residual risks, assumptions and gaps

These are honest limits of the current design or of this review. Each is a candidate task; none is silently
assumed to be implemented.

| ID | Gap / residual risk | Why it matters | Suggested next step |
|---|---|---|---|
| G1 | The G2 summary [non-functional-requirements.md](../02-requirements/non-functional-requirements.md) lists NFR-SEC1–SEC9 only, while the SRS v0.9 source adds SEC10–SEC21. | A reader of the approved summary cannot trace the newer privacy controls. | SA: align the summary with the SRS source (ARC-02 follow-up). This model cites both. |
| G2 | NFR-SEC11/12 (consent, data-subject rights) have no `Consent`/`DataSubjectRequest` resource in `contracts/authz/matrix.yaml`, and the access-control matrix has no patient access-history row. | The matrix-generated tests cannot prove these requirements. | SA/IAM: add the resources, rules and tests (ARC-19 / UC-17 follow-up). |
| G3 | The ML design (04-db-notification-ml §2, 16-mlops §1) builds training data from appointment events and does not describe a consent filter, while NFR-SEC11/20 require withdrawal to stop prediction/training and only consenting patients' data to be used. | A consent withdrawal may not be honoured by the no-show model. | SA/ML: define where consent is checked before scoring and before export to Parquet. |
| G4 | Model artifacts in MLflow are not described as signed or digest-verified; only the serving image is signed (NFR-SEC6). | A tampered model could change scores without changing the image. | SA/MLOps: add artifact provenance/signature or verify the registry's integrity controls. |
| G5 | The local kind cluster disables NetworkPolicy and has no retention-locked bucket. | Local behaviour is weaker than the controls above. | Keep local synthetic-only (NFR-SEC9); make the difference explicit in onboarding. |
| G6 | Keycloak is now operated by the team in every environment (ADR-0017). IdP availability and IdP event-log retention are not covered by a dedicated SLO/NFR in this repo. | IdP compromise or outage affects every flow; its logs are needed for DF-02-T8. | SA/DevOps: set an IdP SLO and record where Keycloak event logs are retained. |
| G7 | DF-05-T7 and DF-15-T8: database-operator and host access are not covered by the application audit, and engine-level auditing is not specified. | An insider or a leaked operator credential can change data silently. | SA/DevOps: document DB audit settings and operator access in `shp-infra`. |
| G8 | No third-party penetration test has been performed; the Master Test Plan recommends one before real data. | Automated tests and this model do not replace an adversarial test. | PM/SA: schedule before any real-data use. |
| G9 | LLM providers are outside Vietnam; NFR-SEC21 requires a cross-border transfer impact assessment before real data. | A legal prerequisite, not an application control. | SA/DPO: complete the assessment; keep synthetic data until then. Draft started 2026-12-23, unsigned: [TIA draft](impact-assessments/cross-border-transfer-tia-draft.md), with the [DPIA draft](impact-assessments/dpia-draft.md). |
| G10 | Notification sender registration / anti-spoofing is a provider-side configuration not specified in this repository. | DF-08-T4 cannot be verified from code or docs here. | DevOps: document the provider configuration and test it on the OCI environment. |
| G11 | Event integrity has no dedicated NFR-SEC item; it is controlled by the outbox/inbox design (ADR-0005, 13-events) rather than by an NFR. | A future change could weaken exactly-once/schema checks without an NFR to point at. | SA: consider an explicit integrity requirement when the NFR list is next revised. |
| G12 | CI/registry/Argo CD failover is not specified. | DF-13-T6 could delay rollback during an incident. | DevOps: record the recovery path in the platform runbook. |
| G13 | Bulk export limits for DPO/Admin audit export are not specified. | DF-14-T6 could become a mass metadata disclosure. | SA/DPO: define export size/rate limits and approval. |
| G14 | MFA, lockout, retention-lock, hash-chain and PII-scan controls are designed and have test cases, but this document does not assert that every test has run on the OCI environment. | A design control is not evidence of a working control. | PRD-06 security review: attach the test run results before marking the risk closed. |
| G15 | No WAF or edge DDoS protection in front of the public VM. | Injection and flood traffic reaches Envoy Gateway and the services directly. | SA: decide on gateway-level rules; keep rate limits and ZAP tests. |
| G16 | One node and single instances: availability and recovery targets of the NFR list are not met; the RPO ≤ 1 h / RTO ≤ 4 h proposal (ARC-28) is not approved. | Any host fault is a full outage. | SA/owner: decide the NFR change request; run the restore drill. |
| G17 | ADR-0021..0026 do not decide the audit query store or where ML Parquet files live. | Audit search (NFR-SEC5) and the ML data path have no target store. | SA: decide in a follow-up ADR. |
| G18 | The backup bucket has no specified delete protection. | A VM compromise could destroy backups as well as data. | SA/DevOps: retention rule or write-only credential for backups. |

### 6.1 Accepted residual risk: one shared host

The repository owner accepts these risks for this capstone environment, which holds synthetic data only. The acceptance
does not cover real patient data; that needs a new decision.

| ID | Residual risk | What remains |
|---|---|---|
| R1 | **Shared VM with LearnGuard**: one kernel, one Docker daemon, one disk and one instance identity. A compromise of either system can reach the other. | Taking turns on 80/443 is not isolation: stopped containers leave SHP's data on the disk, and a LearnGuard process may use the instance principal. Review the policy scope while LearnGuard runs there (ADR-0025). |
| R2 | **Single node**: a VM, disk or availability-domain failure stops everything. | No hardware failover. Recovery is a rebuild plus off-VM restore; data written since the last backup is lost. |

---

## 7. Review and maintenance

- **Owner:** Solution Architect (ARC-08); reviewed by the security reviewer named on the task.
- **When to update:** a new service, endpoint, event, data store, external provider, trust-boundary crossing or
  authorization resource; a change to the NFR-SEC list; or a finding from PRD-06, a penetration test or an incident.
- **How it is used:** PRD-06 (security review) walks this table against the implementation and the test catalog.
  A control that is claimed but has no test is a finding, not a pass.
- **What it is not:** a substitute for the threat-model review of the OCI infrastructure code in `shp-infra`, or for a
  penetration test. Those have separate owners and evidence.
