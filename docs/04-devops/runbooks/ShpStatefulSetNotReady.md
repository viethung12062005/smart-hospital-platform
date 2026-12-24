# Runbook: ShpStatefulSetNotReady

Owner: repository owner. Severity: warning. Last reviewed: 2026-12-24. Not yet exercised on a running cluster.

## Impact

A StatefulSet has fewer ready replicas than desired for 5 minutes. Example: RabbitMQ (`rabbitmq` in namespace `data`, one replica)
stays down. This alert keeps firing while the pod restarts slowly. [ShpPodCrashLooping](ShpPodCrashLooping.md) can
resolve in that case, because the restart count stays low.

## Confirm (read only)

```bash
kubectl -n <namespace> get statefulset <name> -o jsonpath='{.spec.replicas} {.status.readyReplicas} {.status.currentRevision} {.status.updateRevision}{"\n"}'
kubectl -n <namespace> get pods -l app.kubernetes.io/name=<name> -o wide
kubectl -n <namespace> describe pod <name>-0
kubectl -n <namespace> get events --field-selector involvedObject.name=<name>-0 --sort-by=.lastTimestamp
kubectl -n <namespace> logs <name>-0 --all-containers --previous --tail=200
```

Save the output of `logs --previous` to a file before any change. A deleted pod takes its previous logs with it.

Read the result in this order:

1. Pod state. `Waiting` with `CrashLoopBackOff`, `Init:` or `Pending` each point to a different cause.
2. Events. A failing `postStart` hook or a failing probe names the cause in the event message.
3. `currentRevision` against `updateRevision`. If they differ, the update has not finished. Go to
   [StatefulSet stuck during an update](#statefulset-stuck-during-an-update).
4. If the revisions are equal and the pod does not start, the cause is in the pod or in its dependencies. Fix the
   cause from the logs. Do not delete the pod first.

## Fix

| Finding | Action |
|---|---|
| The pod never became Ready after an update | [StatefulSet stuck during an update](#statefulset-stuck-during-an-update) |
| Missing Secret or setting | Restore it in the secret store or the values |
| A dependency is down | Restore the dependency first |
| OOMKilled | Follow [ShpContainerOOMKilled](ShpContainerOOMKilled.md) |
| The broker is down | [RabbitMQ is down](#rabbitmq-is-down) |

## StatefulSet stuck during an update

Cause seen on 2026-12-24: a `postStart` hook failed while the node was still booting. The kubelet stopped the container
again and again. The StatefulSet uses `OrderedReady`, so the controller does not replace a pod that never became Ready.
The corrected manifest was synced, but the old pod stayed. Deleting that pod made the controller create it from the
new revision, on the same volume. It was Ready in about 22 seconds.

Steps, in this order:

1. Fix the manifest in Git (`shp-gitops`). Do not patch the live object with `kubectl`.
2. Let Argo CD sync. Check that the new revision is observed:

   ```bash
   kubectl -n <namespace> get statefulset <name> -o jsonpath='{.status.observedGeneration} {.metadata.generation} {.status.updateRevision}{"\n"}'
   ```

   `observedGeneration` must equal `generation`. `updateRevision` must change to the new revision.
3. Save the previous logs and the events (see Confirm).
4. Delete only the one stuck pod:

   ```bash
   kubectl -n <namespace> delete pod <name>-0
   ```

5. Watch it become Ready. Check that the StatefulSet's `currentRevision` equals `updateRevision`.

Never delete the PersistentVolumeClaim. The messages are on that volume.

Do not automate step 4. A wrong manifest fails again, and the evidence is lost with the pod. A person checks the logs first.

## RabbitMQ is down

Effect on the services. The Java services write an event to their outbox in the same transaction as the data change.
`OutboxRelay` (PostgreSQL) and `MongoOutboxRelay` publish it later. When the bus fails:

- the relay records the attempts and the last error, without the payload;
- it stops the batch, so the order is kept;
- it retries with a backoff that grows up to 30 seconds.

Events in these outboxes are kept until the broker accepts them. Keycloak has no outbox: an audit event is lost after its
retries fail (see [keycloak.md](../keycloak.md)). The Python services are not covered by this statement.

Consumers reconnect without a restart. In the outage of 2026-12-24 the Prometheus metric for consumers was back at the
earlier value about 30 seconds after the broker was Ready. Check it each time.

Checks after recovery (read only):

```bash
kubectl -n data exec rabbitmq-0 -- rabbitmqctl list_queues name messages consumers
```

- `consumers` is above 0 for the queues that the services use.
- Dead-letter depth: follow [ShpRabbitMQDeadLetterQueueNotEmpty](ShpRabbitMQDeadLetterQueueNotEmpty.md).
- Outbox draining: count the events that are not published. PostgreSQL: `published_at IS NULL` in table `outbox`.
  MongoDB: the outbox documents without `publishedAt`. The count must fall to 0.

Never purge a queue or replay dead letters as part of this runbook. Those actions need their own decision.

## Verify

The pod is Ready, the StatefulSet shows `readyReplicas` equal to `replicas`, and the alert resolves. For RabbitMQ, the
queue checks above pass.

## Who to tell

The repository owner. For data loss or a dead-letter backlog, tell the owner before any replay.
