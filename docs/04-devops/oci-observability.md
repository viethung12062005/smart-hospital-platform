# OCI observability design

Design for the observability of the single k3d environment ([ADR-0021](../03-architecture/adr/0021-single-oci-vm-k3s.md),
[oci-k3d-runtime.md](oci-k3d-runtime.md)). Accepted by the AI agent under delegation from the repository owner (2026-12-17); no
human Solution Architect review took place. Nothing here is built yet. Last reviewed: 2026-12-17.

## 1. Scope and rules

Complete telemetry means all six: metrics, logs, traces, dashboards, SLO alerts with runbooks and email, and one check from
outside the VM. Rules: no PII or secret in any signal (NFR-O4, OBS-04); everything in-cluster is reached over TLS (GOP-23);
retention is short (3 days) because the disk is small; the signals that must outlive the VM (alerts, the external probe) do
not depend on the VM's disk.

```mermaid
flowchart LR
  svc[Services, OTel SDK] -->|OTLP traces, metrics, logs| otel[OTel Collector]
  pods[Pod log files] --> otel
  exp[Exporters, kube-state-metrics, node-exporter] --> prom
  otel -->|remote write| prom[Prometheus]
  otel --> loki[Loki]
  otel --> tempo[Tempo]
  prom --> am[Alertmanager]
  prom & loki & tempo --> graf[Grafana]
  am -->|SMTP| mail[OCI Email Delivery] --> owner[Owner mailbox]
  gh[GitHub Actions probe] -->|HTTPS| edge[Public gateway]
  gh -->|failed run: notification email| owner
```

## 2. Metrics

- **Prometheus**, 3-day retention, 2 GB size limit, on a `local-path` volume. Scrape interval 30 s.
- Sources: every service's `/actuator/prometheus` or OTLP metrics; kube-state-metrics; node-exporter (host through the node
  container: CPU, memory, **disk of `/srv/shp`**, network); kubelet and cAdvisor; Envoy Gateway; cert-manager; Argo CD; Argo
  Rollouts; KEDA; Kyverno; RabbitMQ (built-in Prometheus plugin: queue depth, DLQ depth, consumers); exporters for the two
  PostgreSQL instances, MongoDB, Redis and OpenSearch; backup jobs write `backup_last_success_timestamp_seconds` and the size to a `.prom` file in `/srv/shp/backup`, read by node-exporter's textfile collector.
- Docker and the k3d node are visible through node-exporter and cAdvisor; the Docker daemon metrics endpoint stays off.

## 3. Logs

- One-line JSON logs with `timestamp`, `level`, `service`, `logger`, `message`, `traceId`, and `spanId`. The
  `trace_id` alias keeps the existing Grafana Loki derived-field link working. The collector's `filelog` receiver reads `/var/log/pods` and ships to **Loki** (single
  binary, filesystem store, 3-day retention, compactor on). Labels: namespace, app, pod, level only; everything else stays in
  the line to keep cardinality low.
- PII-redacting enricher in every service (OBS-04) and a collector `transform` rule that drops known sensitive keys as a second
  net. A test sends a synthetic record with a fake national ID and asserts it never reaches Loki.
- Audit records are not logs; they go to the audit store (ADR-0023).

## 4. Traces

- OTLP from services to the collector, to **Tempo** (single binary, local block storage, 3-day retention). Head sampling 100%
  at the expected load (low traffic); the collector's tail-sampling processor is added only if Tempo's volume grows past 1 GB.
- Grafana links a log line to its trace (`trace_id`) and a metric exemplar to the trace.

## 5. Dashboards (Grafana, provisioned from git)

| Dashboard | Content | Task |
|---|---|---|
| Service RED (one, selected by service) | rate, errors, duration p50/p95/p99 | OBS-01 |
| SLO and error budget | availability and latency SLIs, burn rate, budget left over 28 days | OBS-02, PRD-04 |
| Platform | node CPU, memory, **disk by directory under `/srv/shp`**, pod restarts, OOM kills, image GC, container count | OBS-06 |
| Data stores | PostgreSQL, MongoDB, Redis, OpenSearch, RabbitMQ health, queue and DLQ depth | OBS-06 |
| Delivery | Argo CD sync and health, Rollouts, cert expiry, Kyverno denials | OBS-03 |
| Reminder send latency | on-time ratio, p50/p95/p99 from the scheduled time, late and failed reminders | NTF-13 |
| Backup | last success age, size, last restore drill date | OBS-06 |
| Telemetry self-monitoring | Prometheus, Loki, Tempo size against their caps, scrape failures, dropped spans | OBS-06 |

Grafana is not public; it is reached by SSH tunnel. Anonymous access is off; the admin password comes from Vault.

## 6. External check (outside the VM)

An alert system on the VM cannot report that the VM is down. One independent probe covers that:
- A scheduled workflow `external-probe.yml` in the application repository runs on GitHub-hosted runners every 5 minutes. It
  requests `https://<host>/healthz` (gateway), the Keycloak discovery document, and checks the TLS certificate has more than
  14 days left. Any failure fails the run; GitHub emails the owner about the failed scheduled run, and the workflow opens (or
  comments on) a labelled issue.
- Limits, stated: GitHub may delay scheduled runs by several minutes and disables them in a repository inactive for 60 days;
  so detection time is "within about 15 minutes", and a monthly reminder in the runbook checks that the schedule is still active.
- The probe reads no secret and sends only GET requests to public routes. `/healthz` returns no data.
- Optional second source (owner decision): a free external uptime monitor with email. Not required for this design.

## 7. SLO alerts

| SLO (source NFR) | SLI | Alert | Severity |
|---|---|---|---|
| Availability (NFR-A1) | non-5xx share of gateway requests | multi-window burn rate: 14.4x over 1 h and 5 min (page), 6x over 6 h and 30 min (page), 1x over 3 d and 6 h (ticket) | critical / warning |
| Latency (NFR-P1, P2) | share of requests under the target, per endpoint class | burn rate as above | warning |
| Booking correctness | double-booking conflicts that reached the user | any occurrence | critical |
| Reminder timeliness (NFR-P8) | share of appointment reminders sent within 5 minutes, failed ones counted as misses | below 99% over 1 h, for 10 min ([rules and dashboard](observability/reminder-latency/), [runbook](runbooks/ShpReminderOnTimeRatioLow.md)) | warning |

Cause-based alerts that are cheap and actionable:

| Alert | Condition | Severity |
|---|---|---|
| DiskAlmostFull | `/srv/shp` filesystem above 80% (and a prediction of full in 24 h) | warning / critical at 90% |
| MemoryPressure | node working set above 80% for 15 min, or any OOM kill | warning |
| PodCrashLooping | restarts more than 3 in 15 min | warning |
| StatefulSetNotReady | ready replicas below desired for 5 min ([runbook](runbooks/ShpStatefulSetNotReady.md)) | warning |
| DLQNotEmpty | RabbitMQ dead-letter queue above 0 for 5 min | warning |
| BackupStale | last success older than 2 hours (hourly job), or restore drill older than 90 days | critical / warning |
| CertExpiring | less than 14 days (cert-manager) | warning |
| ArgoAppDegraded | any application not Healthy for 15 min | warning |
| DataStoreDown | PostgreSQL, MongoDB, Redis, RabbitMQ or OpenSearch target down for 2 min | critical |
| TelemetryDown | Prometheus, Loki or Tempo target down; Watchdog alert not seen | warning |
| ImageGCFailing | image store above 85% of its budget | warning |

Each alert has: a `severity`, a `runbook_url` annotation, an owner (the owner, in this project), a "how to confirm" query and a
dashboard link. A CI check (`promtool check rules` plus a script) fails if a rule lacks `runbook_url` or the URL's file does
not exist. Alert rules are unit-tested with `promtool test rules` (OBS-06).

## 8. Email alerts

Alertmanager sends through the in-cluster SMTP relay to **OCI Email Delivery** (GOP-12); critical alerts repeat every 1 hour,
warnings every 12 hours; warnings are grouped. Credential and the approved sender come from Vault; the owner must create the
sender and the SMTP credential. The owner's address is a value in `shp-gitops` secrets management, not in git. A weekly test
alert ("Watchdog" routed to email once a week) proves the path; if it stops arriving the owner knows email is broken.
Email depends on the VM: for a VM-down event the external probe (§6) is the path.

## 9. Runbooks

One file per alert under `docs/04-devops/runbooks/<AlertName>.md`, written in the form of `h-docs-runbook`: impact, how to
confirm, immediate action (read-only first), fix, rollback, who to tell, last-reviewed date. Required at the first
deployment: all alerts of §7, plus `VMDown` (external probe) with the steps: check the OCI console, `shp-up`, restore from backup
(links to the restore runbook ENV-04), and the SHP/LearnGuard switch if the cause is LearnGuard holding the ports.

## 10. Tasks

| Task | Scope |
|---|---|
| GOP-06 | OTel Collector with `filelog`, OTLP in, exporters to Prometheus, Loki, Tempo |
| OBS-04 | Library: OTel, trace-id in logs, redaction |
| OBS-05 | Prometheus, Alertmanager, Grafana, Loki, Tempo in-cluster, sizes of [oci-k3d-runtime.md](oci-k3d-runtime.md) §5 |
| OBS-01..03 | RED dashboard, SLOs and burn rates, DLQ / cert / Argo alerts |
| **OBS-06** (new) | Platform, data store, backup and self-monitoring dashboards; cause-based alerts; `promtool` tests; exporters |
| **OBS-07** (new) | Runbook for every alert; the CI check that each alert has an existing runbook |
| **OBS-08** (new) | External probe workflow, weekly Watchdog email, monthly schedule-active check |
