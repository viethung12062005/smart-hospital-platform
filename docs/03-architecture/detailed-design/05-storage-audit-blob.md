# 05 — Audit and Blob storage

## 1. Audit records

Every service emits the `shp.audit.recorded.v1` event (via outbox) for **every** read/write of patient data, every issuance of
a document link, every AI query on patient data, and **every denial (403)**. The audit service is the only consumer.

### 1.1 Record schema (contains no clinical content)

| Field | Type | Example / note |
|---|---|---|
| `eventId` | uuid | = CloudEvents id (used for deduplication) |
| `occurredAt` | datetime UTC | |
| `service` | string | `clinical` |
| `action` | enum | `read` · `search` · `create` · `update` · `delete` · `reschedule` · `download-url` · `ai-query` · `ai-summary` · `audit-query` · `break-glass-start` · `export` · `login` |
| `outcome` | enum | `success` · `denied` · `error` |
| `actor.subject` | string | OIDC subject |
| `actor.role` | enum | `patient` · `doctor` · `nurse` · `admin` · `dpo` · `system` |
| `actor.fhirUser` | string | `Practitioner/0192...` |
| `onBehalfOf` | string \| null | `Patient/0192...` of the managed person when an account acts through `profile_links` (with `relationship`); null if there is no delegation |
| `relationship` | enum \| null | `guardian` · `proxy`; only together with `onBehalfOf` |
| `patientId` | uuid \| null | the patient being accessed (null if not patient-related) |
| `resource` | string | `Encounter/0192...` or `Patient?name=...` (for search, record only the parameter name, **not the value**) |
| `purposeOfUse` | enum | `TREAT` (treatment) · `ETREAT` (emergency, break-glass) · `HOPERAT` (operations) · `PATRQT` (patient self-view) |
| `reason` | string \| null | break-glass reason (up to 500 characters, C20) or denial reason (`no-care-relationship`) |
| `traceId` | string | W3C trace id, linked to the trace in observability |
| `client.ip` | string | IP with the last octet masked |
| `client.userAgent` | string | shortened |

Can be exported to FHIR `AuditEvent` when exchange is needed (1-1 mapping of the fields above).

### 1.2 Immutable original (Blob WORM)

- Storage account `stshpaudit<suffix>`, container `audit`, **time-based immutability policy** (prod: locked, 10 years per
  assumption BR-11; non-prod: unlocked, 1 day so the environment can be destroyed).
- The audit service batches records every **60 seconds or 5,000 records**, writing an **append blob** in NDJSON:
  `audit/v1/yyyy/MM/dd/HH/<instance>-<sequence>.ndjson`.
- **Hash chain** against silent modification/deletion: the first line of each file is the header
  `{"type":"batch-header","prevBatch":"<path>","prevHash":"<sha256>","count":N}`; the batch hash is
  `SHA-256(prevHash + content of the lines)`, stored in blob metadata `batchHash` and used as `prevHash` for the next batch
  (per instance). The `audit-verify` tool (AUD-06, below) walks the whole chain and reports breaks.
- **Exact hash definition** (implemented by AUD-02): `prevHash` is the lowercase hex of the previous batch; the input of
  `SHA-256` is the UTF-8 bytes of `prevHash` followed by every record line (header excluded) each ended by `\n`. The first batch
  of an instance has `prevBatch: null` and `prevHash` = 64 zeros. `prevBatch` is the blob name inside the container
  (`v1/yyyy/MM/dd/HH/<instance>-<sequence>.ndjson`, without the container name). The blob is created with the `batchHash`
  metadata already set (metadata cannot change once the policy applies) and then filled with append blocks of at most 4 MiB.
  The container policy must allow protected append writes (`allowProtectedAppendWrites`, owned by IAC-12) so the blob can be
  filled after creation. A failure between create and the last block leaves an incomplete blob whose hash does not match; it stays
  (it cannot be deleted under the lock) and AUD-06 reports it as a break. The chain head does not advance and the failed
  sequence number is not reused: the retry writes a new blob that chains to the last complete batch.
- **Consumer (AUD-01).** The audit service binds the queue `shp-events.audit` (routing key `shp.audit.recorded.v1`). Each event is
  validated against `contracts/events/audit/recorded.v1.json` (an invalid one is rejected and dead-lettered after the delivery
  limit, and the message names only the failing field, never a value) and its `data.eventId` must equal the CloudEvents `id`.
  In **one MongoDB transaction** the inbox marker (`audit|<eventId>`) and the record are stored in the spool collection
  `audit_spool` (`_id` = `eventId`, so one event can never be spooled twice, even after the 14-day inbox marker expires). Only
  then is the message acknowledged: a failure before that rolls everything back and the bus redelivers. A timer (every 1 s)
  writes a batch through `WormAuditLog.append` when 5,000 records wait or the oldest has waited 60 s
  (`shp.audit-batch.max-records`, `max-age`, `poll-interval`). The records of a batch are first written to a flush plan
  (`audit_flush_plan`, with the chain head the batch is appended to) and removed from the spool only after the blob is written, so a storage
  outage keeps every record and a crash after the blob write is recognised on restart (the chain head, i.e. the highest blob whose
  content verifies against its `batchHash`, equals the hash of the planned batch) and does not write the batch again. On restart an
  incomplete blob is skipped and never used as the head, so a crash in the middle of the block write leaves the plan in place and the
  records are written again in the next batch. Each record line is the `data` of the event as received, compact JSON. A spooled record
  belongs to the instance that received it (`shp.audit-blob.instance`); the instance id must therefore be stable across
  restarts (a StatefulSet pod name), otherwise the records of a replaced pod wait until an instance with that id runs again.
- **Integrity check (AUD-06).** The service checks every chain 1 minute after start and then 24 hours after the previous check ends
  (`shp.audit-integrity.initial-delay`, `interval`), on its own thread so the batch writer is not delayed, and keeps the latest
  result in `audit_integrity_result` (served by A4). Batches are read one at a time. Breaks reported with the blob path:
  `content-mismatch` (incomplete, or the lines do not match `batchHash`), `missing-batch` (a `prevBatch`, an anchor or a witness that
  is gone), `link-mismatch` (`prevHash` differs from the predecessor's `batchHash`, or `prevBatch` is not an earlier batch of the
  same instance), `fork` (two complete batches with the same predecessor), `anchor-mismatch` (an anchor or a witness now has another
  hash) and `unrecognized-blob`. A gap in sequence numbers alone is not a break. The newest blob of an instance that is still
  incomplete and younger than 5 minutes (`write-grace`) is counted as pending.
- Nothing points at the newest batch, so the service keeps a state per instance. Its **anchor** (`audit_integrity_anchor`) is the
  newest batch verified by an unbroken path of complete, matching links from the previous anchor, or from the first batch
  (`prevBatch: null`) while there is none. A check that finds `fork`, `link-mismatch`, `missing-batch` or `anchor-mismatch` in an
  instance neither moves nor creates its anchor; `content-mismatch` alone does not stop it (the blob of a failed write stays for
  good), but the path never runs through such a blob. The state also keeps **witnesses** (`audit_integrity_witness`, one document
  per blob and hash, `_id` = `instance`, `blob`, `batchHash`): every other judged blob that, in some check, no complete batch
  pointed at with a matching `prevHash` (for example both ends of a fork); a link in an incomplete or altered batch does not
  count. A witness is kept when a later batch points at it, because that batch may itself become unreadable. The anchor and the witnesses are reported as `missing-batch` when they disappear
  and `anchor-mismatch` when their hash changes, and stay reported; so removing batches that an earlier check saw is detected,
  also after a break. Removal of batches written after the last check cannot be seen; the immutability policy is the control for
  that.
- Replicas check independently. The result document carries a `version`, and a check publishes (result, anchors and removal of the
  witness that has become the anchor, in one transaction) only against the version it read before walking. New witnesses are only
  added, before that transaction. An overtaken check overwrites nothing: it keeps every batch it remembered as a witness and walks
  again (at most 5 walks), and its result also carries the breaks of the overtaken walks. If all walks are overtaken it logs them
  and fails, leaving the published result.
- The published result stays within the MongoDB document limit: at most 100 breaks, each text cut to 1,024 characters. The three
  collections are created by the service on first publication and need no index besides `_id`.
- **Retention.** Anchors and witnesses have no TTL and nothing deletes them when the retention of the blobs ends; a witness is
  removed only when it has become the anchor. A blob removed after its retention is therefore
  reported as `missing-batch` like any other removal. Telling expiry apart from tampering needs its own approved procedure, which
  AUD-06 does not provide.
- The `audit-verify` command (`org.shp.audit.AuditVerifyTool`) runs the same walk read-only against the container, without
  MongoDB and therefore without anchors or witnesses. Exit code 0 intact, 1 broken, 2 could not run.
- Only the audit service has `Storage Blob Data Contributor` on the container; nobody has delete permission during the lock period (including the Owner).

### 1.3 Query table (Log Analytics)

Custom table `SHPAudit_CL`, written through the Logs Ingestion API (Data Collection Rule). Target latency ≤ 1 minute (NFR-SEC5).
Local: Loki with the same labels.

| Column | Type |
|---|---|
| `TimeGenerated` | datetime |
| `EventId`, `Service`, `Action`, `Outcome`, `ActorSubject`, `ActorRole`, `ActorFhirUser`, `OnBehalfOf`, `Relationship`, `PatientId`, `Resource`, `PurposeOfUse`, `Reason`, `TraceId`, `ClientIp`, `ClientUserAgent` | string |

The table holds every field of the record (§1.1), so A1 can return all of them. Rows shipped before `OnBehalfOf`,
`Relationship` and `ClientUserAgent` were added have no value there; the WORM original keeps them. The cloud Data Collection
Rule must declare these columns, otherwise the Logs Ingestion API drops them.

Retention: 90 days interactive + 2 years archive; the long-term original is in Blob WORM.

#### Patient access log (`view-my-access-log`, A7 / A8)

Patients view who accessed their record over the last **12 months** (AC-AL.1, Personal Data Protection Law No. 91/2025/QH15).
- Store: MongoDB collection `patient_access_log` in the `audit` service, populated by the AUD-01 consumer right after its transaction commits, so a projection error can never abort audit intake (`_id = eventId` for idempotency on redelivery), 365-day TTL index on `occurredAt`, compound index `{patientId: 1, occurredAt: -1, _id: -1}`. The intake transaction also stores each entry to project in `patient_access_log_pending` (`_id = eventId`, entry fields plus `dueAt` and `attempts`, index `{dueAt: 1}`, 365-day TTL index on `occurredAt`); a successful projection removes it. A repair job on its own thread retries what is left (every 5 s, at most 200 due entries per pass, first retry after 10 s, then a doubling delay up to 5 minutes, logged at ERROR from the 11th failed attempt of an entry), independent of the spool and the WORM flush. Records spooled before this collection existed are covered by the backfill only. A one-time backfill (`SHP_PATIENT_ACCESS_LOG_BACKFILL_ENABLED`, off by default) adds historical entries from `audit_spool` and the WORM blobs of the last 365 days. One replica at a time works (lease), it checkpoints per UTC day in `patient_access_log_backfill_state`, and a completed run id is never repeated; a new `SHP_PATIENT_ACCESS_LOG_BACKFILL_RUN_ID` repeats it. Enable it in a rollout after every replica runs the version with the projection.
- Filter is always forced to `patientId == <caller's fhirUser id>` (own patient only, no guardian) and `occurredAt >= now - 365d`; query parameters cannot override `patientId`.
- Returned fields: `occurredAt`, `actorRole`, `actorName` (resolved clinical staff display name, never raw subject), `department`, `action`, `purposeOfUse` (`TREAT` / `ETREAT`), `emergencyAccess` (boolean), `dpoReviewStatus` (`"pending"` | `"reviewed"` for emergency rows, `null` otherwise).
- **Never returned**: `client.ip`, `client.userAgent`, clinical content, break-glass `reason`, or other patients' records.

Sample queries for the DPO (UC-09):

```kusto
// Who viewed patient X's record in the past 30 days?
SHPAudit_CL
| where TimeGenerated > ago(30d) and PatientId == "0192f8a4-..."
| summarize Views = count(), LastSeen = max(TimeGenerated) by ActorFhirUser, ActorRole, Action, PurposeOfUse
| order by LastSeen desc

// All break-glass events in the week
SHPAudit_CL | where TimeGenerated > ago(7d) and Action == "break-glass-start"

// Permission probe: actors denied many times within 1 hour
SHPAudit_CL | where Outcome == "denied" | summarize n = count() by ActorSubject, bin(TimeGenerated, 1h) | where n > 20
```

## 2. Blob for clinical documents

| Storage account | Container | Path | Note |
|---|---|---|---|
| `stshpdocs<suffix>` | `documents` | `patients/{patientId}/{documentId}/v{version}/original.{pdf\|jpg\|png}` | Shared key disabled, managed identity only (Entra); private endpoint; versioning + soft delete 14 days |
| | `quarantine` | as above | Files with malware are moved here; only the security admin can read them |
| | `kb` | `kb/{kbDocumentId}/v{version}/{filename}` | Original documents of the RAG knowledge base (ai service) |
| | `data-exports` | `data-exports/{patientId}/{requestId}/package.zip.enc` | Encrypted personal data export packages (`process-data-request`, AC-DR.1); AES-256 encrypted with a one-time password sent via email; lifecycle auto-delete after 24 hours (needs SA agreement on storage account/container provisioning) |
| `stshpaudit<suffix>` | `audit` | see §1.2 | WORM |

- **Upload**: the client receives a **user delegation SAS** with only `create/write` permission for exactly one blob, valid for 10 minutes; the
  signature scopes the blob, the permission and the expiry, and a write SAS cannot restrict `Content-Type`. The client uploads directly to Blob (not
  through the API, so it does not consume service bandwidth). Content-type, size and magic-byte validation of the uploaded object is deferred to DOC-04.
- **Released files are a separate copy** (decided 2026-12-17 by the AI agent under delegation; no human Solution Architect review).
  A write SAS cannot be revoked one link at a time and stays valid after the scan verdict, so the uploaded object is never released.
  On a clean verdict `document` writes the bytes it scanned (size and SHA-256 as verified at D2) to
  `patients/{patientId}/{documentId}/v{version}/released/original.{ext}`, sets `blob.path` to it, keeps the upload path in
  `blob.uploadPath` and deletes the uploaded object. No write SAS is ever issued for a `released/` path, including on a D1 replay;
  download and read links must use `blob.path`. The link can still recreate the uploaded object until it expires; nothing reads
  it, it is deleted if the verdict is delivered again, and otherwise it is removed only by the orphan cleanup of
  [10 §5](10-api-document.md), which is not built yet.
  - This works the same on Azure, Azurite and the S3-compatible adapter (ADR-0023) with the existing `BlobStore` port.
  - Rejected: pinning a version id or ETag at scan time (every reader would have to honour the pin, and version behaviour on the
    real bucket is not verified yet, ADR-0023); shortening the upload link (only narrows the window).
  - Limit: the copy is immutable because no client can get write access to it, not because of a storage retention lock.
- **Download**: a user delegation SAS with only `read` permission for exactly one blob, **valid for 5 minutes** (BR-08), with
  `Content-Disposition: attachment`; every issuance writes an audit `download-url` record.
- **Malware scan**: Microsoft Defender for Storage (cloud) / ClamAV (local) scans when the blob is created; results are pushed back to the document
  service through Event Grid → queue (local: simulated webhook).
- **Lifecycle**: `documents` moves to Cool after 30 days and Cold after 180 days; prod uses GZRS, non-prod uses ZRS.
