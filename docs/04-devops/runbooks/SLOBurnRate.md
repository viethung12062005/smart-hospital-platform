# Runbook: SLO Burn Rate Alerts

Owner: repository owner. Severity: critical (Fast), warning (Slow), info (Ticket). Last reviewed: 2026-12-17.

Covers alerts: `SLOAvailabilityBurnRateFast/Slow/Ticket`, `SLOP1FindSlotsBurnRateFast/Slow/Ticket`, `SLOP2BookAppointmentBurnRateFast/Slow/Ticket`, `SLOP2BookingSuccessBurnRateFast/Slow/Ticket`.

## Impact

The error budget for API availability (NFR-A1, 99.9%), slot search latency (NFR-P1), or appointment booking latency/success (NFR-P2) is burning faster than allowed.

## Confirm (read only)

1. Open the Grafana dashboards `SHP - RED metrics by service` and `SHP - SLOs and error budget` (Grafana runs in the `monitoring` namespace) and identify the affected service, route, and status codes.
2. Check pod health and resource pressure:
   ```bash
   kubectl -n shp-apps get pods
   kubectl top pods -n shp-apps
   kubectl top nodes
   ```
3. Inspect recent error logs in Loki and slow traces in Tempo for the failing route.

## Fix

- **5xx spike after deploy**: roll back the offending service image tag in `shp-gitops` and let Argo CD sync.
- **Database/broker saturation**: check the `postgresql-scheduling`, `mongodb`, `redis` and `rabbitmq` workloads and their metrics in the `data` namespace.
- **Single-VM memory/CPU contention**: verify LearnGuard is stopped (`shp-up` exclusive mode) and no runaway batch job is running.

## Verify

Error rate and p95 latency return within SLO thresholds for 15 consecutive minutes and the burn-rate alert clears.

## Rollback

Revert the service release commit in `shp-gitops`.
