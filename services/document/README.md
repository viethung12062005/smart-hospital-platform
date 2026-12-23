# document

Clinical documents: expiring upload/download links, scan status. Owner: **D2**. Storage: MongoDB (database `document`).

| Command (run at repo root) | Task |
|---|---|
| `mvn -B -pl services/document -am verify` | build + test like CI (needs Docker for Testcontainers) |
| `set -a; . dev/.local/connection.env; set +a; mvn -pl services/document -am spring-boot:run` | run locally with infrastructure from `make -C dev up` |
| `make -C dev deploy SVC=document` | build image and deploy to the kind cluster |

## What devs write, and where
- Package layout (`docs/03-architecture/overview.md` §4): `api/` (controller) → `app/` (use case, transaction) → `domain/` (rules, no Spring)
  → `infra/` (repository, client); `messaging/` (consumer); SA's `config/`.
- Endpoint: `src/main/java/org/shp/document/api/*Controller.java`. **Every endpoint** must have `@RequireShpAuthz(resource, action, context)`
  (the `everyEndpointDeclaresItsAuthorizationRule` test goes red if you forget). Input for authorization: the `ResourceContextResolver` bean.
- Business errors: `throw new ShpException("slot-unavailable")` (codes in `contracts` + 07 §5).
- Event: `outbox.add(CloudEvents.create("document", "shp.<context>.<event>.v1", subject, payload))` **inside the transaction** of the data change;
  contract test: `EventSchemas.validate(...)` empty.
- Consumer: `inbox.handleOnce("document", event, () -> ...)`.
- Idempotency-Key: `idempotency.claim(subject, IdempotencyKeys.require(header), operation, IdempotencyKeys.hashBody(body))`.
- Platform beans are already configured in `config/PlatformConfig.java` — no need to change.

Docs: `docs/03-architecture/detailed-design/` (the service's API, DB, events) and `docs/05-plan/by-person/D2.md` (tasks).

## Blob storage (`BlobStore`)

Use cases inject `org.shp.document.domain.BlobStore` (implementation `infra/S3BlobStore`, AWS SDK v2 S3 client and
presigner): `put`, `get`, `stat`, `delete`, `uploadUrl` (presigned `PUT`, one blob, 10 minutes) and `downloadUrl`
(presigned `GET`, one blob, 5 minutes, attachment). The same code runs against local MinIO and any S3-compatible object
store (such as OCI Object Storage), configured via `shp.blob.*`:

| Variable | Default | Purpose |
|---|---|---|
| `SHP_BLOB_S3_ENDPOINT` | `http://localhost:9000` | S3-compatible endpoint URL |
| `SHP_BLOB_S3_REGION` | `us-east-1` | Signing region |
| `SHP_BLOB_S3_PATH_STYLE` | `true` | Path-style (`true`) vs virtual-hosted-style addressing |
| `SHP_BLOB_S3_REQUEST_CHECKSUM` | `WHEN_REQUIRED` | Request checksum calculation (`WHEN_REQUIRED` or `WHEN_SUPPORTED`) |
| `SHP_BLOB_S3_RESPONSE_CHECKSUM` | `WHEN_REQUIRED` | Response checksum validation (`WHEN_REQUIRED` or `WHEN_SUPPORTED`) |
| `SHP_BLOB_DOCUMENTS_CONTAINER` | `documents` | Private bucket for clean clinical documents |
| `SHP_BLOB_QUARANTINE_CONTAINER` | `quarantine` | Private bucket for uploads awaiting malware scan |
| `SHP_BLOB_KB_CONTAINER` | `kb` | Bucket for knowledge-base files |
| `SHP_BLOB_SAME_ORIGIN_PROXY` | `false` | Serve uploads and downloads through the API instead of presigned URLs |
| `SHP_BLOB_CONTENT_LINK_KEY` | blank | Secret: HMAC key of the same-origin download links, at least 32 bytes, the same on every replica. Blank: `SHP_PAGE_TOKEN_KEY` is used |
| `SHP_BLOB_CONTENT_LINK_EPHEMERAL` | `false` | `true` allows a random per-process key when both keys are blank; single replica only, links stop working on a restart |

Outside the `dev` and `test` profiles the service refuses to start when `SHP_BLOB_CONTENT_LINK_KEY` and
`SHP_PAGE_TOKEN_KEY` are both blank and `SHP_BLOB_CONTENT_LINK_EPHEMERAL` is not `true`, whether or not the same-origin
proxy is on. Starting with a random key logs a warning.

The AWS default credential chain obtains credentials from the environment or workload identity; inject secrets from the
secret store and never commit them. A presigned upload URL cannot enforce the upload `Content-Type`; the complete step
(DOC-04) verifies type, size and magic bytes after the upload.

Bucket provisioning and CORS are managed on the object store: provision separate private documents and quarantine buckets,
and allow the web origin and the `PUT` and `GET` methods with the headers required by the chosen SDK settings. OCI CORS,
addressing and checksum compatibility require verification against a real bucket.

The container test `S3BlobStoreContainerTest` runs only with `SHP_TEST_S3_CONTAINER=true` and Docker. It uses
`bitnamilegacy/minio:2025.5.24` (MinIO `2025-05-24T17-08-30Z` repackaged by Bitnami, digest
`sha256:451fe6858cb770cc9d0e77ba811ce287420f781c7c1b806a386f6896471a349c`), because the upstream `minio/minio`
release tags are no longer available. The real OCI bucket check is `not verified`.
