# Runbook: no-show model alerts (ShpMl*)

Owner: repository owner. Severity: warning (drift, needs-human) / critical (live AUC drop). Last reviewed: 2026-12-17. Not yet exercised on a running cluster.

Covers alerts: `ShpMlFeatureDrift`, `ShpMlScoreDrift`, `ShpMlLiveAucDrop`, `ShpMlRetrainingNeedsHuman` (rule file `platform/observability/rules/mlops-alerts.yaml` in `shp-gitops`, routed by `team: ml`).

## Impact

The no-show predictions may be less accurate than at registration. Booking still works: the score only ranks reminders and overbooking hints. Thresholds and the retraining rules are in [16-mlops.md](../../03-architecture/detailed-design/16-mlops.md) sections 4 and 5.

| Alert | Meaning |
|---|---|
| `ShpMlFeatureDrift` | `shp_ml_feature_psi` above 0.2 for at least 2 main features |
| `ShpMlScoreDrift` | `shp_ml_score_psi` above 0.2 |
| `ShpMlLiveAucDrop` | `shp_ml_drift_alert{kind="auc-drop"}`: 14-day live AUC more than 0.05 below the registered AUC, with at least 500 labels |
| `ShpMlRetrainingNeedsHuman` | `shp_ml_drift_alert{kind="needs-human"}`: the safety limit (2 automatic retrainings per 14 days) stopped automatic retraining |

The gauges are set once a day by the monitor (02:00 Vietnam time), so an alert does not clear within minutes.

## Confirm (read only)

1. Open the Grafana dashboard `SHP - MLOps (no-show model)` and read the feature PSI, score PSI and live AUC panels.
2. Check the model in use and the retraining job:
   ```bash
   kubectl -n shp-apps get pods -l app.kubernetes.io/name=ml
   kubectl -n shp-apps get cronjob ml-retrain
   kubectl -n shp-apps get jobs --sort-by=.metadata.creationTimestamp | tail -n 5
   ```
   `ml-retrain` renders only once its training image digest is set (MLO-02); before that it does not exist.

## Fix

| Alert | Action |
|---|---|
| Feature or score drift | Find the changed input on the dashboard. If it is a data or integration bug (for example a channel value no longer sent), fix the source; otherwise let the automatic retraining run (16-mlops section 5) |
| Live AUC drop | The production model stays in place until a retrained candidate passes the quality gate and the canary (16-mlops section 6). Check the latest `ml-retrain` job logs and the MLflow run it links |
| Needs human | Review the drift and the last two retrainings. To retrain by hand, start one run from the CronJob (the MongoDB lock in `shp_ml.retrain` prevents overlap): `kubectl -n shp-apps create job ml-retrain-manual-$(date +%s) --from=cronjob/ml-retrain`, or run the `ml-train` workflow (`.github/workflows/ml-train.yml`, manual dispatch) |

## Verify

After the next daily monitor run the gauge is back under its threshold (or `shp_ml_drift_alert` is `0`) and the alert resolves.

## Rollback

Retraining never moves the `production` alias by itself; a candidate that fails the gate or the canary is dropped and the current model keeps serving.

## Who to tell

The repository owner (receiver `ml-owner`).
