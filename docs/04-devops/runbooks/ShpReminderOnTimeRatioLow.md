# Runbook: ShpReminderOnTimeRatioLow

Owner: repository owner. Severity: warning. Last reviewed: 2026-12-17. Not yet exercised on a running cluster.

## Impact

Fewer than 99% of appointment reminders (`t-24h`, `t-6h-risk`, `t-2h`) of the last hour were sent within 5 minutes of
their scheduled time, or were dead-lettered ([NFR-P8](../../02-requirements/non-functional-requirements.md)). Patients
get reminders late or not at all.

The alert uses no minimum volume: with few reminders, a single miss fires it.

## Confirm

Prerequisites: read access to namespace `shp-apps` and to Grafana and Prometheus.

1. Open the dashboard "SHP - Reminder send latency (NFR-P8)". Expected while the alert is active: the latency p99 above
   300 s, or non-zero late or failed reminders.
2. In Prometheus, find which channel fails:

   ```promql
   sum by (channel, outcome) (increase(shp_notification_delivery_attempts_total{service="notification"}[1h]))
   ```

3. Count the dead letters waiting now (every replica reports the same database count, so use `max`):

   ```promql
   max(shp_notification_deadletter_pending{service="notification"})
   ```

## Immediate action (read only)

```bash
kubectl -n shp-apps get pods -l app.kubernetes.io/instance=notification
kubectl -n shp-apps logs -l app.kubernetes.io/instance=notification --since=1h --tail=500
```

Expected: all pods `Running` and ready. Look for restarts and for errors from MongoDB or a channel provider. Do not copy
log lines that contain personal data into issues or chat.

## Fix

| Finding | Action |
|---|---|
| Pods restarting or not ready | Find the cause in the pod events; if it started with a release, roll back (below) |
| One channel rejects or times out | Check the provider status and its credential in the secret store; reminders retry with backoff and fall back to email where possible |
| MongoDB errors | Restore MongoDB health first; due reminders are sent after recovery |
| All pods healthy, latency high, no provider errors | Due reminders exceed the send rate; add replicas through a `shp-gitops` pull request |
| Dead letters after the cause is fixed | An admin lists them with `GET /api/v1/notifications/dead-letters` and requeues each with `POST /api/v1/notifications/dead-letters/{id}/retry`; a retry is refused once the appointment has started |

## Verify

The query below is back at or above 0.99 (the alert then resolves), and the dead-letter count stops growing.

```promql
(
(sum(increase(shp_notification_send_latency_seconds_bucket{service="notification", namespace="shp-apps", kind=~"t-.*", le=~"300(\\.0)?"}[1h])) or vector(0))
/
((sum(increase(shp_notification_send_latency_seconds_count{service="notification", namespace="shp-apps", kind=~"t-.*"}[1h])) or vector(0)) + (sum(increase(shp_notification_send_failed_total{service="notification", namespace="shp-apps", kind=~"t-.*"}[1h])) or vector(0)))
)
```

This is the alert's own ratio. No value means no appointment reminder was processed in the last hour.

## Rollback

Revert the `shp-gitops` pull request that released the faulty version or changed the replicas; Argo CD syncs it.

## Who to tell

The repository owner. If reminders for upcoming appointments were not sent, tell the clinic staff so they can contact
patients by another route.

## Blind spots

- A stopped sender records nothing, so this alert stays silent. Use the pod and target health alerts for that case.
- The notification service creates the latency and failure series at zero when it starts. An event in a new pod before
  Prometheus scraped it once is still missed by `increase`.
