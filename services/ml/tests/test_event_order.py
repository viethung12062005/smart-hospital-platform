"""US-064 (ML-06): a booking that arrives after the end of its appointment is never pending and never scored."""

import uuid
from typing import Any

import pytest

from shp_ml.consent import StaticConsentChecker
from shp_ml.consumer import BOOKED, CANCELLED, MERGED, RESCHEDULED, SCORED, NoShowConsumer
from shp_ml.registry import FileRegistry
from shp_ml.serving import ModelHolder
from shp_ml.store import FACTS_VALIDATOR, ensure_schema
from shp_platform.testing import fresh_db

from .test_scoring_service import NOW, booked, evt, iso, status

ENDS = {"cancelled": "cancelled", "rescheduled": "cancelled", "noshow": "noshow", "fulfilled": "fulfilled"}


@pytest.fixture()
def env(mongo_uri: str, registry: FileRegistry) -> tuple[Any, NoShowConsumer]:
    client, db = fresh_db(mongo_uri, f"ml_{uuid.uuid4().hex[:8]}")
    ensure_schema(db)
    # contracts/db/mongo-notification-ml.js also requires practitionerId: apply that stricter rule here.
    schema = dict(FACTS_VALIDATOR["$jsonSchema"])
    schema["required"] = [*schema["required"], "practitionerId"]
    db.command("collMod", "appointment_facts", validator={"$jsonSchema": schema}, validationLevel="strict")
    holder = ModelHolder(registry, shadow_enabled=False)
    holder.refresh()
    return db, NoShowConsumer(client, db, holder, consent_checker=StaticConsentChecker(allow_all=True))


def cancelled(patient: str, appt: str, version: int = 2) -> dict[str, Any]:
    return evt(
        CANCELLED,
        {
            "appointmentId": appt,
            "version": version,
            "patientId": patient,
            "practitionerId": str(uuid.uuid4()),
            "start": iso(NOW),
            "cancelReason": "patient-request",
            "cancelledBy": "patient",
            "cancelledAt": iso(NOW),
            "hoursBeforeStart": 3.0,
        },
        appt,
    )


def rescheduled(patient: str, old: str, new: str) -> dict[str, Any]:
    return evt(
        RESCHEDULED,
        {
            "oldAppointmentId": old,
            "newAppointmentId": new,
            "version": 1,
            "patientId": patient,
            "practitionerId": str(uuid.uuid4()),
            "oldStart": iso(NOW),
            "newStart": iso(NOW),
            "newEnd": iso(NOW),
            "specialty": "cardiology",
        },
        new,
    )


def end_event(kind: str, patient: str, appt: str) -> dict[str, Any]:
    if kind == "cancelled":
        return cancelled(patient, appt)
    if kind == "rescheduled":
        return rescheduled(patient, appt, str(uuid.uuid4()))
    return status(patient, appt, kind)


def scored(db: Any, appt: str) -> int:
    return int(db.outbox.count_documents({"eventType": SCORED, "payload.data.appointmentId": appt}))


def counters(db: Any, patient: str) -> dict[str, int]:
    doc = db.patient_stats.find_one({"_id": patient}) or {}
    return {k: doc.get(k, 0) for k in ("bookedTotal", "noshowTotal", "fulfilledTotal", "lateCancelTotal")}


def expected_counters(kind: str) -> dict[str, int]:
    return {
        "bookedTotal": int(kind in ("noshow", "fulfilled")),
        "noshowTotal": int(kind == "noshow"),
        "fulfilledTotal": int(kind == "fulfilled"),
        "lateCancelTotal": int(kind == "cancelled"),  # rescheduling is not a late cancellation
    }


@pytest.mark.parametrize("end_first", [False, True], ids=["booked-first", "end-first"])
@pytest.mark.parametrize("kind", ENDS)
def test_any_delivery_order_ends_the_appointment(env: tuple[Any, NoShowConsumer], kind: str, end_first: bool) -> None:
    db, c = env
    pid = str(uuid.uuid4())
    booking = booked(pid)
    appt = booking["data"]["appointmentId"]
    end = end_event(kind, pid, appt)
    events_ = [end, booking] if end_first else [booking, end]
    for e in events_:
        c.handle(e)
        c.handle(e)  # redelivery
    fact = db.appointment_facts.find_one({"_id": appt})
    assert fact["outcome"] == ENDS[kind] and fact["outcomeAt"] is not None
    assert fact["specialty"] == "cardiology"
    assert scored(db, appt) == (0 if end_first else 1)
    assert db.predictions.count_documents({"appointmentId": appt}) == (0 if end_first else 1)
    assert counters(db, pid) == expected_counters(kind)


@pytest.mark.parametrize("kind", ["cancelled", "noshow", "fulfilled"])
def test_second_end_event_without_booking_counts_once(env: tuple[Any, NoShowConsumer], kind: str) -> None:
    db, c = env
    pid, appt = str(uuid.uuid4()), str(uuid.uuid4())
    c.handle(end_event(kind, pid, appt))
    c.handle(end_event(kind, pid, appt))  # same end, new event id
    assert counters(db, pid) == expected_counters(kind)


@pytest.mark.parametrize("reschedule_first", [False, True], ids=["booked-first", "reschedule-first"])
def test_replaced_appointment_stays_final(env: tuple[Any, NoShowConsumer], reschedule_first: bool) -> None:
    db, c = env
    pid = str(uuid.uuid4())
    booking = booked(pid)
    old = booking["data"]["appointmentId"]
    move = rescheduled(pid, old, str(uuid.uuid4()))
    for e in [move, booking] if reschedule_first else [booking, move]:
        c.handle(e)
    before = scored(db, old)
    c.handle(booked(pid, old, version=7))
    assert db.appointment_facts.find_one({"_id": old})["outcome"] == "cancelled"
    assert scored(db, old) == before


@pytest.mark.parametrize("kind", ENDS)
def test_new_appointment_ended_before_the_reschedule(env: tuple[Any, NoShowConsumer], kind: str) -> None:
    db, c = env
    pid, old, new = str(uuid.uuid4()), str(uuid.uuid4()), str(uuid.uuid4())
    c.handle(end_event(kind, pid, new))
    c.handle(rescheduled(pid, old, new))
    fact = db.appointment_facts.find_one({"_id": new})
    assert fact["outcome"] == ENDS[kind]
    assert scored(db, new) == 0
    assert counters(db, pid) == expected_counters(kind)


@pytest.mark.parametrize("kind", ENDS)
def test_merge_between_the_end_and_the_late_booking(env: tuple[Any, NoShowConsumer], kind: str) -> None:
    db, c = env
    src, dst, appt = str(uuid.uuid4()), str(uuid.uuid4()), str(uuid.uuid4())
    c.handle(end_event(kind, src, appt))
    c.handle(evt(MERGED, {"sourcePatientId": src, "targetPatientId": dst, "mergedAt": iso(NOW)}, dst))
    late = booked(src, appt)
    assert late["type"] == BOOKED
    c.handle(late)
    assert db.appointment_facts.find_one({"_id": appt})["patientId"] == dst
    assert scored(db, appt) == 0
    assert counters(db, dst) == expected_counters(kind)
    assert db.patient_stats.find_one({"_id": src}) is None


@pytest.mark.parametrize("inner", ["booking", "end"], ids=["booking-commits-first", "end-commits-first"])
@pytest.mark.parametrize("kind", ENDS)
def test_booking_and_end_handled_at_the_same_moment(
    env: tuple[Any, NoShowConsumer], monkeypatch: pytest.MonkeyPatch, kind: str, inner: str
) -> None:
    """Two replicas: one event commits while the other's transaction is open. The open one must hit a write conflict
    on a shared document and see the other event when it retries."""
    db, c = env
    pid = str(uuid.uuid4())
    booking = booked(pid)
    appt = booking["data"]["appointmentId"]
    end = end_event(kind, pid, appt)
    outer, other = (end, booking) if inner == "booking" else (booking, end)
    hook = "_remember_end" if inner == "booking" else "_record"
    original = getattr(c, hook)
    runs: list[int] = []

    def interleaved(*args: Any) -> Any:
        monkeypatch.setattr(c, hook, original)  # once
        runs.append(1)
        c.handle(other)
        return original(*args)

    monkeypatch.setattr(c, hook, interleaved)
    c.handle(outer)
    assert runs == [1]
    assert db.appointment_facts.find_one({"_id": appt})["outcome"] == ENDS[kind]
    assert counters(db, pid) == expected_counters(kind)
    assert scored(db, appt) == (1 if inner == "booking" else 0)
