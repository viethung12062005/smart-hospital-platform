# Runbook: ShpRabbitMQDeadLetterQueueNotEmpty

Owner: repository owner. Severity: warning. Last reviewed: 2026-12-17.

## Impact

One or more domain events failed all consumer retries and landed in a RabbitMQ dead-letter queue (`*.dlq`). Downstream projections (timeline, audit query copy, notification dispatch, or AI extraction) may be stale.

## Confirm (read only)

```bash
kubectl -n shp-brokers exec deploy/rabbitmq -- rabbitmqctl list_queues name messages messages_ready consumers | grep dlq
```

## Fix

1. Inspect the failed message headers (`x-death`) via the RabbitMQ management API inside the cluster (`kubectl -n shp-brokers port-forward svc/rabbitmq 15672:15672`).
2. Check the target consumer pod logs in `shp-apps` for the root cause (schema mismatch, transient downstream outage, or poison payload).
3. Fix the consumer or downstream dependency first, then shovel or re-publish the dead-lettered messages back to the main exchange.

## Verify

`rabbitmqctl list_queues` reports `0` messages in the affected `.dlq` queue and the alert resolves within 5 minutes.

## Rollback

No cluster state is mutated unless messages are re-queued; if re-queuing causes repeated failures, pause the shovel and keep messages in the DLQ.
