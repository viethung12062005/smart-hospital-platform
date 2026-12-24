"""End-to-end consent enforcement tests for ML no-show scoring and training export (AC-CS.1)."""

import uuid
from collections.abc import Callable
from datetime import UTC, datetime, timedelta
from typing import Any

import httpx
import pytest

from shp_ml.consent import ClinicalConsentChecker, ConsentState, FailClosedConsentChecker
from shp_ml.consumer import BOOKED, CONSENT_CHANGED, SCORED, NoShowConsumer, iso
from shp_ml.metrics import CONSENT_CHECK_ERRORS, CONSENT_CHECKS
from shp_ml.registry import FileRegistry
from shp_ml.retrain import export_facts
from shp_ml.serving import ModelHolder
from shp_ml.store import ensure_schema
from shp_platform import audit, events
from shp_platform.service_token import StaticToken
from shp_platform.testing import fresh_db


def _booked_event(patient_id: str, appointment_id: str | None = None) -> dict[str, Any]:
    aid = appointment_id or str(uuid.uuid4())
    now = datetime.now(UTC)
    return events.create(
        "scheduling",
        BOOKED,
        f"Appointment/{aid}",
        {
            "appointmentId": aid,
            "version": 1,
            "patientId": patient_id,
            "practitionerId": str(uuid.uuid4()),
            "slotId": str(uuid.uuid4()),
            "specialty": "cardiology",
            "start": iso(now + timedelta(days=5)),
            "end": iso(now + timedelta(days=5, minutes=15)),
            "channel": "web",
            "bookedAt": iso(now),
            "ageBand": "40-49",
        },
    )


def _consent_changed_event(patient_id: str, status: str, version: int) -> dict[str, Any]:
    return events.create(
        "clinical",
        CONSENT_CHANGED,
        f"Patient/{patient_id}",
        {
            "consentId": str(uuid.uuid4()),
            "patientId": patient_id,
            "purpose": "ai-processing",
            "status": status,
            "version": version,
            "termsVersion": "2026-12-v1",
            "recordedAt": iso(datetime.now(UTC)),
        },
    )


def _http_checker(handler: Any) -> ClinicalConsentChecker:
    http = httpx.Client(transport=httpx.MockTransport(handler))
    return ClinicalConsentChecker("http://clinical.internal", StaticToken("svc-token"), http=http)


def test_no_show_scoring_requires_consent_and_fails_closed(mongo_uri: str, registry: FileRegistry) -> None:
    client, db = fresh_db(mongo_uri, f"ml_consent_{uuid.uuid4().hex[:8]}")
    ensure_schema(db)
    holder = ModelHolder(registry, shadow_enabled=False)
    holder.refresh()

    pid = str(uuid.uuid4())
    consent_state = {"granted": False, "down": False}

    def clinical_handler(req: httpx.Request) -> httpx.Response:
        if consent_state["down"]:
            raise httpx.ConnectError("clinical consent service unreachable")
        assert req.url.path == f"/internal/v1/patients/{pid}/consents/check"
        assert req.url.params["purpose"] == "ai-processing"
        return httpx.Response(
            200,
            json={"patientId": pid, "purpose": "ai-processing", "granted": consent_state["granted"]},
        )

    consumer = NoShowConsumer(client, db, holder, consent_checker=_http_checker(clinical_handler))

    # 1. Default (not granted): fact recorded (booking works), NO score, NO E10, audit denied written
    consumer.handle(_booked_event(pid))
    assert db.appointment_facts.count_documents({"patientId": pid}) == 1
    assert db.predictions.count_documents({"patientId": pid}) == 0
    assert db.outbox.count_documents({"eventType": SCORED}) == 0
    audits = list(db.outbox.find({"eventType": audit.EVENT_TYPE}))
    assert len(audits) == 1
    assert audits[0]["payload"]["data"]["outcome"] == "denied"
    assert audits[0]["payload"]["data"]["reason"] == "consent-required"
    # The envelope id is the record's eventId (the audit service rejects any other id).
    assert audits[0]["payload"]["id"] == audits[0]["payload"]["data"]["eventId"]

    # 2. Granted: scoring succeeds and emits E10
    consent_state["granted"] = True
    consumer.handle(_booked_event(pid))
    assert db.predictions.count_documents({"patientId": pid}) == 1
    assert db.outbox.count_documents({"eventType": SCORED}) == 1

    # 3. Withdrawn: subsequent appointment is NOT scored
    consent_state["granted"] = False
    consumer.handle(_booked_event(pid))
    assert db.predictions.count_documents({"patientId": pid}) == 1
    assert db.outbox.count_documents({"eventType": SCORED}) == 1

    # 4. Consent service down: FAILS CLOSED (no score, error audit written)
    consent_state["granted"] = True
    consent_state["down"] = True
    consumer.handle(_booked_event(pid))
    assert db.predictions.count_documents({"patientId": pid}) == 1
    assert db.outbox.count_documents({"eventType": SCORED}) == 1
    unavail = db.outbox.find_one({"eventType": audit.EVENT_TYPE, "payload.data.reason": "consent-unavailable"})
    assert unavail is not None
    assert unavail["payload"]["data"]["outcome"] == "error"


def test_default_consumer_fails_closed_without_checker(mongo_uri: str, registry: FileRegistry) -> None:
    client, db = fresh_db(mongo_uri, f"ml_failclosed_{uuid.uuid4().hex[:8]}")
    ensure_schema(db)
    holder = ModelHolder(registry, shadow_enabled=False)
    holder.refresh()
    consumer = NoShowConsumer(client, db, holder)  # no consent_checker -> FailClosedConsentChecker
    pid = str(uuid.uuid4())
    consumer.handle(_booked_event(pid))
    assert db.predictions.count_documents({"patientId": pid}) == 0
    assert db.outbox.count_documents({"eventType": SCORED}) == 0


def test_training_export_contains_only_patients_with_active_consent(mongo_uri: str, registry: FileRegistry) -> None:
    client, db = fresh_db(mongo_uri, f"ml_train_consent_{uuid.uuid4().hex[:8]}")
    ensure_schema(db)
    holder = ModelHolder(registry, shadow_enabled=False)
    consumer = NoShowConsumer(client, db, holder)

    p_keep = str(uuid.uuid4())
    p_withdrawn = str(uuid.uuid4())
    p_never_asked = str(uuid.uuid4())  # default state: no document in patient_consents
    now = datetime.now(UTC)
    for pid in (p_keep, p_withdrawn, p_never_asked):
        db.appointment_facts.insert_one(
            {
                "_id": str(uuid.uuid4()),
                "patientId": pid,
                "practitionerId": str(uuid.uuid4()),
                "specialty": "cardiology",
                "channel": "web",
                "ageBand": "30-39",
                "bookedAt": now - timedelta(days=10),
                "startAt": now - timedelta(days=5),
                "outcome": "fulfilled",
                "version": 1,
            }
        )

    consumer.handle(_consent_changed_event(p_keep, "granted", 1))
    consumer.handle(_consent_changed_event(p_withdrawn, "granted", 1))
    consumer.handle(_consent_changed_event(p_withdrawn, "withdrawn", 2))

    assert db.patient_consents.count_documents({"_id": p_never_asked}) == 0
    df = export_facts(db, now)
    assert set(df["patient_id"].tolist()) == {p_keep}


def test_ml_consent_check_rollout_mismatch_logs_and_metrics(caplog: pytest.LogCaptureFixture) -> None:
    """If ml is deployed before clinical (404) or without Keycloak role (403), fail closed with visible log + metric."""
    pid = str(uuid.uuid4())
    for status, reason in ((404, "endpoint_not_found"), (403, "unauthorized")):
        transport = httpx.MockTransport(lambda req, code=status: httpx.Response(code))
        checker = ClinicalConsentChecker(
            "http://clinical",
            StaticToken("svc-tok"),
            http=httpx.Client(transport=transport),
        )
        before_err = CONSENT_CHECK_ERRORS.labels(reason=reason)._value.get()
        before_unavail = CONSENT_CHECKS.labels(outcome="unavailable")._value.get()
        caplog.clear()
        with caplog.at_level("WARNING", logger="shp.ml.consent"):
            state = checker.check_ai_processing(pid)
        assert state == ConsentState.UNAVAILABLE
        assert CONSENT_CHECK_ERRORS.labels(reason=reason)._value.get() == before_err + 1
        assert CONSENT_CHECKS.labels(outcome="unavailable")._value.get() == before_unavail + 1
        assert any(str(status) in rec.message for rec in caplog.records)
        assert pid not in caplog.text


def _raise_with_url(req: httpx.Request) -> httpx.Response:
    raise httpx.ConnectError(f"cannot reach {req.url}")


@pytest.mark.parametrize(
    ("handler", "expected_msg"),
    [
        (_raise_with_url, "ConnectError"),
        (lambda req: httpx.Response(404), "404"),
        (lambda req: httpx.Response(403), "403"),
        (lambda req: httpx.Response(500), "500"),
        (lambda req: httpx.Response(200, text="not json"), "non-JSON"),
        (lambda req: httpx.Response(200, json={"granted": "yes"}), "malformed"),
    ],
)
def test_ml_consent_failure_log_has_no_patient_id(
    caplog: pytest.LogCaptureFixture, handler: Callable[[httpx.Request], httpx.Response], expected_msg: str
) -> None:
    pid = str(uuid.uuid4())
    checker = ClinicalConsentChecker(
        "http://clinical", StaticToken("svc-tok"), http=httpx.Client(transport=httpx.MockTransport(handler))
    )
    with caplog.at_level("WARNING"):
        assert checker.check_ai_processing(pid) == ConsentState.UNAVAILABLE
    assert expected_msg in caplog.text
    assert pid not in caplog.text


def test_ml_unconfigured_consent_log_has_no_patient_id(caplog: pytest.LogCaptureFixture) -> None:
    pid = str(uuid.uuid4())
    with caplog.at_level("WARNING"):
        assert FailClosedConsentChecker().check_ai_processing(pid) == ConsentState.UNAVAILABLE
        assert ClinicalConsentChecker("", StaticToken("t")).check_ai_processing(pid) == ConsentState.UNAVAILABLE
    assert len(caplog.records) == 2
    assert pid not in caplog.text
