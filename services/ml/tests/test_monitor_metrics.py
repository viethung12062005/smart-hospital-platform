"""Unit tests for PSI and live AUC Prometheus metrics when data is insufficient vs sufficient."""

import importlib.util
import math
from collections.abc import Iterator
from datetime import UTC, datetime, timedelta
from functools import partial
from typing import Any
from unittest.mock import MagicMock

import numpy as np
import pytest
from prometheus_client import REGISTRY, CollectorRegistry, Counter, Gauge, Histogram

from shp_ml import metrics
from shp_ml.drift import KEY_FEATURES
from shp_ml.monitor import run_daily

NOW = datetime(2026, 12, 22, 8, 42, tzinfo=UTC)

_STARTUP_NAN_METRICS = (
    "shp_ml_score_psi",
    "shp_ml_drift_sample_count",
    "shp_ml_drift_last_computed_timestamp_seconds",
    "shp_ml_live_auc",
    "shp_ml_live_auc_sample_count",
    "shp_ml_live_auc_last_computed_timestamp_seconds",
)


def _reset_gauges() -> None:
    metrics.DRIFT_PSI.clear()
    metrics.DRIFT_ALERT.clear()
    metrics.SCORE_PSI.set(float("nan"))
    metrics.DRIFT_SAMPLE_COUNT.set(float("nan"))
    metrics.DRIFT_LAST_COMPUTED.set(float("nan"))
    metrics.LIVE_AUC.set(float("nan"))
    metrics.LIVE_AUC_SAMPLE_COUNT.set(float("nan"))
    metrics.LIVE_AUC_LAST_COMPUTED.set(float("nan"))


@pytest.fixture(autouse=True)
def _isolate_monitor_gauges() -> Iterator[None]:
    """Reset global monitoring gauges before and after every test."""
    _reset_gauges()
    yield
    _reset_gauges()


def _sample(name: str, labels: dict[str, str] | None = None) -> float | None:
    return REGISTRY.get_sample_value(name, labels)


def _assert_nan(name: str, labels: dict[str, str] | None = None) -> None:
    value = _sample(name, labels)
    assert value is not None and math.isnan(value), f"{name} expected NaN, got {value}"


def _fake_db(predictions: list[dict[str, Any]], facts: list[dict[str, Any]]) -> Any:
    def _find_preds(query: dict[str, Any], _proj: Any = None) -> list[dict[str, Any]]:
        rows = [p for p in predictions if "modelVersion" not in query or p.get("modelVersion") == query["modelVersion"]]
        if "appointmentId" in query:
            ids = set(query["appointmentId"]["$in"])
            rows = [p for p in rows if p.get("appointmentId") in ids]
        return rows

    db = MagicMock()
    db.predictions.find.side_effect = _find_preds
    db.appointment_facts.find.return_value = facts
    db.appointment_facts.count_documents.return_value = len(facts)
    db.retrain_state.find_one.return_value = None
    db.retrain_requests.count_documents.return_value = 0
    return db


def _fake_holder(reference: dict[str, Any], version: str = "1") -> Any:
    model = MagicMock()
    model.version = version
    holder = MagicMock()
    holder.production.return_value = (model, {"reference": reference, "metrics": {"auc": 0.8}})
    return holder


def _sample_reference(n: int = 300) -> dict[str, Any]:
    rng = np.random.default_rng(7)
    return {
        "features": {
            "lead_time_days": rng.integers(1, 30, size=n).astype(float).tolist(),
            "prior_noshow": rng.integers(0, 4, size=n).astype(float).tolist(),
            "start_hour": rng.choice(["08", "09", "10", "14"], size=n).tolist(),
            "channel": rng.choice(["web", "app"], size=n).tolist(),
        },
        "scores": rng.uniform(0.05, 0.95, size=n).tolist(),
    }


def _make_records(
    n: int,
    rng: np.random.Generator,
    *,
    drifted: bool = False,
    single_class: bool = False,
    model_version: str = "1",
) -> tuple[list[dict[str, Any]], list[dict[str, Any]]]:
    preds: list[dict[str, Any]] = []
    facts: list[dict[str, Any]] = []
    for i in range(n):
        aid = f"apt-{i}"
        label = 0 if single_class else int(i % 4 == 0)
        if drifted:
            score = float(np.clip(0.84 + 0.12 * label + rng.normal(0.0, 0.01), 0.80, 0.99))
            features = {
                "lead_time_days": float(rng.integers(60, 120)),
                "prior_noshow": float(rng.integers(6, 10)),
                "start_hour": "16",
                "channel": "phone",
            }
        else:
            score = float(np.clip(0.75 * label + rng.normal(0.15, 0.1), 0.01, 0.99))
            features = {
                "lead_time_days": float(rng.integers(1, 30)),
                "prior_noshow": float(rng.integers(0, 4)),
                "start_hour": str(rng.choice(["08", "09", "10", "14"])),
                "channel": str(rng.choice(["web", "app"])),
            }
        preds.append(
            {
                "appointmentId": aid,
                "modelVersion": model_version,
                "shadow": False,
                "predictedAt": NOW - timedelta(hours=2),
                "score": score,
                "features": features,
            }
        )
        facts.append({"_id": aid, "outcome": "noshow" if label else "fulfilled", "outcomeAt": NOW - timedelta(hours=1)})
    assert set(KEY_FEATURES) == set(preds[0]["features"].keys())
    return preds, facts


def test_startup_gauges_initialize_to_nan(monkeypatch: pytest.MonkeyPatch) -> None:
    """Importing shp_ml.metrics initializes uncomputed monitoring and sample-count gauges to NaN."""
    fresh_registry = CollectorRegistry()
    monkeypatch.setattr("prometheus_client.Counter", partial(Counter, registry=fresh_registry))
    monkeypatch.setattr("prometheus_client.Gauge", partial(Gauge, registry=fresh_registry))
    monkeypatch.setattr("prometheus_client.Histogram", partial(Histogram, registry=fresh_registry))

    assert metrics.__file__ is not None
    spec = importlib.util.spec_from_file_location("shp_ml._metrics_startup_check", metrics.__file__)
    assert spec is not None and spec.loader is not None
    fresh_module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(fresh_module)

    for metric_name in _STARTUP_NAN_METRICS:
        value = fresh_registry.get_sample_value(metric_name)
        assert value is not None and math.isnan(value), f"{metric_name} expected NaN on import, got {value}"


def test_insufficient_data_sets_nan_and_reports_sample_counts() -> None:
    rng = np.random.default_rng(1)
    preds, facts = _make_records(75, rng)
    r = run_daily(_fake_db(preds, facts[:10]), _fake_holder(_sample_reference()), NOW)

    assert r.drift is None
    assert r.performance is not None and r.performance.auc is None
    _assert_nan("shp_ml_score_psi")
    assert _sample("shp_ml_drift_sample_count") == 75.0
    _assert_nan("shp_ml_drift_last_computed_timestamp_seconds")
    assert _sample("shp_ml_drift_alert", {"kind": "drift"}) == 0.0
    for feature in KEY_FEATURES:
        assert _sample("shp_ml_feature_psi", {"feature": feature}) is None

    _assert_nan("shp_ml_live_auc")
    assert _sample("shp_ml_live_auc_sample_count") == 10.0
    _assert_nan("shp_ml_live_auc_last_computed_timestamp_seconds")
    assert _sample("shp_ml_drift_alert", {"kind": "auc-drop"}) == 0.0


def test_reset_after_earlier_drift_clears_feature_psi_and_drift_alert() -> None:
    rng = np.random.default_rng(2)
    preds, facts = _make_records(520, rng, drifted=True)
    r = run_daily(_fake_db(preds, facts), _fake_holder(_sample_reference()), NOW)

    assert r.drift is not None and r.drift.alert is True
    assert r.drift.score_psi is not None and r.drift.score_psi > 0.2
    assert r.performance is not None and r.performance.auc is not None

    score_psi = _sample("shp_ml_score_psi")
    assert score_psi is not None and score_psi > 0.2
    for feature in KEY_FEATURES:
        feature_psi = _sample("shp_ml_feature_psi", {"feature": feature})
        assert feature_psi is not None and feature_psi > 0.2
    assert _sample("shp_ml_drift_alert", {"kind": "drift"}) == 1.0
    assert _sample("shp_ml_drift_sample_count") == 520.0
    assert _sample("shp_ml_drift_last_computed_timestamp_seconds") == NOW.timestamp()

    live_auc = _sample("shp_ml_live_auc")
    assert live_auc is not None and 0.5 < live_auc <= 1.0
    assert _sample("shp_ml_live_auc_sample_count") == 520.0
    assert _sample("shp_ml_live_auc_last_computed_timestamp_seconds") == NOW.timestamp()

    # Subsequent run with too little data resets PSI/AUC to NaN, clears feature PSI and drift alert,
    # and preserves the last valid computation timestamps.
    later = NOW + timedelta(days=1)
    small_preds, small_facts = _make_records(25, rng)
    r2 = run_daily(_fake_db(small_preds, small_facts), _fake_holder(_sample_reference()), later)

    assert r2.drift is None
    assert r2.performance is not None and r2.performance.auc is None
    _assert_nan("shp_ml_score_psi")
    for feature in KEY_FEATURES:
        assert _sample("shp_ml_feature_psi", {"feature": feature}) is None
    assert _sample("shp_ml_drift_alert", {"kind": "drift"}) == 0.0
    assert _sample("shp_ml_drift_sample_count") == 25.0
    assert _sample("shp_ml_drift_last_computed_timestamp_seconds") == NOW.timestamp()

    _assert_nan("shp_ml_live_auc")
    assert _sample("shp_ml_live_auc_sample_count") == 25.0
    assert _sample("shp_ml_live_auc_last_computed_timestamp_seconds") == NOW.timestamp()
    assert _sample("shp_ml_drift_alert", {"kind": "auc-drop"}) == 0.0


def test_single_class_labels_at_or_above_threshold_sets_nan_auc() -> None:
    rng = np.random.default_rng(3)
    # Seed a valid AUC first so the subsequent single-class run proves LIVE_AUC resets from a float to NaN.
    valid_preds, valid_facts = _make_records(520, rng)
    r1 = run_daily(_fake_db(valid_preds, valid_facts), _fake_holder(_sample_reference()), NOW)
    assert r1.performance is not None and r1.performance.auc is not None
    live_auc_before = _sample("shp_ml_live_auc")
    assert live_auc_before is not None and not math.isnan(live_auc_before)

    later = NOW + timedelta(days=1)
    single_preds, single_facts = _make_records(520, rng, single_class=True)
    r2 = run_daily(_fake_db(single_preds, single_facts), _fake_holder(_sample_reference()), later)

    assert r2.performance is not None
    assert r2.performance.labeled == 520
    assert r2.performance.auc is None
    assert r2.performance.alert is False
    _assert_nan("shp_ml_live_auc")
    assert _sample("shp_ml_live_auc_sample_count") == 520.0
    assert _sample("shp_ml_live_auc_last_computed_timestamp_seconds") == NOW.timestamp()
    assert _sample("shp_ml_drift_alert", {"kind": "auc-drop"}) == 0.0


def test_live_labels_zero_predictions_for_active_version_does_not_raise() -> None:
    rng = np.random.default_rng(4)
    old_preds, facts = _make_records(30, rng, model_version="0")
    r = run_daily(_fake_db(old_preds, facts), _fake_holder(_sample_reference(), version="1"), NOW)

    assert r.drift is None
    assert r.performance is not None
    assert r.performance.labeled == 0
    assert r.performance.auc is None
    assert _sample("shp_ml_drift_sample_count") == 0.0
    _assert_nan("shp_ml_score_psi")
    assert _sample("shp_ml_drift_alert", {"kind": "drift"}) == 0.0
    assert _sample("shp_ml_live_auc_sample_count") == 0.0
    _assert_nan("shp_ml_live_auc")
    _assert_nan("shp_ml_live_auc_last_computed_timestamp_seconds")
    assert _sample("shp_ml_drift_alert", {"kind": "auc-drop"}) == 0.0
