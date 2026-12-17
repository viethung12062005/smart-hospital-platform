# ADR-0024: RabbitMQ is the message broker in every environment

## Status
**Accepted (2026-12-17)**, decided by the AI agent under delegation from the repository owner. No human Solution Architect
review took place. Task ARC-25. It supersedes [ADR-0019](0019-service-bus-binder-wiring.md). On k3d the broker is one
StatefulSet with a `local-path` volume under `/srv/shp/storage`; `shp-down` stops it after a clean shutdown, and queue
depth, dead-letter depth and consumer count are scraped by Prometheus (built-in plugin) for the alerts in
[oci-observability.md](../../04-devops/oci-observability.md).

## Context
Azure Service Bus leaves with the move to OCI ([ADR-0021](0021-single-oci-vm-k3s.md)). RabbitMQ is already the default binder
of `shp-messaging` and the local broker, so every environment can run the same one. The live Service Bus behaviour of
ADR-0019 was never verified.

## Decision
- **RabbitMQ in the cluster**, topic exchange `shp-events`, routing key = event `type`, one durable queue
  `shp-events.<service>` per consumer with a dead-letter queue. Durable quorum queues with publisher confirms.
- **Retry:** 5 in-process attempts with backoff, then the dead-letter queue; an alert fires when it is not empty.
- **Duplicates:** delivery stays at least once. The broker does not deduplicate; the consumer inbox does, keyed by the
  CloudEvents `id`.
- **Ordering:** one active consumer per queue, and consumers keep skipping events whose `version` is not newer than the one
  processed. The version check is the guarantee; queue order is best effort (a dead-lettered and replayed message arrives
  late). The consistent-hash exchange described in design 13 §1 is not implemented and is not added now.
- The Service Bus binder, its settings and the Azure messaging dependencies are removed (SHR-36) after the RabbitMQ behaviour
  is proven in CI for Java and Python (SHR-35).

## Alternatives considered
| Option | Conclusion |
|---|---|
| OCI Queue or OCI Streaming | Rejected: no maintained Spring Cloud Stream binder in use here, and a second behaviour to test |
| Keep Azure Service Bus from OCI | Rejected: a paid dependency on the provider being left |
| Consistent-hash partitions per `subject` now | Rejected for now: one consumer replica per service on one node does not need it |

## Consequences
- Local and cloud now behave the same, and the untested Service Bus path disappears.
- One broker node: while it is down nothing is delivered. The transactional outbox keeps unpublished events; messages already
  accepted by the broker depend on its volume, which is why the definitions are backed up (ADR-0022) and consumers are
  idempotent.
- A quorum queue with one member has no replica; it protects against restarts, not against loss of the disk.
- Scaling a consumer beyond one active replica needs partitioning first.
