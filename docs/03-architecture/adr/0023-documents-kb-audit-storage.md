# ADR-0023: Documents and the AI knowledge base on OCI Object Storage through an S3-compatible adapter; audit copy under a retention lock

## Status
**Accepted (2026-12-17)**, decided by the AI agent under delegation from the repository owner. No human Solution Architect
review took place. Task ARC-24. The owner accepted the S3-compatible adapter for documents and the knowledge base on
2026-12-08. **Audit path decided:** keep the current writer (append blobs on Azurite with a persistent volume) plus the locked
bucket copy; writing directly to the locked bucket stays an option for a later task. Depends on
[ADR-0021](0021-single-oci-vm-k3s.md). It replaces the Azure Blob rows of [ADR-0008](0008-polyglot-persistence.md).
The Azurite volume lives under `/srv/shp/storage` on the k3d host ([ADR-0021](0021-single-oci-vm-k3s.md)).

## Context
- `document` reaches storage through the `BlobStore` port and `ai` through its `BlobStore` protocol; both have one real
  implementation on the Azure Blob SDK (also used against Azurite locally). `audit` writes **append blobs** through the same SDK.
- OCI Object Storage offers an S3 Compatibility API. It has no Azure Blob API, so the current code cannot reach it.
- Azurite is an emulator; running it as the production store of patient documents (even synthetic) is not production-like.
- NFR-SEC5 requires immutable audit records.

## Decision

### Documents and knowledge base
- Add an **S3-compatible implementation** of both ports (task DOC-14 for `document`, AI-35 for `ai`), selected by
  configuration. Use cases and APIs do not change.
- Expiring links become **presigned URLs** with the same limits as today: upload of exactly one object for 10 minutes,
  download for 5 minutes as an attachment (BR-08); every issued download link is audited.
- Separate buckets for `documents`, `quarantine` and `kb`, all private. The credential is an OCI Customer Secret Key of a
  user limited to those buckets, kept in OCI Vault ([ADR-0025](0025-secrets-and-keys-oci-vault.md)).
- Tests run the adapter against an S3-compatible container; local `kind` moves to the same kind of store.
- Once both adapters are verified, the Azure implementations for documents and the knowledge base are removed (SHR-36).

### Audit
- Unchanged writer for now: `audit` keeps its append blobs and hash chain on **Azurite with a persistent volume**, and a job
  copies each sealed batch to an Object Storage bucket with a **locked retention rule** within 15 minutes (GOP-19).
  The bucket copy is the immutable original; overwrite and delete must be rejected, and the chain must verify from it.
- Later option (not decided now): write audit batches to the locked bucket directly through the same adapter (each batch is
  already planned in full before it is written, so one object per batch is enough). That would remove Azurite from the cloud
  environment and needs its own task.

### Malware scanning
Defender for Storage has no equivalent here. Scanning with ClamAV is feature work (GOP-22, DOC-13, US-036); until it is done
the environment accepts synthetic files only.

## To verify on a real bucket (not verified yet)
Presigned PUT and GET behaviour and expiry; CORS for direct upload from the web origin; endpoint and addressing style; SDK
default checksum headers against the compatibility API; retention rules (including how they combine with versioning);
encryption at rest; the free storage allowance (the plan assumed 20 GB).

## Alternatives considered
| Option | Conclusion |
|---|---|
| Azurite with a volume for documents and the knowledge base | Rejected by the user: an emulator on one disk is not a production path |
| MinIO in the cluster | Rejected: still on the same disk and VM, and one more stateful service to run |
| OCI native SDK and pre-authenticated requests | Rejected: ties the code to one provider; the S3 API keeps it portable (NFR-I3) |

## Consequences
- Documents and knowledge base sources survive the loss of the VM.
- The web app's Content Security Policy must allow the Object Storage origin for uploads and downloads, and the services need
  egress to it.
- A write link cannot enforce content type and size, as before: the complete step (DOC-04) still verifies them.
- Two storage code paths exist while the audit decision is open.
