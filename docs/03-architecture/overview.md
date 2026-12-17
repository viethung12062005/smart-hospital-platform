# Architecture Overview — Smart Hospital Platform

> Status: **Approved — G3 passed on 2026-10-26**. The platform sections were updated for OCI (ARC-30, ADR-0021..0026)
> after that gate and have not had a human architecture review. The OCI environment is **not built or measured yet**.
>
> Project 5 — Cloud Application Development. A concise, FHIR-native microservice system, running on one OCI Ampere A1 VM
> (k3d) and portable to other Kubernetes. Uses only **synthetic patient data**.
>
> Detailed diagrams per view (C4, OCI deployment, network trust zones, identity, data protection, CI/CD, environments, observability, AI/ML):
> [architecture-diagrams.md](architecture-diagrams.md).

Contents: [1. Overall architecture diagram](#1-overall-architecture-diagram) · [2. Communication between modules](#2-communication-between-modules) ·
[3. Source modules](#3-source-modules) · [4. Inside a Java service](#4-inside-a-java-service) · [5. Business flows](#5-end-to-end-business-flow-main-vertical-slice) ·
[6. Service catalog](#6-service-catalog) · [7. Infrastructure mapping: OCI ↔ local](#7-infrastructure-mapping-oci--local) · [8. Security](#8-security-summary--details-in-the-p3-threat-model)

## 1. Overall architecture diagram

The system consists of **8 services** running on Kubernetes:
- **6 Java services**: `api-gateway` + 5 business services.
- **2 Python services**: `ai`, `ml`.

Services communicate in two ways:
- **Synchronous**: REST, always through the gateway from the client side.
- **Asynchronous**: CloudEvents on the message bus.

Each service **owns its own data store**.

```mermaid
flowchart LR
  subgraph USERS["Users — Web PWA (desktop + mobile)"]
    direction TB
    PAT["Patient"]
    STF["Doctor · Nurse"]
    ADM["Admin · DPO"]
  end

  IDP["OIDC identity<br/>Keycloak (every environment)"]

  subgraph EDGE["Edge"]
    direction TB
    ING["Envoy Gateway<br/>TLS (Let's Encrypt)"]
  end

  WEBAPP["web — SPA on nginx<br/>React · TypeScript · Mantine<br/>HTTPRoute /"]
  GW["api-gateway<br/>Spring Cloud Gateway<br/>/fhir · /api · JWT validation · block /internal"]

  subgraph JAVA["Business services — Java 21 · Spring Boot 4"]
    direction TB
    SCH["scheduling<br/>schedules, slots, booking"]
    CLI["clinical<br/>FHIR records, account linking"]
    DOC["document<br/>documents, pre-signed URLs"]
    NTF["notification<br/>reminders, message delivery"]
    AUD["audit<br/>immutable log"]
  end

  subgraph PY["AI/ML services — Python 3.12"]
    direction TB
    AI["ai — FastAPI<br/>RAG, summarization, extraction"]
    ML["ml — FastAPI + LightGBM<br/>no-show prediction"]
  end

  BUS[["Message bus — CloudEvents<br/>RabbitMQ (every environment)"]]

  subgraph DATA["Data stores (one database per service)"]
    direction TB
    PG[("PostgreSQL<br/>scheduling")]
    RD[("Redis<br/>free slot cache")]
    MG[("MongoDB<br/>clinical · document · notification<br/>audit · ai · ml")]
    BL[("OCI Object Storage<br/>documents · kb · locked audit copy")]
    AZR[("Azurite<br/>audit append blobs")]
    SR[("OpenSearch<br/>RAG knowledge base")]
    MF[("MLflow<br/>model registry")]
  end

  subgraph EXT["External services / models"]
    direction TB
    LLM["LLM: DeepSeek API → Gemini free tier"]
    OLL["Ollama in cluster<br/>bge-m3 embeddings · last fallback"]
    MSG["Push FCM/APNs · SMS · Email"]
  end

  USERS --> ING
  USERS -. login .-> IDP
  ING -- "/" --> WEBAPP
  ING -- "/fhir, /api" --> GW
  GW -. JWKS .-> IDP
  GW --> SCH & CLI & DOC & NTF & AUD & AI & ML

  SCH & CLI & DOC & ML <--> BUS
  BUS --> NTF & AUD & AI

  SCH --> PG & RD
  CLI & DOC & NTF & AUD --> MG
  DOC --> BL
  AUD --> AZR
  AZR -- "sealed batches ≤ 15 min" --> BL
  AI --> MG & SR & BL
  ML --> MG & MF
  USERS -. "direct upload/download via pre-signed URL" .-> BL

  AI --> LLM & OLL
  NTF --> MSG
```

Notes on the diagram:
- **Web interface** ([ADR-0016](adr/0016-frontend-web-app.md)): `web` only serves static files (SPA). The browser loads the SPA from `/`, logs in with OIDC (PKCE) against Keycloak (the same registration UI by phone number or email in every environment),
  then calls same-origin APIs through `/fhir`, `/api` → gateway (no CORS needed). Role-based menus are navigation only; actual permissions are enforced by the backend.
- **Trust boundary.** Every external request passes through Envoy Gateway, then `api-gateway`. There is no WAF.
  - The gateway validates the token at the edge.
  - Each service **re-validates the token** and enforces detailed authorization per the [matrix](detailed-design/15-authorization.md).
  - The `/internal/**` path has no route at the gateway; only services inside the cluster can call it.
- **Data leaving the cluster.**
  - Only `ai` calls external LLMs, and must mask PII before sending.
  - Only `notification` calls messaging providers.
  - Rule for the cloud values: besides the storage, secret and telemetry paths designed in the ADRs, only these two services may open egress to the Internet (the `microservice` chart has `networkPolicy.egress`).
    Local (kind) disables NetworkPolicy.
- **Observability.** All services export traces/metrics/logs via OpenTelemetry (not drawn for brevity), see §7.

## 2. Communication between modules

### 2.1 Asynchronous — events on the bus
**outbox → bus → inbox** model:
- The producer writes data and the event in the **same transaction**.
- The bus delivers at least once.
- The consumer processes each event **exactly once** via the inbox.

Each hexagon is an event group (topic `shp-events`, filtered by `type`). Details: [13-events.md](detailed-design/13-events.md).

```mermaid
flowchart LR
  SCH["scheduling"]
  CLI["clinical"]
  DOC["document"]
  ML["ml"]
  ALL(["all services"])
  NTF["notification"]
  AI["ai"]
  AUD["audit"]

  EA{{"E1–E5 appointments<br/>booked · cancelled · rescheduled<br/>checked-in · status-changed"}}
  EB{{"E6 encounter-finished"}}
  EC{{"E7 patient-merged"}}
  ED{{"E8 document-uploaded"}}
  EE{{"E9 document-released"}}
  EF{{"E10 no-show-scored"}}
  EG{{"E11 audit.recorded"}}

  SCH --> EA --> NTF & ML & CLI
  CLI --> EB --> SCH
  CLI --> EC --> SCH & NTF & ML & DOC
  DOC --> ED --> AI
  DOC --> EE --> NTF
  ML --> EF --> NTF
  ALL --> EG --> AUD
```

Which events each consumer receives in group E1–E5 (diagram merged for brevity):

| Event | Consumer |
|---|---|
| E1–E3 | notification, ml, clinical |
| E4 checked-in | clinical |
| E5 status-changed | ml, clinical |

### 2.2 Synchronous — internal REST `/internal/v1/**`
- Callable only from inside the cluster; the gateway has no route here.
- Has a timeout; every read of sensitive data writes an audit record.
- Endpoint: [09-api-clinical.md](detailed-design/09-api-clinical.md) §4.

`ai` calls clinical's public API **with the user's token** (on-behalf-of), not with its own permissions.

```mermaid
flowchart LR
  SCH["scheduling"] -- "identity · doctor role · age group" --> CLI["clinical"]
  NTF["notification"] -- "contact information (the only endpoint with phone/email)" --> CLI
  DOC["document"] -- "check care relationship" --> CLI
  AI["ai"] -- "read records with user token" --> CLI
  CLI -- "document list for timeline" --> DOC
```

## 3. Source modules

The application repo is one **Maven multi-module** for the Java part, plus two independent Python projects. Each service has:
- A Dockerfile and its own `.github/workflows/svc-<name>.yml` pipeline;
- `deploy/values-local.yaml` for the kind cluster.

```text
pom.xml                         # Root Maven: Spring Boot 4.1.2, Java 21, Spotless, JaCoCo ≥ 70%, -Werror
libs/java/shp-*/                # 7 shared libraries (written by SA, devs only use them)
services/<6 Java services>/     # gateway, scheduling, notification, clinical, document, audit
services/ai/  services/ml/      # Python 3.12 (pyproject, ruff, mypy, pytest)
contracts/                      # source of truth: openapi, events (JSON Schema), authz/matrix.yaml, terminology, db
dev/                            # kind cluster + Helm for local runs (make -C dev ...)
tools/                          # scaffold services, contract checks, generate plans
docs/                           # BA, requirements, architecture, DevOps, plan
```

Dependency relationships between modules (arrow = "uses"):

```mermaid
flowchart TB
  subgraph SVC["services/ — devs write business logic"]
    direction LR
    GW["gateway"]
    SCH["scheduling"]
    NTF["notification"]
    CLI["clinical"]
    DOC["document"]
    AUD["audit"]
    AI["ai (Python)"]
    ML["ml (Python)"]
  end

  subgraph LIB["libs/java/ — shared foundation (SA)"]
    direction LR
    DP["shp-data-postgres<br/>outbox · inbox · Idempotency-Key<br/>Flyway V0_1"]
    DM["shp-data-mongo<br/>outbox · inbox · Idempotency-Key<br/>transaction with retry"]
    WEB["shp-web<br/>standard errors (Problem/OperationOutcome)<br/>@RequireShpAuthz · identity · SecurityFilterChain"]
    SEC["shp-security<br/>JWT: issuer · audience · staff MFA"]
    EV["shp-events<br/>CloudEvents · schema validation · audit record"]
    MSG["shp-messaging<br/>Spring Cloud Stream: publish · idempotent receive · DLQ<br/>RabbitMQ"]
    AZ["shp-authz<br/>matrix + authorization engine"]
    SD["shp-service-defaults<br/>health · info · OTel · virtual threads"]
  end

  subgraph CON["contracts/ — contracts, reviewed before coding"]
    direction LR
    CEV["events/*.json"]
    CAZ["authz/matrix.yaml"]
    COA["openapi/*.yaml · db/*.js"]
  end

  SCH --> DP
  NTF & CLI & DOC & AUD --> DM
  SCH & NTF & CLI & DOC & AUD --> MSG
  MSG --> EV & SD
  DP & DM --> WEB
  DP & DM --> EV
  GW --> SEC & SD
  WEB --> SEC & EV & SD
  EV --> AZ
  EV -. embedded at build time .-> CEV
  AZ -. embedded at build time .-> CAZ
  AI & ML -.-> CON
```

Notes:
- Services declare only `shp-data-*` and `shp-messaging` directly; the rest (`shp-web`, `shp-events`, …) comes transitively.
  The gateway is WebFlux, so it uses only `shp-security` + `shp-service-defaults` and does not pull in Spring MVC.
- Event schemas and the authorization matrix are **embedded into the jar at build time**, so services always run the reviewed version.
- All services implement `contracts/openapi` correctly; `contracts/db/*.js` initializes collections for notification/ml.
- `ai`, `ml` read the same schema/matrix through Python libraries (PY-01..05, SA).

| Module | Role | Who edits |
|---|---|---|
| `shp-service-defaults` | Common configuration for all services: actuator `/health/{liveness,readiness}`, `/info`, `/prometheus`; OTel; graceful shutdown; virtual threads | SA |
| `shp-authz` | Reads `contracts/authz/matrix.yaml` (embedded), `AuthorizationEngine.decide` — deny by default | SA |
| `shp-events` | `CloudEvents.create` (UUIDv7, traceparent, ≤ 64 KB), `EventSchemas.validate`, `AuditRecordBuilder` (IP masking) | SA |
| `shp-security` | Shared JWT rules for servlet (services) and reactive (gateway) | SA |
| `shp-web` | Error handling → Problem Details; `@RequireShpAuthz` (red test if an endpoint forgets it); identity resolution `sub → Patient/…`; `IdempotencyKeys` | SA |
| `shp-data-postgres` | Outbox + relay (`SKIP LOCKED`), inbox, Idempotency-Key, audit sink — tables created by Flyway | SA |
| `shp-data-mongo` | As above for MongoDB (`findAndModify` + `lockedUntil`), `MongoMessaging.inTransaction` | SA |
| `shp-messaging` | `StreamEventPublisher` (outbox relay publishes via Spring Cloud Stream), `EventConsumers.idempotent` (schema check + inbox), default binder, retry and DLQ ([13-events §1.1](detailed-design/13-events.md#11-implementation-library-libsjavashp-messaging)) | SA |
| `services/*` (except gateway) | Controllers, business logic, data access, service consumers | D1 (scheduling) · D2 (clinical) · D3 (notification, document, audit, gateway) · SA (ai, ml, Keycloak) |

## 4. Inside a Java service

All Java services use the same package layout (the skeleton is generated by `tools/scaffold/java_service.py`). Devs only add code to the
`api`, `app`, `domain`, `infra`, `messaging` packages. The `config` package belongs to SA.

```mermaid
flowchart LR
  REQ(["HTTP from gateway<br/>or /internal"]) --> F
  subgraph SVC["org.shp.&lt;service&gt;"]
    direction LR
    F["shp-web filter + interceptor<br/>JWT → identity → @RequireShpAuthz<br/>(built in)"]
    API["api/<br/>*Controller: DTO, error codes,<br/>ETag, Idempotency-Key"]
    APP["app/<br/>use case @Transactional"]
    DOM["domain/<br/>model + business rules<br/>(no Spring dependency)"]
    INF["infra/<br/>repository (JDBC/Mongo),<br/>internal REST client, Blob"]
    MSG["messaging/<br/>consumer: inbox.handleOnce"]
    CFG["config/PlatformConfig<br/>outbox · inbox · idempotency<br/>(SA, do not edit)"]
  end
  DB[("service DB<br/>+ outbox · inbox")]
  RELAY["Outbox relay<br/>(built in)"]
  BUS[["bus"]]

  F --> API --> APP --> DOM
  APP --> INF --> DB
  APP -- "outbox.add(event)<br/>same transaction" --> DB
  DB --> RELAY --> BUS
  BUS --> MSG --> APP
  CFG -. provides beans .-> APP
```

Rules:
- **Controller** only does HTTP work: maps DTOs and calls use cases. Every endpoint has `@RequireShpAuthz`.
- **Use case** (`app/`) is the only place that opens a transaction. Data changes and `outbox.add(...)` are in the **same** transaction.
- **domain/** does not import Spring/JDBC/Mongo, so tests are pure JUnit and fast.
- **Tests:**
  - Unit tests for `domain/` and `app/`.
  - Integration tests (Testcontainers, real DB) for `infra/`, API, and consumers.
  - Line coverage ≥ 70% per module (CI blocks).
- Python services (`ai`, `ml`) split submodules in `src/shp_ai`, `src/shp_ml` by feature (e.g. `assistant/`, `kb/`, `summary/`); the rules are the same as Java: routers only do HTTP, transactions and outbox in the use-case layer, integration tests use Testcontainers ([00-conventions §1](../00-conventions.md#1-directory-layout)).

## 5. End-to-end business flow (main vertical slice)

```
Patient searches for a free slot ──► books (idempotent, prevents double-booking)
        │                              │ AppointmentBooked (outbox → message bus)
        │                              ▼
        │                   notification-service schedules reminders (T-24h, T-2h)
        │                              │  ml-service: no-show risk score → extra reminder if high
        ▼                              ▼
Doctor sees patient ──► Encounter ──► uploads results (PDF/image) ──► document-service (Object Storage)
                                                  │ DocumentUploaded
                                                  ▼
                                    ai-service: extracts fields (OCR + LLM, human review)
Doctor asks AI: summarize record / look up protocol (RAG with citations)
Every read/write of sensitive data ──► audit-service (append-only)
```

## 6. Service catalog

| Service | Language | Owns data (FHIR) | Sync / async | Dev |
|---|---|---|---|---|
| `api-gateway` | Java (Spring Cloud Gateway) | — | Routing, JWT authentication, rate limit | SA |
| `clinical-service` | Java | Patient, Practitioner, PractitionerRole, Encounter, Observation, Condition, AllergyIntolerance + account links + care relationships | REST FHIR; listens to appointment events | D2 |
| `scheduling-service` | Java | Schedule, Slot, Appointment | REST FHIR + outbox; listens to `encounter-finished` | D1 |
| `document-service` | Java | DocumentReference + files in Object Storage | REST + `document-uploaded`, `document-released` events | D2 |
| `notification-service` | Java worker | Reminders (`reminder`), delivery attempts, notification preferences | Consume events, retry + DLQ | D1 |
| `audit-service` | Java worker | AuditEvent (append-only) | Consume events | D2 |
| `ai-service` | Python (FastAPI) | RAG knowledge base (OpenSearch) | REST; calls other services with the user's token | SA |
| `ml-service` | Python (LightGBM, MLflow) | Features, predictions, model registry (MLflow) | Consume events, emit `no-show-scored` | SA |

Principle: **each service owns its own data store, chosen by load characteristics**
(see [ADR-0008](adr/0008-polyglot-persistence.md)); no cross-service joins, only references
via FHIR `Reference` (`Patient/123`).

| Service | Data store |
|---|---|
| scheduling | PostgreSQL (ACID, prevents double-booking) + Redis (free slot cache) |
| clinical | MongoDB (FHIR documents, partitioned by patient) |
| notification | MongoDB (reminders: atomic work fetch + `lockedUntil`, TTL) — ADR-0014 |
| document | MongoDB (metadata) + OCI Object Storage (pre-signed URLs, private buckets) — ADR-0023 |
| audit | Append blobs on Azurite + retention-locked Object Storage copy; MongoDB only for inbox/outbox |
| ai | OpenSearch (hybrid retrieval) + MongoDB (conversations, extraction jobs) + Object Storage `kb` |
| ml | MongoDB (feature state, prediction log) + Parquet files (cloud location not decided) + MLflow — ADR-0014 |

Detailed design of each data store, API, event, and authorization: [detailed-design](detailed-design/README.md).

Service boundaries are based on **differences in load and non-functional requirements**, not split by
individual resource: scheduling has write contention (concurrency), document has large file I/O,
AI has latency/token cost and external provider dependencies, notification must tolerate
provider failures. See [ADR-0001](adr/0001-microservice-boundaries.md).

## 7. Infrastructure mapping: OCI ↔ local

One cloud environment replaces UAT and prod: an OCI Ampere A1 VM (4 OCPU / 24 GB, arm64) running one k3d cluster.
Images go `GHCR → Argo CD → k3d` (the node pulls by digest).

| Capability | OCI environment | Local (kind) | Abstraction layer |
|---|---|---|---|
| Compute | k3d on one VM + Argo CD, Argo Rollouts, KEDA, Kyverno | kind, same Helm chart | OCI containers + Helm |
| Edge and TLS | Envoy Gateway + cert-manager (Let's Encrypt; internal CA in cluster) | Envoy Gateway / ingress | Gateway API |
| Relational DB | PostgreSQL StatefulSets (scheduling, Keycloak) | PostgreSQL | Spring JDBC/Flyway (`shp-data-postgres`) |
| Document DB | MongoDB one-member replica set | MongoDB | Spring Data MongoDB (`shp-data-mongo`, `FhirStore` — SHR-10) |
| Search/vector | OpenSearch | OpenSearch | `Retriever` (Python, ai) |
| Audit | Azurite append blobs + locked Object Storage copy | Azurite (no retention lock) | `AuditSink` (`shp-events`) |
| Message bus | RabbitMQ (ADR-0024) | RabbitMQ | Spring Cloud Stream (Java) · AMQP client (Python) |
| Object storage | OCI Object Storage, S3 Compatibility API (ADR-0023) | S3-compatible store (planned) | `BlobStore` port / protocol |
| Cache | Redis | Redis | Spring Data Redis |
| Identity | Keycloak (OIDC), ADR-0017 | Keycloak (OIDC) | OIDC-standard JWT Bearer |
| Secret | OCI Vault + External Secrets Operator (ADR-0025) | env / K8s Secret | environment variables → Spring `Environment` |
| Email | OCI Email Delivery (SMTP) | fake / SMTP | notification channel config |
| Observability | OTel Collector, Loki, Tempo, Prometheus, Alertmanager, Grafana + external probe | Grafana + Tempo + Prometheus + Loki | OpenTelemetry (OTLP) |
| LLM | DeepSeek API → Gemini free tier; Ollama for bge-m3 embeddings — ADR-0013 | Ollama | `ai` router |
| ML | MLflow | MLflow | MLflow model format |

The code migration behind this design (S3 adapters DOC-14 and AI-35, removal of the legacy cloud dependencies SHR-36)
is not finished. See [ADR-0021](adr/0021-single-oci-vm-k3s.md) to [ADR-0026](adr/0026-arm64-supply-chain.md) and
[oci-k3d-runtime.md](../04-devops/oci-k3d-runtime.md).

## 8. Security (summary — details in the [P3 threat model](threat-model.md))

Per-data-flow STRIDE analysis, mitigations and their NFR-SEC traceability: [threat-model.md](threat-model.md).

- OIDC + JWT; roles: `patient`, `practitioner`, `nurse`, `admin`. Claim `fhir_user`
  (`Patient/123`) is used for object-level authorization (patients see only their own data).
- The authorization matrix is automatically tested (see `tests/`).
- Documents are accessible only via pre-signed URLs (upload 10 minutes, download 5 minutes), private buckets.
- TLS in transit (in-cluster internal CA, GOP-23); off-VM backups encrypted with age; secrets mastered in OCI Vault.
- One public VM shared with LearnGuard: the owner accepts the single-host residual risk (threat model §6.1).
- AI: redact PII before sending to external providers, prevent prompt injection, limit
  tools by caller permissions.
