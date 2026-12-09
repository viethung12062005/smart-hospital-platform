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

Use cases inject `org.shp.document.domain.BlobStore` (implementation `infra/AzureBlobStore`, Azure Blob SDK): `put`, `get`,
`stat`, `delete`, `uploadUrl` (create+write, one blob, 10 minutes) and `downloadUrl` (read, one blob, 5 minutes,
attachment). The same code runs on Azurite and on Azure; configuration (`shp.blob.*`) picks the credential and the SAS method:

| Environment | Set | SAS signing |
|---|---|---|
| Local Azurite, or shared-key workaround | `AZURE_STORAGE_CONNECTION_STRING` (+ `SHP_BLOB_CREATE_CONTAINERS=true` for an empty Azurite) | account key |
| Cloud | `AZURE_STORAGE_ACCOUNT_URL` (identity via `DefaultAzureCredential`, needs `Storage Blob Delegator` + data role) | user delegation |

`SHP_BLOB_SAS_MODE` (`AUTO`, `ACCOUNT_KEY`, `USER_DELEGATION`) overrides the automatic choice. A SAS cannot enforce the upload
`Content-Type`; the complete step (DOC-04) verifies type, size and magic bytes after the upload.

### S3-compatible storage

Set `SHP_BLOB_PROVIDER=s3`, `SHP_BLOB_S3_ENDPOINT` and `SHP_BLOB_S3_REGION` to use the S3 adapter.
The AWS default credential chain obtains credentials from the environment or workload identity; inject secrets from the
secret store and never commit them. Provision separate private documents and quarantine buckets using
`SHP_BLOB_DOCUMENTS_CONTAINER` and `SHP_BLOB_QUARANTINE_CONTAINER`. Bucket provisioning and CORS are managed on the
object store: allow the web origin and the PUT and GET methods with the headers required by the chosen SDK settings.
Set `SHP_BLOB_S3_PATH_STYLE` for the endpoint's addressing style and `SHP_BLOB_S3_REQUEST_CHECKSUM` /
`SHP_BLOB_S3_RESPONSE_CHECKSUM` to `WHEN_REQUIRED` or `WHEN_SUPPORTED` to match the provider. OCI CORS, addressing
and checksum compatibility require verification against a real bucket.

The container test `S3BlobStoreContainerTest` runs only with `SHP_TEST_S3_CONTAINER=true` and Docker. It uses
`bitnamilegacy/minio:2025.5.24` (MinIO `2025-05-24T17-08-30Z` repackaged by Bitnami, digest
`sha256:451fe6858cb770cc9d0e77ba811ce287420f781c7c1b806a386f6896471a349c`), because the upstream `minio/minio`
release tags are no longer available. The real OCI bucket check is `not verified`.
