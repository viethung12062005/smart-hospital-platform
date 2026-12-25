# audit

Receive and query audits, immutable hash chain. Owner: **D2**. Storage: MongoDB (database `audit`).

| Command (run at repo root) | Task |
|---|---|
| `mvn -B -pl services/audit -am verify` | build + test like CI (needs Docker for Testcontainers) |
| `set -a; . dev/.local/connection.env; set +a; mvn -pl services/audit -am spring-boot:run` | run locally with infrastructure from `make -C dev up` |
| `make -C dev deploy SVC=audit` | build image and deploy to the kind cluster |

## What devs write, and where
- Package layout (`docs/03-architecture/overview.md` §4): `api/` (controller) → `app/` (use case, transaction) → `domain/` (rules, no Spring)
  → `infra/` (repository, client); `messaging/` (consumer); SA's `config/`.
- Endpoint: `src/main/java/org/shp/audit/api/*Controller.java`. **Every endpoint** must have `@RequireShpAuthz(resource, action, context)`
  (the `everyEndpointDeclaresItsAuthorizationRule` test goes red if you forget). Input for authorization: the `ResourceContextResolver` bean.
- Business errors: `throw new ShpException("slot-unavailable")` (codes in `contracts` + 07 §5).
- Event: `outbox.add(CloudEvents.create("audit", "shp.<context>.<event>.v1", subject, payload))` **inside the transaction** of the data change;
  contract test: `EventSchemas.validate(...)` empty.
- Consumer: `inbox.handleOnce("audit", event, () -> ...)`.
- Idempotency-Key: `idempotency.claim(subject, IdempotencyKeys.require(header), operation, IdempotencyKeys.hashBody(body))`.
- Platform beans are already configured in `config/PlatformConfig.java` — no need to change.

Docs: `docs/03-architecture/detailed-design/` (the service's API, DB, events) and `docs/05-plan/by-person/D2.md` (tasks).

## Blob WORM audit log (AUD-02)
`WormAuditLog` appends one NDJSON append blob per batch to the `audit` container and chains batches with `prevHash` / `batchHash`
(`docs/03-architecture/detailed-design/05-storage-audit-blob.md` §1.2). Settings (`shp.audit-blob.*`): `AZURE_STORAGE_CONNECTION_STRING`
(local Azurite) **or** `SHP_AUDIT_BLOB_ACCOUNT_URL` (cloud, managed identity, no secret); `SHP_AUDIT_BLOB_CONTAINER` (default `audit`);
`SHP_AUDIT_BLOB_INSTANCE` (chain key, default `$HOSTNAME`). Azurite has no immutability policy, so locally the container is a plain
container; the lock is created by IAC-12 in the cloud.

## Consuming `audit.recorded` (AUD-01)
`auditEvents` (binding `auditEvents-in-0`, queue `shp-events.audit`) validates each `shp.audit.recorded.v1` event, deduplicates by
`eventId` through the inbox and spools the record in the same transaction (collection `audit_spool`); a 1-second timer writes a
batch to `WormAuditLog` when `shp.audit-batch.max-records` (5000) records wait or the oldest is `max-age` (60 s) old. Without blob
settings the service starts, warns once and keeps the records in the spool. Design: `05-storage-audit-blob.md` §1.2.

The binding consumes in batches (`AuditBatchConsumer`, up to 100 deliveries or until 50 ms pass without a new one, `prefetch: 200`):
one transaction writes the inbox markers, `audit_spool` records (keeping real `receivedAt` for the 60 s age limit and a separate
monotonic `seq` seeded from the spool on restart for write order; legacy rows without `seq` flush first), break-glass reviews/DPO
alert outbox rows and `patient_access_log_pending` rows. After the commit, `patient_access_log` is projected only from committed
pending rows, and messages are acknowledged only after the commit so a crash redelivers them and the inbox drops duplicates. A
message that fails envelope, schema or `eventId` checks is dead-lettered alone (`basic.nack` with `requeue=false`, so the dead
letter carries `x-death` but no exception headers; unvalidated event ids are logged as `<invalid>`). A connection-wide MongoDB
failure is retried inside the process with pauses growing from 1 s to 10 s, so a MongoDB restart uses one delivery. Only when
it lasts past the 2-minute batch cap (the last attempt adds up to eight
transaction tries, each bounded by the driver's server selection timeout, 30 s by default; still well below RabbitMQ's 30-minute
ack timeout) are the unprocessed deliveries requeued (`basic.nack` with `requeue=true`). Up to RabbitMQ 4.2 a quorum
queue counts each requeue, so there the default `x-delivery-limit` (20, not overridden by `messaging.properties`) still
dead-letters them in an outage of about 40 minutes or more. Shutdown ends the pause at once and leaves the deliveries unacknowledged. The binding has
`max-attempts: 1`, so the framework does not repeat a batch. Any other batch failure writes events one by one with up to
`SHP_MESSAGING_IN_PROCESS_ATTEMPTS` attempts inside the same batch cap: only failing events are dead-lettered and remaining
deliveries are requeued if the cap is reached.

Only the consumer dead-letters. The binding sets `republish-to-dlq: false`, because the default republishes a whole batch to
`shp-events.audit.dlq` when the listener throws, for example when the channel or the broker connection drops before the ack.
When a batch fails in a way not listed above (a failing ack, an unexpected error), the consumer waits 1 s and requeues the
deliveries still unacknowledged, one by one (a `basic.nack` for a tag that is already settled closes the channel): with manual acks the listener container would leave it on an open channel until the ack timeout, or reject
it without requeue for exception types it treats as fatal. If the channel is gone, the broker redelivers by itself.
During shutdown nothing is sent: the deliveries stay unacknowledged and the broker redelivers them when the channel closes. These
redeliveries count against the delivery limit too, so a failure that repeats on every delivery can still dead-letter the batch.
`auditEvent` runs one message through the same code and is not bound (tests).

Throughput benchmark (needs Docker, not part of the build), from the repository root:
`mvn -B -pl services/audit -am test -Dtest=AuditThroughputBench -Daudit.bench=true -Dsurefire.failIfNoSpecifiedTests=false`

## Patient access log (A7 / A8)
The intake transaction also puts each entry to project in `patient_access_log_pending`; after the commit the entry is written to
`patient_access_log` and removed from the pending collection. `PatientAccessLogRepairJob` retries what is left every 5 s on its own
thread, so the pending collection is empty in normal operation. From the 11th failed attempt of an entry each failure is logged at
ERROR with the event id. Both collections have a 365-day TTL index on `occurredAt`. Design: `05-storage-audit-blob.md` §1.3.

## Hash chain integrity check (AUD-06)
The service verifies every chain 1 minute after start and then every 24 hours (`shp.audit-integrity.interval`,
`SHP_AUDIT_INTEGRITY_INTERVAL`); DPO and Admin read the latest result with `GET /api/v1/audit/integrity`. The same walk runs
on demand and read-only from the built jar, with the storage settings above:

```bash
java -Dloader.main=org.shp.audit.AuditVerifyTool -cp services/audit/target/app.jar \
  org.springframework.boot.loader.launch.PropertiesLauncher
```

Exit code 0 intact, 1 broken (one `BREAK <type> blob=<path>` line each), 2 could not run. The command keeps no anchors or
witnesses, so only the service notices that the newest verified batches were removed. Rules: `05-storage-audit-blob.md` §1.2.
