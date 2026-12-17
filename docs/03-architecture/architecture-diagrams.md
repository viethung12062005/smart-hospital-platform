# Detailed architecture diagrams — Smart Hospital Platform

> Tasks: ARC-04, updated by ARC-30 (ADR-0021..0026; the OCI environment is not built yet). Adds the **views** that
> [overview.md](overview.md) does not draw: C4 Context/Container, deployment on OCI,
> network trust zones, identity and authorization, data protection, CI/CD and GitOps, environments, observability, AI/ML.
>
> - Detailed business flows (booking, reminders, visit, documents, RAG, break-glass): [14-sequences.md](detailed-design/14-sequences.md).
> - Events: [13-events.md](detailed-design/13-events.md) · Authorization: [15-authorization.md](detailed-design/15-authorization.md) · MLOps: [16-mlops.md](detailed-design/16-mlops.md).
> - Every diagram uses Mermaid and renders directly on GitHub. The system only processes **synthetic patient data**, but the security design is as for real data.

Table of contents:
[1. C4 — Context](#1-c4-level-1--system-context) ·
[2. C4 — Container](#2-c4-level-2--container) ·
[3. Deployment on OCI](#3-deployment-view-on-oci) ·
[4. Network trust zones](#4-trust-zones-and-network-flow) ·
[5. Identity and authorization](#5-identity-authentication-and-authorization) ·
[6. Data protection](#6-protecting-health-data) ·
[7. Event reliability](#7-reliability-of-the-event-flow) ·
[8. CI/CD and GitOps](#8-cicd-and-gitops) ·
[9. Environments](#9-environments-and-lifecycle) ·
[10. Observability](#10-observability) ·
[11. AI and ML](#11-ai-and-ml) ·
[12. Diagram → decision mapping](#12-diagram--decision-mapping)

---

## 1. C4 level 1 — System Context

Who uses the system, and what the system depends on externally.

```mermaid
flowchart TB
  PAT(["Patient<br/>books appointments, views their own record,<br/>asks the booking chatbot"])
  STF(["Doctor · Nurse<br/>schedule, queue, records,<br/>documents, AI assistant"])
  ADM(["Admin · DPO<br/>users, knowledge base,<br/>audit, break-glass"])

  SHP["Smart Hospital Platform<br/>web PWA + 8 microservices on Kubernetes<br/>FHIR-native, event-driven"]

  IDP["OIDC identity provider<br/>Keycloak, run by the platform"]
  LLM["External LLM<br/>DeepSeek API → Gemini free tier"]
  MSG["Messaging channels<br/>Push FCM/APNs · SMS · Email"]
  OCI["OCI services<br/>Object Storage · Vault<br/>· Email Delivery"]

  PAT & STF & ADM -- "HTTPS (browser)" --> SHP
  PAT & STF & ADM -. "OIDC sign-in + PKCE" .-> IDP
  SHP -- "verify JWT with JWKS" --> IDP
  SHP -- "PII-redacted text only" --> LLM
  SHP -- "reminders, DPO alerts" --> MSG
  SHP -- "TLS" --> OCI
```

| External party | Data exchanged | Control |
|---|---|---|
| IdP | OIDC token; no clinical data | PKCE, token ≤ 15 minutes, staff must use MFA (`amr` contains `mfa`) |
| LLM | Question/context **with PII redacted** | Only the `ai` service has egress; every call goes through the redactor (ADR-0013) |
| Messaging channels | Minimal reminder content, phone number/email | Only the `notification` service has egress; content contains no diagnosis |
| OCI services | Documents, knowledge base, audit copy, encrypted backups, secrets, outgoing mail | Private buckets, key from Vault, instance principal (read-only secrets), TLS |

## 2. C4 level 2 — Container

The independently deployable units (containers) and each one's data store. Each service **owns** its own store; no service reads another service's DB.

```mermaid
flowchart TB
  USR(["User<br/>(browser)"])

  subgraph SHP["Smart Hospital Platform"]
    direction TB
    WEB["web<br/>React + TS + Mantine, nginx<br/>static SPA, strict CSP"]
    GW["api-gateway<br/>Spring Cloud Gateway<br/>layer 1 JWT, rate limit, block /internal"]

    subgraph BIZ["Java 21 · Spring Boot"]
      direction LR
      SCH["scheduling<br/>slots, booking, check-in"]
      CLI["clinical<br/>FHIR record, identity link,<br/>care relationship, break-glass"]
      DOC["document<br/>metadata, pre-signed URLs, scan"]
      NTF["notification<br/>reminder worker, retry, DLQ"]
      AUD["audit<br/>append-only, hash chain"]
    end

    subgraph PYS["Python 3.12 · FastAPI"]
      direction LR
      AI["ai<br/>RAG, summarization, extraction,<br/>chatbot, LLM router"]
      ML["ml<br/>no-show scoring,<br/>drift, retrain"]
    end

    BUS[["RabbitMQ<br/>exchange shp-events · CloudEvents"]]

    PG[("PostgreSQL<br/>scheduling")]
    RD[("Redis<br/>slot cache")]
    MGC[("MongoDB<br/>clinical")]
    MGD[("MongoDB<br/>document")]
    MGN[("MongoDB<br/>notification")]
    MGA[("MongoDB<br/>audit inbox")]
    MGI[("MongoDB<br/>ai")]
    MGM[("MongoDB<br/>ml")]
    AZR[("Azurite<br/>audit append blobs")]
    SRCH[("OpenSearch<br/>kb-chunks-v1")]
    MLF[("MLflow<br/>model registry")]
    OLL["Ollama in the cluster<br/>bge-m3 embedding"]
  end
  OBJ[("OCI Object Storage<br/>documents · quarantine · kb<br/>locked audit copy")]

  USR -- "/" --> WEB
  USR -- "/fhir, /api (same origin)" --> GW
  USR -. "direct PUT/GET with pre-signed URL" .-> OBJ

  GW --> SCH & CLI & DOC & NTF & AUD & AI & ML

  SCH -- "/internal: identity, role" --> CLI
  NTF -- "/internal: contact" --> CLI
  DOC -- "/internal: care check" --> CLI
  AI -- "user token (OBO)" --> CLI & SCH

  SCH --> PG & RD
  CLI --> MGC
  DOC --> MGD & OBJ
  NTF --> MGN
  AUD --> MGA & AZR
  AZR -- "sealed batches" --> OBJ
  AI --> MGI & SRCH & OLL & OBJ
  ML --> MGM & MLF

  SCH & CLI & DOC & ML -- "outbox → publish" --> BUS
  BUS -- "inbox → consume" --> NTF & AUD & AI & ML & CLI & SCH
```

| Container | Technology | Inbound communication | Outbound communication | Data owned |
|---|---|---|---|---|
| web | React, Vite, nginx | HTTPS `/` | — (the browser calls the gateway) | — |
| api-gateway | Spring Cloud Gateway (WebFlux) | HTTPS `/fhir`, `/api` | REST to services | — |
| scheduling | Java | REST, events E6, E7 | REST clinical, events E1–E5 | Schedule, Slot, Appointment |
| clinical | Java | REST, `/internal`, events E1/E4/E5 | events E6, E7 | Patient, Practitioner, Encounter, Observation, Condition… |
| document | Java | REST, `/internal` | Object Storage, events E8, E9 | DocumentReference + file |
| notification | Java worker | REST (optional message intake), events | Push/SMS/Email | reminder, delivery attempt |
| audit | Java worker | event E11 | Azurite, locked bucket copy | AuditEvent |
| ai | Python | REST, event E8 | external LLM, Ollama, OpenSearch, Object Storage, clinical (OBO) | kb, conversations, extraction job |
| ml | Python | REST, events E1/E5 | event E10, MLflow | feature state, prediction log, model |

## 3. Deployment view on OCI

One cloud environment replaces UAT and prod: **one OCI Ampere A1 VM** (4 OCPU / 24 GB, arm64) running **one k3d cluster
`shp`** with a single server node ([ADR-0021](adr/0021-single-oci-vm-k3s.md), [oci-k3d-runtime.md](../04-devops/oci-k3d-runtime.md)).
Terraform (`shp-infra`) creates the OCI resources SHP owns and can reuse an existing VM; the owner runs `apply` and the
bootstrap script. LearnGuard shares the account and possibly the VM, and the two systems take turns on 80/443.

```mermaid
flowchart TB
  NET(["Internet"])
  PROBE["GitHub Actions<br/>external probe"]

  subgraph VM["OCI Ampere A1 VM, Ubuntu arm64 (NSG: 80, 443 public; 22 admin_cidrs)"]
    direction TB
    subgraph DOCKER["Docker"]
      LB["k3d-shp-serverlb :80 :443"]
      NODE["k3d-shp-server-0<br/>k3s; API on 127.0.0.1:6443"]
    end
    DISK[("/srv/shp<br/>server · containerd · storage · backup")]
    LG["LearnGuard containers<br/>(another project)"]
  end

  OBJ[("Object Storage<br/>private buckets")]
  VAULT["OCI Vault"]
  MAIL["OCI Email Delivery"]
  GHCR[("GHCR<br/>signed arm64 images")]

  NET --> LB --> NODE
  PROBE --> LB
  NODE --- DISK
  NODE -- "S3 API" --> OBJ
  NODE -- "instance principal" --> VAULT
  NODE -- "SMTP" --> MAIL
  NODE -- "pull by digest" --> GHCR
```

**Inside the cluster** (repo `shp-gitops`): Argo CD creates the add-ons first (sync wave `-3`), then the baseline, then the services.

```mermaid
flowchart LR
  subgraph K8S["k3d cluster shp (one node)"]
    direction TB
    subgraph PLAT["Platform add-ons (platform/addons)"]
      direction LR
      ARGO["argocd<br/>Argo CD"]
      CM["cert-manager<br/>ClusterIssuer"]
      KY["kyverno<br/>admission policy"]
      RO["argo-rollouts<br/>canary"]
      KE["keda<br/>scale by queue/cron"]
      EG["envoy-gateway-system<br/>Gateway API"]
      OT["observability<br/>OTel · Loki · Tempo ·<br/>Prometheus · Grafana"]
      ESO["external-secrets<br/>OCI Vault sync"]
    end
    subgraph DATAS["data stores (local-path volumes)"]
      STORES[("PostgreSQL x2 · MongoDB · Redis<br/>RabbitMQ · OpenSearch · Azurite")]
    end
    subgraph APPS["namespace shp-apps (shp-baseline)"]
      direction LR
      GWY["Gateway shp-gateway<br/>HTTPS listener"]
      NP["NetworkPolicy<br/>default-deny-ingress"]
      SVCS["9 Deployment/Rollout<br/>microservice chart<br/>HPA · PDB · probe"]
      SEC["Kubernetes Secrets<br/>(encrypted at rest)"]
    end
  end
  ARGO -- "sync from shp-gitops" --> PLAT & APPS
  EG --> GWY --> SVCS
  KY -. "block violating pods" .-> SVCS
  KE -. "scale" .-> SVCS
  RO -. "control canary" .-> SVCS
  ESO -. "write" .-> SEC
  SEC -. "env / files" .-> SVCS
  SVCS -- "TLS (internal CA)" --> STORES
```

| Kyverno policy | Purpose |
|---|---|
| `shp-restrict-registry` | Allow images only from the project's GHCR path |
| `shp-verify-signature` | Images must have a cosign keyless signature from the CI pipeline (NFR-SEC6) |
| `shp-disallow-latest` | Forbid the `latest` tag, require a fixed tag/digest |
| `shp-require-resources-probes` | Require requests/limits and readiness/liveness probes |

Kyverno runs in Audit mode first, then Enforce (ADR-0021).

## 4. Trust zones and network flow

Every arrow that crosses a zone boundary has a control point. The default is **deny**; only the flows that are needed are opened.
The STRIDE analysis for each of these flows is in [threat-model.md](threat-model.md).

```mermaid
flowchart LR
  subgraph Z0["Z0 — Untrusted"]
    BR(["Browser"])
  end

  subgraph Z1["Z1 — Edge"]
    direction TB
    GWY["Envoy Gateway<br/>TLS (Let's Encrypt)<br/>no WAF"]
  end

  subgraph Z2["Z2 — Application (shp-apps, default-deny)"]
    direction TB
    WEB["web"]
    GW["api-gateway<br/>layer 1 JWT check"]
    SVC["business services<br/>re-check JWT + ABAC"]
    INT["/internal/v1/**<br/>only the listed services"]
    IDP["Keycloak"]
  end

  subgraph Z3["Z3 — Data (in cluster, no host port)"]
    DATA[("DB · RabbitMQ · OpenSearch · Azurite")]
  end

  subgraph Z4["Z4 — Controlled external"]
    direction TB
    LLM["LLM API"]
    MSGP["Push/SMS/Email"]
    OCIS["OCI Object Storage · Vault"]
  end

  BR -- "HTTPS" --> GWY
  GWY -- "/" --> WEB
  GWY -- "/fhir, /api" --> GW --> SVC
  SVC -- "NetworkPolicy + app role internal.*" --> INT
  SVC -- "credential from Vault, TLS" --> DATA
  SVC -- "S3 API" --> OCIS
  BR -. "pre-signed URL, 5–10 minutes" .-> OCIS
  SVC -- "egress only ai → LLM<br/>(after PII redaction)" --> LLM
  SVC -- "egress only notification" --> MSGP
  GW & SVC -. "JWKS" .-> IDP
```

| Boundary | Control | If it is crossed |
|---|---|---|
| Z0 → Z1 | OCI security rules (80/443; 22 from `admin_cidrs`), TLS, rate limiting | Other ports are not reachable; there is no WAF |
| Z1 → Z2 | Only routes `/`, `/fhir`, `/api`; **there is no `/internal` route** | 404 at the gateway |
| Gateway → service | Services **do not trust** headers added by the gateway; they verify the token themselves | Forged/expired token → 401 right at the service |
| Service → service | Label-based NetworkPolicy + workload token with `aud` = target service | Blocked at the network layer **and** the application layer |
| Z2 → Z3 | No NodePort or host port, NetworkPolicy, per-store credential, in-cluster TLS (GOP-23) | Stores cannot be reached from the Internet |
| Z2 → Z4 | Egress NetworkPolicy narrowed per service (GOP-13); only `ai` reaches the LLM and `notification` the message providers | Other services cannot call those providers |
| Pod → instance metadata | Egress deny except External Secrets Operator, plus a host rule on the `k3d-shp` network | A pod cannot act as the VM |
| Browser → Object Storage | Pre-signed URL: 1 object, 1 operation, 5 minutes (read) / 10 minutes (write) | A disclosed link works only for a short time, and every download URL is audited |

The VM host is a further boundary: its kernel and Docker daemon are shared with LearnGuard
([threat model](threat-model.md) DF-15, accepted residual risk).

## 5. Identity, authentication and authorization

### 5.1 Sign-in and API calls

```mermaid
sequenceDiagram
    autonumber
    actor U as User
    participant W as web (SPA)
    participant IDP as IdP (Keycloak)
    participant GW as api-gateway
    participant S as Service (e.g. clinical)
    participant C as clinical /internal identity

    U->>W: open the page
    W->>IDP: Authorization Code + PKCE (code_challenge)
    IDP->>U: sign in (staff: MFA required)
    IDP-->>W: code
    W->>IDP: exchange code + code_verifier
    IDP-->>W: access token (≤ 15 minutes, kept in memory only)
    W->>GW: GET /fhir/Patient/123 (Bearer)
    GW->>GW: Layer 1: signature, iss, aud, exp (JWKS cache)
    GW->>S: forward the token unchanged
    S->>S: Layer 1 again + Layer 2 role (patient/doctor/nurse/admin/dpo)
    S->>C: Layer 3: sub → fhirUser (60 s cache, check disabled)
    S->>S: Layer 4: matrix + relationship (own / care / break-glass)
    S->>S: Layer 5: enforce the filter in the query (e.g. patient = self)
    S--)S: Layer 6: emit audit-recorded (allow and deny)
    S-->>U: 200, or 403 / 404 (does not reveal existence)
```

### 5.2 Control layers and where they are enforced

```mermaid
flowchart LR
  T(["Token"]) --> L1["1. Authentication<br/>signature · iss · aud · exp · mfa"]
  L1 --> L2["2. Role<br/>from the roles claim"]
  L2 --> L3["3. FHIR identity<br/>sub → Patient/… | Practitioner/…"]
  L3 --> L4["4. Resource policy<br/>contracts/authz/matrix.yaml<br/>deny by default"]
  L4 --> L5["5. Data filtering<br/>enforce conditions in the query"]
  L5 --> OK(["Data returned"])
  L1 & L2 & L3 & L4 -. "deny" .-> DENY(["401 / 403 / 404"])
  L4 & DENY -.-> L6["6. Audit every decision"]

  classDef gw fill:#e8f1ff,stroke:#3b6db3;
  class L1 gw;
```

Layer 1 runs at **both** the gateway and the service; layers 2–6 run only in the service that owns the data (the `shp-web` + `shp-authz` libraries). The matrix is embedded in the jar at
build time and used to generate tests automatically; an endpoint missing `@RequireShpAuthz` makes the test fail.

### 5.3 On-behalf-of calls and internal calls

```mermaid
flowchart TB
  subgraph OBO["AI reading/writing patient data"]
    direction LR
    U1(["Doctor token<br/>aud = ai"]) --> AI1["ai"]
    AI1 -- "RFC 8693 token exchange /<br/>on-behalf-of" --> IDP1["IdP"]
    IDP1 -- "new token: still the doctor,<br/>aud = clinical" --> AI1
    AI1 --> CLI1["clinical<br/>applies the matrix for that same doctor"]
  end
  subgraph S2S["Service calling /internal"]
    direction LR
    SCH2["scheduling"] -- "workload token<br/>aud = clinical, role internal.clinical" --> CLI2["clinical /internal/v1/…"]
    NP2["NetworkPolicy"] -. "only for the scheduling,<br/>notification, document labels" .-> CLI2
  end
  subgraph JOB["Background jobs"]
    direction LR
    J["slot generation · scoring · cleanup"] -- "service identity<br/>audit: actor=system, HOPERAT" --> D["the service's own DB"]
  end
```

AI **has no permissions of its own** to read records: if a doctor is not allowed to view a patient, AI calling on the doctor's behalf is denied as well. Every write
from AI (creating an `Observation` from extraction, booking via the chatbot) runs **only after the user confirms**.

Keycloak is the identity provider in every environment ([ADR-0017](adr/0017-keycloak-identity-everywhere.md)); service
tokens come from its client credentials, which are held in OCI Vault.

## 6. Protecting health data

### 6.1 Data classification and where it is stored

```mermaid
flowchart LR
  subgraph C1["Highly sensitive — PHI"]
    direction TB
    R1["FHIR records: diagnosis,<br/>vital signs, allergies"]
    R2["Documents: result PDFs/images"]
  end
  subgraph C2["Personal identifiers — PII"]
    direction TB
    P1["Full name, date of birth,<br/>phone number, email, national ID"]
  end
  subgraph C3["Operational"]
    direction TB
    O1["Audit: who, when, what<br/>(contains no clinical content)"]
    O2["Metrics, traces, logs<br/>(contain no PII)"]
  end

  R1 --> MGC[("MongoDB clinical<br/>encrypted at rest, private")]
  P1 --> MGC
  R2 --> BL[("Object Storage documents<br/>private bucket<br/>ClamAV optional")]
  O1 --> WORM[("Azurite + locked<br/>Object Storage copy")]
  O2 --> MON[("Loki · Tempo · Prometheus<br/>3-day retention")]
```

| Rule | Where it is enforced |
|---|---|
| Only `clinical` stores phone numbers/email; a single internal endpoint returns contact details, and every call is audited | `clinical` `/internal/v1/patients/{id}/contact` |
| Events contain no raw PII/PHI (only IDs, `ageBand`, status) | JSON Schema in `contracts/events`, checked at publish time |
| Logs/traces contain no PII; IP addresses in the audit are masked | `shp-service-defaults`, `AuditRecordBuilder` |
| All text sent to an LLM outside the cluster must go through PII redaction | The `ai` LLM router (PY-06); there is no off switch for DeepSeek/Gemini |
| Patients only see finished visits and released documents | Authorization layers 4–5 |
| TLS in transit; secrets mastered in OCI Vault; off-VM backups encrypted with age | cert-manager, External Secrets Operator, backup CronJobs (ADR-0022, ADR-0025) |

### 6.2 Tamper-proof audit

```mermaid
flowchart LR
  ANY["Every service<br/>(allow + deny)"] -- "E11 audit.recorded<br/>via outbox" --> BUS[["Bus"]]
  BUS --> AUD["audit service<br/>inbox (exactly once)"]
  AUD -- "batch 60 s / 5,000 records<br/>NDJSON appended to blob" --> AZR[("Azurite<br/>persistent volume")]
  AZR -- "sealed batch, ≤ 15 min (GOP-19)" --> WORM[("Object Storage<br/>locked retention rule")]
  WORM -. "header of each batch:<br/>prevHash → SHA-256 chain" .-> VER["audit-verify<br/>detects a broken chain"]
  AUD --> DPO(["DPO: look up, review<br/>break-glass, alerts"])
```

The locked bucket copy is the immutable original: overwrite and delete must be rejected (not verified on a real bucket
yet). The query store for audit search on OCI is not decided ([threat model](threat-model.md) G17).

## 7. Reliability of the event flow

Writing data and publishing the event **never diverge**: the event is in the same transaction as the data, and every consumer processes exactly once.

```mermaid
sequenceDiagram
    participant API as Use case (app/)
    participant DB as Producer's DB
    participant RL as Outbox relay
    participant BUS as Bus (at-least-once)
    participant IN as Inbox consumer
    participant CDB as Consumer's DB
    participant DLQ as Dead-letter

    API->>DB: BEGIN · write data · outbox.add(event) · COMMIT
    loop every ~1 second
        RL->>DB: fetch unsent events (SKIP LOCKED / lockedUntil)
        RL->>BUS: publish CloudEvent (id UUIDv7, traceparent)
        RL->>DB: mark as sent
    end
    Note over RL,BUS: Relay dies after publish, before marking → resend → duplicate
    BUS->>IN: deliver event (may repeat)
    IN->>CDB: BEGIN · INSERT inbox(event.id) · process · COMMIT
    alt event.id is already in the inbox
        IN-->>BUS: ack, skip (exactly once)
    else transient processing error
        IN-->>BUS: nack → retry with backoff
    else error repeated beyond the threshold
        BUS->>DLQ: move to dead-letter + alert
    end
```

## 8. CI/CD and GitOps

### 8.1 Four repositories

```mermaid
flowchart LR
  APP["smart-hospital-platform<br/>services, libs, web, contracts, docs<br/>caller svc-*.yml"]
  TPL["shp-platform-templates<br/>reusable workflows<br/>microservice chart (OCI)"]
  INF["shp-infra<br/>Terraform OCI root<br/>k3d bootstrap scripts"]
  OPS["shp-gitops<br/>Argo CD root, add-ons, policy,<br/>per-service values"]

  APP -- "uses …@vX.Y.Z (pinned version)" --> TPL
  INF -- "uses terraform-checks" --> TPL
  APP -- "bot: PR changing the image tag/digest" --> OPS
  OPS -- "microservice chart (OCI artifact)" --> TPL
  INF -- "bootstrap: create k3d + install Argo CD pointed at it" --> OPS
```

### 8.2 Pipeline of a service

```mermaid
flowchart LR
  PR(["PR into main"]) --> CHK
  subgraph CHK["Mandatory checks (any failure stops)"]
    direction TB
    C1["format · lint"] --> C2["build, warnings = errors"]
    C2 --> C3["unit + integration tests<br/>Testcontainers, coverage ≥ 70%"]
    C3 --> C4["dependency scan · CodeQL"]
    C4 --> C5["hadolint · gitleaks"]
    C5 --> C6["contracts, authz matrix,<br/>traceability (qa.yml)"]
  end
  CHK --> REV{"CODEOWNERS review<br/>+ green pr-gate"}
  REV -- "merge (squash, linear)" --> MAIN(["main"])
  MAIN --> IMG
  subgraph IMG["container.yml"]
    direction TB
    I1["build linux/arm64 image<br/>GitHub arm runner"] --> I2["scan: block High/Critical with a fix"]
    I2 --> I3["SBOM"] --> I4["cosign keyless (GitHub OIDC)"] --> I5["push GHCR (digest)"]
  end
  IMG --> P1["PR to shp-gitops<br/>(new digest)"]
  P1 --> G1{"human review"}
  G1 -- "merge" --> A1["Argo CD sync → k3d<br/>Argo Rollouts canary"]
```

There is no manual `kubectl apply` or `helm install` of workloads: Argo CD is the only path that changes them. **Rollback = revert the commit** in `shp-gitops`.
CI holds no OCI credential and no self-hosted runner runs on the VM ([ADR-0026](adr/0026-arm64-supply-chain.md)).

### 8.3 Approval gates

| Action | Mechanism | Approver |
|---|---|---|
| Merge code | PR + green CI + CODEOWNERS | Service owner or PM |
| Deploy | GitOps PR in `shp-gitops` | DevOps |
| Change OCI resources | Reviewed Terraform plan | Repository owner applies |
| Bootstrap, upgrade, rebuild, `shp-up` / `shp-down` | Scripts in `shp-infra/bootstrap/` | Repository owner runs on the VM |

## 9. Environments and lifecycle

```mermaid
stateDiagram-v2
    [*] --> NotCreated
    NotCreated --> Running: terraform apply + install-k3d.sh (owner)
    Running --> Stopped: shp-down (backup, scale stores to 0, stop k3d)
    Stopped --> Running: shp-up (start k3d, wait Healthy, smoke test)
    Running --> Running: deploy via GitOps PR
    Running --> NotCreated: uninstall-k3d.sh (--purge-data removes /srv/shp)
    NotCreated: Not created
    Stopped: Stopped (data kept, ports 80/443 free)
```

| | local | OCI |
|---|---|---|
| Runs on | kind on the dev machine | k3d on one Ampere A1 VM |
| Purpose | writing code, testing with all dependencies | integration, acceptance, load testing, demo |
| IdP | Keycloak | Keycloak |
| Bus | RabbitMQ | RabbitMQ |
| Object storage | Azurite today; S3-compatible store planned | OCI Object Storage (audit: Azurite + locked copy) |
| Search | OpenSearch (profile `full`) | OpenSearch |
| Secrets | env / Kubernetes Secrets | OCI Vault + External Secrets Operator |
| Policy | NetworkPolicy disabled | enabled |
| Provisioned by | dev (`make -C dev …`) | repository owner |

The **local cluster** (`dev/`) uses the **same `microservice` chart** as the cloud:

```mermaid
flowchart LR
  subgraph KIND["kind cluster on the dev machine"]
    direction TB
    subgraph CORE["profile core (~6 GB)"]
      direction LR
      kPG[("PostgreSQL")]
      kMG[("MongoDB replica set")]
      kRD[("Redis")]
      kRMQ[["RabbitMQ"]]
      kAZ[("Azurite")]
      kKC["Keycloak<br/>+ seed users"]
    end
    subgraph FULL["profile full (extra)"]
      direction LR
      kOS[("OpenSearch")]
      kOL["Ollama"]
      kAV["ClamAV"]
      kMF[("MLflow")]
      kOB["Grafana · Tempo ·<br/>Prometheus · Loki"]
    end
    kSVC["8 services + web<br/>microservice chart"]
  end
  kSVC --> CORE
  kSVC -.-> FULL
```

## 10. Observability

```mermaid
flowchart LR
  subgraph PODS["Every service"]
    direction TB
    OT1["OpenTelemetry SDK / agent<br/>trace · metric · log"]
    ACT["/actuator/prometheus<br/>/health/liveness · readiness"]
  end
  OT1 -- "OTLP" --> COL["OTel Collector<br/>namespace observability<br/>PII filtering, env/service labels"]
  ACT -- "scrape" --> PROM
  COL --> TEMPO[("Tempo<br/>traces, 3 days")]
  COL --> LOKI[("Loki<br/>logs, 3 days")]
  COL --> PROM[("Prometheus<br/>3 days, 2 GB")]
  PROM & LOKI & TEMPO --> GRAF["Grafana (SSH tunnel only)<br/>RED, SLO, DLQ, backup,<br/>platform dashboards"]
  PROM --> ALR["Alertmanager<br/>SLO burn, disk, DLQ,<br/>backup, cert"]
  PROM --> RO["Argo Rollouts<br/>AnalysisTemplate"]
  ALR -- "SMTP, OCI Email Delivery" --> ONC(["Owner"])
  EXT["GitHub Actions probe<br/>every 5 minutes"] -- "HTTPS /healthz, TLS expiry" --> EDGE["public gateway"]
  EXT -- "failed run email" --> ONC
```

`traceparent` is included in every CloudEvent, so a trace crosses REST and events (e.g. booking → reminder → no-show scoring). The stack is specified in
[oci-observability.md](../04-devops/oci-observability.md); locally the same tools run in profile `full`.

## 11. AI and ML

### 11.1 LLM router with fallback

```mermaid
stateDiagram-v2
    [*] --> KiemDauVao
    KiemDauVao --> TuChoi: too long / prompt injection pattern
    KiemDauVao --> TruyHoi: valid
    TruyHoi --> RetrievalOnly: no chunk above the threshold
    TruyHoi --> Redact: context available (after security trimming)
    Redact --> DeepSeek
    DeepSeek --> KiemKetQua: OK
    DeepSeek --> Gemini: timeout / 5xx / 429 / circuit open
    Gemini --> KiemKetQua: OK
    Gemini --> Ollama: error (local only, profile full)
    Gemini --> RetrievalOnly: error (OCI: no local generative model)
    Ollama --> KiemKetQua: OK
    Ollama --> RetrievalOnly: error
    KiemKetQua --> TraLoi: valid schema, citations match chunks, no diagnosis
    KiemKetQua --> RetrievalOnly: does not pass
    TraLoi --> [*]
    RetrievalOnly --> [*]
    TuChoi --> [*]
    KiemDauVao: Input validation
    TruyHoi: Hybrid retrieval BM25 + vector
    Redact: PII redaction
    KiemKetQua: Output validation
    TraLoi: Answer + citations
    RetrievalOnly: Return only the list of documents
    TuChoi: Reject
```

Every call writes an `ai-query` audit record (model, tokens, cost, fallback level — **not** the question content). The daily token budget and the per-model circuit
breaker live in the shared router (PY-08, PY-09).

### 11.2 MLOps for the no-show model

```mermaid
flowchart LR
  subgraph TRAIN["Training (job on the cluster)"]
    direction TB
    D1[("Synthetic-data Parquet<br/>versioned hash")] --> D2["data validation<br/>(pandera)"]
    D2 --> D3["shared feature package<br/>(train = serve)"]
    D3 --> D4["LR baseline · LightGBM"]
    D4 --> D5["MLflow run<br/>parameters, metrics, git SHA, image digest"]
  end
  D5 --> GATE{"Quality gate<br/>AUC ≥ 0.75 · subgroups · ECE ≤ 0.05<br/>p95 ≤ 100 ms · no regression"}
  GATE -- "not passed" --> KEEP["keep the production model<br/>+ alert with the reason"]
  GATE -- "passed" --> CAND["registry alias candidate<br/>+ model card"]
  CAND --> SH["shadow ≥ 1,000 predictions / 24 h"]
  SH --> C10["canary 10%"] --> C50["canary 50%"] --> PROD["alias production"]
  C10 & C50 -. "AnalysisTemplate violation" .-> RB["automatic rollback"]

  subgraph SERVE["Serving and monitoring"]
    direction TB
    E1["E1 appointment-booked"] --> SC["ml scoring"] --> E10["E10 no-show-scored → notification"]
    E5["E5 status-changed (real label)"] --> MON["daily job:<br/>PSI drift · 14-day rolling AUC"]
  end
  PROD --> SC
  MON -- "drift / AUC drop,<br/>≥ 500 new labels, 7-day cooldown" --> TRAIN
```

## 12. Diagram → decision mapping

| Diagram | Decision / source document |
|---|---|
| §1, §2 C4 | [ADR-0001](adr/0001-microservice-boundaries.md), [ADR-0008](adr/0008-polyglot-persistence.md), [ADR-0014](adr/0014-database-per-service-review.md), [ADR-0015](adr/0015-java-for-all-services.md), [ADR-0016](adr/0016-frontend-web-app.md) |
| §3 Deployment | [ADR-0021](adr/0021-single-oci-vm-k3s.md), [ADR-0022](adr/0022-in-cluster-data-stores-and-backup.md), [oci-k3d-runtime.md](../04-devops/oci-k3d-runtime.md); repos `shp-infra`, `shp-gitops` |
| §4 Network | ADR-0021, [ADR-0023](adr/0023-documents-kb-audit-storage.md), [ADR-0025](adr/0025-secrets-and-keys-oci-vault.md); [overview §1](overview.md#1-overall-architecture-diagram) |
| §5 Identity | [15-authorization.md](detailed-design/15-authorization.md), [07-api-conventions.md](detailed-design/07-api-conventions.md) |
| §6 Data | [05-storage-audit-blob.md](detailed-design/05-storage-audit-blob.md), [ADR-0013](adr/0013-llm-deepseek-gemini-local-embedding.md) |
| §7 Events | [13-events.md](detailed-design/13-events.md), [ADR-0005](adr/0005-booking-consistency.md) |
| §8 CI/CD | [ADR-0009](adr/0009-cicd-ephemeral-environments.md), [ADR-0026](adr/0026-arm64-supply-chain.md), [ADR-0010](adr/0010-repository-strategy.md) |
| §9 Environments | ADR-0009, ADR-0011, [dev/README.md](../../dev/README.md) |
| §10 Observability | [oci-observability.md](../04-devops/oci-observability.md) |
| §11 AI/ML | [ADR-0006](adr/0006-llm-router-fallback.md), ADR-0013, [ADR-0007](adr/0007-no-show-ml-mlops.md), [06-data-ai.md](detailed-design/06-data-ai.md), [16-mlops.md](detailed-design/16-mlops.md) |

When the architecture changes: update the ADR first, then update the corresponding diagram here and in [overview.md](overview.md) in the same PR.
