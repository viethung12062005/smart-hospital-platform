# 10 — API document

Conventions: [07-api-conventions.md](07-api-conventions.md). DB and Blob: [03](03-db-clinical-document.md) §3, [05](05-storage-audit-blob.md) §2.
Permissions: **P** Patient, **D** Doctor, **N** Nurse. Care/own as in [15-authorization.md](15-authorization.md).

## 1. Endpoint summary

| # | Method + path | Purpose | Permission | UC |
|---|---|---|---|---|
| D1 | `POST /api/v1/documents/uploads` | Start an upload, receive a SAS | D (Care), N | UC-05 |
| D2 | `POST /api/v1/documents/uploads/{uploadId}/complete` | Confirm the upload is finished | the upload creator | UC-05 |
| D3 | `GET /fhir/DocumentReference/{id}` | Read metadata | P (own or linked profile with scope `records`/`full`, + released), D (Care/BG), N | UC-05 |
| D4 | `GET /fhir/DocumentReference` | Find documents | P (own + released), D (Care/BG), N | UC-05, UC-06 |
| D5 | `POST /api/v1/documents/{id}/download-url` | Issue a 5-minute download link | as in D3 | UC-05 |
| D6 | `POST /api/v1/documents/{id}/release` | Release to the patient | D (Care) | UC-05 |
| D7 | `PUT /fhir/DocumentReference/{id}` | Mark as entered in error (`entered-in-error`) | D (Care, uploader) | UC-05 |
| D8 | `GET /internal/v1/documents?patient={id}` | List `available` documents for internal timeline / AI summary (optional `releasedOnly=true`) | service `clinical` | UC-06 |
| D9 | `POST /internal/v1/documents/{id}/read-url` | Read link for OCR (60 seconds) | service `ai` | UC-13 |
| D10 | `PUT /api/v1/documents/{id}/upload-content` | Stream upload bytes via same-origin proxy (`SHP_BLOB_SAME_ORIGIN_PROXY=true`) | D (Care), N (the upload creator) | UC-05 |
| D11 | `GET /api/v1/documents/{id}/content` | Stream document bytes via same-origin proxy (`SHP_BLOB_SAME_ORIGIN_PROXY=true`) | as in D3 | UC-05 |

## 2. Upload (two steps, the file goes directly to Blob)

### D1 `POST /api/v1/documents/uploads`
Header: `Idempotency-Key`. Body:
```json
{
  "patientId": "0192f8a4-...",
  "encounterId": "0192f8a4-...",
  "type": "11502-2",
  "title": "Blood test result 20/11/2026",
  "description": "Complete blood count, blood glucose",
  "fileName": "xet-nghiem-mau.pdf",
  "contentType": "application/pdf",
  "size": 482113,
  "sha256": "9f86d081884c7d659a2feaa0c55ad015a3bf4f1b2b0b822cd15d6c15b0f00a08"
}
```
Checks performed up front, **before issuing the SAS**:
| Condition | HTTP / `code` |
|---|---|
| `contentType` is not one of `application/pdf`, `image/jpeg`, `image/png` | 415 `invalid-file-type` (AC-05.1) |
| `size` > 20,971,520 bytes or ≤ 0 | 413 `file-too-large` (AC-05.1) |
| `type` is outside the value set; `fileName` contains path characters | 400 `validation-failed` |
| The caller has no Care with the patient (D) or `encounterId` does not belong to the patient | 403 `no-care-relationship` / 400 |
| `Idempotency-Key` is missing | 428 |
| Replay (same key and body) while the upload session is expired, completed or removed | 409 `invalid-state-transition`; upload again with a new key |
| More than 30 uploads/hour/user | 429 `rate-limited`, `Retry-After: 300` |
| So many parallel uploads of one user that the quota guard stays locked after all retries | 429 `rate-limited`, `Retry-After: 1`; nothing is stored, the same key can be sent again |

201:
```json
{
  "uploadId": "0192f8a4-...",
  "documentId": "0192f8a4-...",
  "upload": {
    "method": "PUT",
    "url": "https://stshpdocs....blob.core.windows.net/documents/patients/.../original.pdf?<user-delegation-sas>",
    "headers": { "Content-Type": "application/pdf" },
    "expiresAt": "2026-11-20T02:25:00Z"
  }
}
```
The SAS grants only `create + write` on exactly one blob, valid for 10 minutes, with a `Content-Type` constraint; writes `upload_sessions` (TTL 15 minutes).
- `upload.headers` contains only `{ "Content-Type": "<contentType>" }` when using S3-compatible storage or the same-origin proxy (`SHP_BLOB_SAME_ORIGIN_PROXY=true`); Azure Blob SAS additionally includes `"x-ms-blob-type": "BlockBlob"`.
- When `SHP_BLOB_SAME_ORIGIN_PROXY=true`, `upload.url` is the relative same-origin proxy path `/api/v1/documents/{id}/upload-content` (see D10).
The Document is created with `docStatus = preliminary`, `processing.state = pending-upload`.

### D2 `POST /api/v1/documents/uploads/{uploadId}/complete`
The server checks that the blob actually exists, that **`size` and SHA-256 match** the declared values, and that the real `contentType` (read from magic bytes) matches.
| Result | |
|---|---|
| 202 | `processing.state = scanning`; returns `{ "documentId", "state": "scanning" }` |
| 403 `forbidden` / `no-care-relationship` | The `Document/upload` rule (15 §3) is checked again for the patient of the session, and only the user who started the upload may complete it |
| 422 `upload-incomplete` | No blob yet, or size/hash/type mismatch (the blob was deleted) |
| 409 | Session already `completed` or expired (`expired`) |

When the scanner returns a result: clean → the scanned bytes are written to a `released/` path that no upload link is signed for,
`blob.path` moves there ([05 §2](05-storage-audit-blob.md)), then `available`, `docStatus = final`, emits `shp.document.document-uploaded.v1`;
infected → move the blob to the `quarantine` container, `quarantined`, emit audit and an alert (does not emit `document-uploaded`).
A scanner error or timeout is retried 3 times (pause `shp.scan.retry-delay`); if it still fails, or the object no longer has the
declared SHA-256, the document stays `scanning`. The handling is `DocumentScanService`; the ClamAV adapter and the consumer
that calls it are task DOC-13 (ADR-0023), so until then no document leaves `scanning`.
The alert is an error log and the counter `shp.document.scan` (`outcome` = `clean`, `infected`, `failed`).
The client polls with `GET /fhir/DocumentReference/{id}` (no `content` is returned until `available`).

### D10 `PUT /api/v1/documents/{id}/upload-content`
Same-origin streaming upload proxy used when `SHP_BLOB_SAME_ORIGIN_PROXY=true` (for example on S3-compatible / OCI Object Storage buckets without browser CORS for presigned PUT).
- Enforces `Document/upload` and creator-only ownership (403 `forbidden` if not the upload creator).
- Checks `Content-Type` against the upload session (415 `invalid-file-type`) and enforces the declared `size` limit (413 `file-too-large`).
- Streams the raw request body directly to `BlobStore`, returns `200` with `Cache-Control: no-store`. Every decision is audited.

## 3. Read and search

### D3 `GET /fhir/DocumentReference/{id}`
Returns metadata, **with no download URL**. `content[0].attachment` has `contentType`, `size`, `hash`, `title`. A Patient only sees it when
`released-to-patient` is set and it is their own document, or that of a linked profile whose scope is `records` or `full`
(`DOC-DL-LINKED`, ADR-0018; audited with `onBehalfOf`), otherwise 404. For a `quarantined`/`pending-upload` document, only the uploader and the Security Admin can see the status.

### D4 `GET /fhir/DocumentReference`
Parameters: `patient` (**required**), `encounter`, `type`, `date` (ge/le), `status`, `_count`, `_page_token`. Patient is forced to
`patient = self` and only released documents.

### D5 `POST /api/v1/documents/{id}/download-url`
Header: `Idempotency-Key` not needed (does not change state). Response:
```json
{ "url": "https://stshpdocs....blob.core.windows.net/documents/...?<sas>", "expiresAt": "2026-11-20T02:20:00Z", "fileName": "xet-nghiem-mau.pdf", "contentType": "application/pdf" }
```
- The SAS is **read-only for exactly one blob, valid for 5 minutes**, with `Content-Disposition: attachment` (BR-08, AC-05.2): after 5 minutes Blob returns 403.
- Only issued when `processing.state = available`; otherwise 409 `document-not-available`.
- **Every issuance** emits `audit-recorded` (`download-url`) — including denials.
- Limit 30 times/minute/user.
- When `SHP_BLOB_SAME_ORIGIN_PROXY=true`, `url` is `/api/v1/documents/{id}/content?exp=...&sig=...` (see D11); clients use it unchanged.

### D11 `GET /api/v1/documents/{id}/content`
Same-origin streaming download proxy used when `SHP_BLOB_SAME_ORIGIN_PROXY=true`.
- Enforces the exact same `Document/download` authorization matrix and audit trail as D5 (unreleased document → 404 for Patient, 403 `break-glass-required` for Doctor without Care, 409 `document-not-available` when `processing.state != available`).
- The link is valid for **5 minutes**, enforced by the server: `exp` (epoch milliseconds) is signed with HMAC-SHA256 (`sig`) together with the document id and the caller's subject. A missing, altered or expired signature, or a link issued to another user, gives 403 `forbidden`; token and permission checks still run on every download. The key is `SHP_BLOB_CONTENT_LINK_KEY` (`shp.blob.content-link-key`), else (when blank) `SHP_PAGE_TOKEN_KEY`; at least 32 bytes, the same on every replica. With neither key the service refuses to start outside the `dev` and `test` profiles, unless `SHP_BLOB_CONTENT_LINK_EPHEMERAL=true` accepts a random per-process key (single replica only, logged as a warning at start).
- Streams blob bytes directly with `Content-Type`, `Content-Disposition: attachment; filename="..."`, and `Cache-Control: no-store`. Every access emits a single `audit-recorded` event.

### D6 `POST /api/v1/documents/{id}/release`
Body `{ "note": "Normal result" }` optional. Sets `released-to-patient` (who, when), emits
`shp.document.document-released.v1` → notification sends "new result available" (UC-07). 409 if already released or not yet `available`.
Cannot be revoked after release (only `entered-in-error`).

## 4. Internal API

| Endpoint | Called by | Note |
|---|---|---|
| D8 `GET /internal/v1/documents?patient={id}&limit=&releasedOnly=` | clinical | returns `available` (non-`entered-in-error`) documents, including unreleased documents for internal clinician timeline and AI summary; optional `releasedOnly=true` restricts to `releasedToPatient=true` |
| D9 `POST /internal/v1/documents/{id}/read-url` | ai | 60-second read SAS for exactly the extraction job's blob; audit actor `system` |

## 5. Error handling and cleanup

| Situation | Behavior |
|---|---|
| Client finishes uploading but does not call `complete` | The blob is cleaned up after `upload_sessions` expires (hourly job deletes orphan blobs + `pending-upload` > 24 hours) |
| Scanner error/timeout | Retry 3 times; still failing → keep `scanning`, operational alert (OBS-03); the document is **not** given a download link |
| Upload with the same `Idempotency-Key` twice | Return the same `documentId` with a freshly signed link while the upload session is open; otherwise 409 `invalid-state-transition` (§2 D1) |
