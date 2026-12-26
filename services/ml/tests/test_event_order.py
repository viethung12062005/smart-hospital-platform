"""US-064 (ML-06): a booking that arrives after the end of its appointment is never pending and never scored."""

import itertools
import uuid
from datetime import timedelta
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


def _norm_fact(doc: dict[str, Any]) -> dict[str, Any]:
    return {k: v for k, v in doc.items()}


def _norm_stats(doc: dict[str, Any] | None) -> dict[str, Any]:
    if doc is None:
        return {}
    return {k: v for k, v in doc.items() if k != "updatedAt"}


def _booked_at(patient: str, appt: str, start: Any, booked_at: Any | None = None) -> dict[str, Any]:
    e = booked(patient, appt)
    e["data"]["start"] = iso(start)
    e["data"]["end"] = iso(start + timedelta(minutes=15))
    if booked_at is not None:
        e["data"]["bookedAt"] = iso(booked_at)
    return e


def _status_at(patient: str, appt: str, new: str, changed_at: Any) -> dict[str, Any]:
    e = status(patient, appt, new)
    e["data"]["changedAt"] = iso(changed_at)
    return e


@pytest.mark.parametrize("kind", ["noshow", "fulfilled"])
def test_last_stat_timestamp_matches_in_both_orders(mongo_uri: str, registry: FileRegistry, kind: str) -> None:
    field = "lastNoshowAt" if kind == "noshow" else "lastVisitAt"
    start_at = NOW
    changed_at = NOW + timedelta(hours=1)
    pid, appt = "00000000-0000-0000-0000-000000000001", "00000000-0000-0000-0000-000000000002"
    b = _booked_at(pid, appt, start_at)
    s = _status_at(pid, appt, kind, changed_at)
    results = {}
    for order in ("booked-first", "end-first"):
        client, db = fresh_db(mongo_uri, f"ml_{uuid.uuid4().hex[:8]}")
        ensure_schema(db)
        holder = ModelHolder(registry, shadow_enabled=False)
        holder.refresh()
        c = NoShowConsumer(client, db, holder, consent_checker=StaticConsentChecker(allow_all=True))
        for e in [s, b] if order == "end-first" else [b, s]:
            c.handle(e)
            c.handle(e)
        results[order] = (
            _norm_fact(db.appointment_facts.find_one({"_id": appt})),
            _norm_stats(db.patient_stats.find_one({"_id": pid})),
        )
    booked_fact, booked_stats = results["booked-first"]
    end_fact, end_stats = results["end-first"]
    assert booked_stats[field] == start_at
    assert end_stats[field] == start_at
    assert end_fact == booked_fact
    assert end_stats == booked_stats


@pytest.mark.parametrize("kind", ["noshow", "fulfilled"])
@pytest.mark.parametrize(
    ("a2_start_offset", "a2_changed_offset", "seq", "expected_offset"),
    [
        # Newer appointment A2 already ended at 11:00; late E1 for A1 (start 09:00, changed 10:00) must not pull back.
        (120, 180, ("e5_a1", "e1_a2", "e5_a2", "e1_a1"), 120),
        # Older A1 has changedAt 10:00 > A2's startAt 09:30; once A1's E1 arrives, value must become 09:30, not 10:00.
        (30, 45, ("e5_a1", "e1_a2", "e5_a2", "e1_a1"), 30),
        # Both end-first, older booked first: final value must be A2's startAt 09:30.
        (30, 120, ("e5_a1", "e5_a2", "e1_a1", "e1_a2"), 30),
    ],
    ids=["newer-not-pulled-back", "older-changed-after-newer-start", "both-end-first"],
)
def test_last_stat_timestamp_with_multiple_appointments(
    mongo_uri: str,
    registry: FileRegistry,
    kind: str,
    a2_start_offset: int,
    a2_changed_offset: int,
    seq: tuple[str, ...],
    expected_offset: int,
) -> None:
    field = "lastNoshowAt" if kind == "noshow" else "lastVisitAt"
    pid = "00000000-0000-0000-0000-000000000010"
    a1 = "00000000-0000-0000-0000-000000000011"
    a2 = "00000000-0000-0000-0000-000000000012"
    a1_start = NOW
    a1_changed = NOW + timedelta(minutes=60)
    a2_start = NOW + timedelta(minutes=a2_start_offset)
    a2_changed = NOW + timedelta(minutes=a2_changed_offset)

    by_key = {
        "e1_a1": _booked_at(pid, a1, a1_start),
        "e5_a1": _status_at(pid, a1, kind, a1_changed),
        "e1_a2": _booked_at(pid, a2, a2_start),
        "e5_a2": _status_at(pid, a2, kind, a2_changed),
    }

    def run_order(order: tuple[str, ...]) -> tuple[dict[str, dict[str, Any]], dict[str, Any]]:
        client, db = fresh_db(mongo_uri, f"ml_{uuid.uuid4().hex[:8]}")
        ensure_schema(db)
        holder = ModelHolder(registry, shadow_enabled=False)
        holder.refresh()
        c = NoShowConsumer(client, db, holder, consent_checker=StaticConsentChecker(allow_all=True))
        for key in order:
            c.handle(by_key[key])
        facts = {d["_id"]: _norm_fact(d) for d in db.appointment_facts.find({"patientId": pid})}
        stats = _norm_stats(db.patient_stats.find_one({"_id": pid}))
        return facts, stats

    ref_facts, ref_stats = run_order(("e1_a1", "e5_a1", "e1_a2", "e5_a2"))
    got_facts, got_stats = run_order(seq)
    expected = NOW + timedelta(minutes=expected_offset)
    assert ref_stats[field] == expected
    assert got_stats[field] == expected
    assert got_facts == ref_facts
    assert got_stats == ref_stats


@pytest.mark.parametrize("kind", ["noshow", "fulfilled"])
def test_last_stat_timestamp_after_merge_and_late_booking(env: tuple[Any, NoShowConsumer], kind: str) -> None:
    db, c = env
    field = "lastNoshowAt" if kind == "noshow" else "lastVisitAt"
    src, dst, appt = str(uuid.uuid4()), str(uuid.uuid4()), str(uuid.uuid4())
    start_at = NOW
    changed_at = NOW + timedelta(hours=1)
    c.handle(_status_at(src, appt, kind, changed_at))
    c.handle(evt(MERGED, {"sourcePatientId": src, "targetPatientId": dst, "mergedAt": iso(NOW)}, dst))
    c.handle(_booked_at(src, appt, start_at))
    stats = db.patient_stats.find_one({"_id": dst})
    assert stats[field] == start_at
    assert counters(db, dst) == expected_counters(kind)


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


def _rescheduled_at(
    patient: str,
    old: str,
    new: str,
    event_time: Any,
    new_start: Any,
    *,
    version: int = 1,
) -> dict[str, Any]:
    e = evt(
        RESCHEDULED,
        {
            "oldAppointmentId": old,
            "newAppointmentId": new,
            "version": version,
            "patientId": patient,
            "practitionerId": str(uuid.uuid4()),
            "oldStart": iso(NOW + timedelta(days=2)),
            "newStart": iso(new_start),
            "newEnd": iso(new_start + timedelta(minutes=15)),
            "specialty": "cardiology",
        },
        new,
    )
    e["time"] = iso(event_time)
    return e


def _run_sequence(
    mongo_uri: str,
    registry: FileRegistry,
    pid: str,
    seq: tuple[dict[str, Any], ...],
) -> tuple[dict[str, dict[str, Any]], dict[str, Any], dict[str, dict[str, Any]]]:
    client, db = fresh_db(mongo_uri, f"ml_{uuid.uuid4().hex[:8]}")
    ensure_schema(db)
    holder = ModelHolder(registry, shadow_enabled=False)
    holder.refresh()
    c = NoShowConsumer(client, db, holder, consent_checker=StaticConsentChecker(allow_all=True))
    for e in seq:
        c.handle(e)
    facts = {d["_id"]: _norm_fact(d) for d in db.appointment_facts.find({"patientId": pid})}
    stats = _norm_stats(db.patient_stats.find_one({"_id": pid}))
    preds = {
        d["appointmentId"]: d["features"]
        for d in db.predictions.find({"patientId": pid, "shadow": False}).sort("predictedAt", 1)
    }
    return facts, stats, preds


@pytest.mark.parametrize("end_b", [False, True], ids=["b-pending", "b-ended"])
@pytest.mark.parametrize("order", list(itertools.permutations(["e1_a", "e3_ab"])))
def test_reschedule_backfill_pair_all_orders(
    mongo_uri: str,
    registry: FileRegistry,
    end_b: bool,
    order: tuple[str, ...],
) -> None:
    pid = "00000000-0000-0000-0000-000000000100"
    a = "00000000-0000-0000-0000-000000000101"
    b = "00000000-0000-0000-0000-000000000102"
    t_ab = NOW + timedelta(minutes=10)
    b_start = NOW + timedelta(days=5)

    e1_a = booked(pid, a, channel="staff", age="40-49")
    e3_ab = _rescheduled_at(pid, a, b, t_ab, b_start)
    by_key: dict[str, dict[str, Any]] = {"e1_a": e1_a, "e3_ab": e3_ab}
    seq = tuple(by_key[k] for k in order)
    ref_seq: tuple[dict[str, Any], ...] = (e1_a, e3_ab)
    if end_b:
        e5_b = _status_at(pid, b, "noshow", t_ab + timedelta(hours=1))
        seq = (*seq, e5_b)
        ref_seq = (*ref_seq, e5_b)

    ref_facts, ref_stats, ref_preds = _run_sequence(mongo_uri, registry, pid, ref_seq)
    got_facts, got_stats, got_preds = _run_sequence(mongo_uri, registry, pid, seq)

    assert got_facts[b]["channel"] == "staff"
    assert got_facts[b]["ageBand"] == "40-49"
    assert got_facts == ref_facts
    assert got_stats == ref_stats
    if not end_b:
        assert got_preds[b] == ref_preds[b]
        assert got_preds[b]["channel"] == "staff"
        assert got_preds[b]["age_band"] == "40-49"


@pytest.mark.parametrize("end_c", [False, True], ids=["c-pending", "c-ended"])
@pytest.mark.parametrize("order", list(itertools.permutations(["e1_a", "e3_ab", "e3_bc"])))
def test_reschedule_backfill_chain_all_orders(
    mongo_uri: str,
    registry: FileRegistry,
    end_c: bool,
    order: tuple[str, ...],
) -> None:
    pid = "00000000-0000-0000-0000-000000000200"
    a = "00000000-0000-0000-0000-000000000201"
    b = "00000000-0000-0000-0000-000000000202"
    c_id = "00000000-0000-0000-0000-000000000203"
    t_ab = NOW + timedelta(minutes=10)
    t_bc = NOW + timedelta(minutes=20)
    b_start = NOW + timedelta(days=5)
    c_start = NOW + timedelta(days=7)

    e1_a = booked(pid, a, channel="chatbot", age="20-29")
    e3_ab = _rescheduled_at(pid, a, b, t_ab, b_start)
    e3_bc = _rescheduled_at(pid, b, c_id, t_bc, c_start)
    by_key: dict[str, dict[str, Any]] = {"e1_a": e1_a, "e3_ab": e3_ab, "e3_bc": e3_bc}
    seq = tuple(by_key[k] for k in order)
    ref_seq: tuple[dict[str, Any], ...] = (e1_a, e3_ab, e3_bc)
    if end_c:
        e5_c = _status_at(pid, c_id, "fulfilled", t_bc + timedelta(hours=1))
        seq = (*seq, e5_c)
        ref_seq = (*ref_seq, e5_c)

    ref_facts, ref_stats, ref_preds = _run_sequence(mongo_uri, registry, pid, ref_seq)
    got_facts, got_stats, got_preds = _run_sequence(mongo_uri, registry, pid, seq)

    assert got_facts[b]["channel"] == "chatbot"
    assert got_facts[b]["ageBand"] == "20-29"
    assert got_facts[c_id]["channel"] == "chatbot"
    assert got_facts[c_id]["ageBand"] == "20-29"
    assert got_facts == ref_facts
    assert got_stats == ref_stats
    if not end_c:
        assert got_preds[c_id] == ref_preds[c_id]
        assert got_preds[c_id]["channel"] == "chatbot"
        assert got_preds[c_id]["age_band"] == "20-29"


def test_backfill_follows_the_link_not_the_booking_time(env: tuple[Any, NoShowConsumer]) -> None:
    db, c = env
    pid = str(uuid.uuid4())
    a, b, other = str(uuid.uuid4()), str(uuid.uuid4()), str(uuid.uuid4())
    t_ab = NOW + timedelta(minutes=10)

    c.handle(_rescheduled_at(pid, a, b, t_ab, NOW + timedelta(days=5)))
    other_evt = booked(pid, other, channel="web", age="unknown")
    other_evt["data"]["bookedAt"] = iso(t_ab)
    c.handle(other_evt)
    before_other = scored(db, other)

    c.handle(booked(pid, a, channel="staff", age="70-79"))

    fact_b = db.appointment_facts.find_one({"_id": b})
    assert (fact_b["channel"], fact_b["ageBand"]) == ("staff", "70-79")
    assert db.appointment_state.find_one({"_id": a})["newAppointmentId"] == b
    fact_other = db.appointment_facts.find_one({"_id": other})
    assert (fact_other["channel"], fact_other["ageBand"]) == ("web", "unknown")
    assert scored(db, other) == before_other


def test_reschedule_of_a_booked_appointment_stores_the_link(env: tuple[Any, NoShowConsumer]) -> None:
    db, c = env
    pid = str(uuid.uuid4())
    booking = booked(pid)
    old, new = booking["data"]["appointmentId"], str(uuid.uuid4())
    c.handle(booking)
    c.handle(rescheduled(pid, old, new))
    assert db.appointment_state.find_one({"_id": old})["newAppointmentId"] == new


def _merge(source: str, target: str) -> dict[str, Any]:
    return evt(MERGED, {"sourcePatientId": source, "targetPatientId": target, "mergedAt": iso(NOW)}, target)


Snapshot = tuple[dict[str, Any], dict[str, Any], dict[str, Any]]


def _replay(mongo_uri: str, registry: FileRegistry, seq: tuple[dict[str, Any], ...]) -> Snapshot:
    """Handle each event twice (redelivery); return all facts, all patient stats and the latest features."""
    client, db = fresh_db(mongo_uri, "ml_replay")
    ensure_schema(db)
    holder = ModelHolder(registry, shadow_enabled=False)
    holder.refresh()
    c = NoShowConsumer(client, db, holder, consent_checker=StaticConsentChecker(allow_all=True))
    for e in seq:
        c.handle(e)
        c.handle(e)
    facts = {d["_id"]: d for d in db.appointment_facts.find()}
    # a counter that is zero and one that was never written mean the same (stats_for)
    stats = {d["_id"]: {k: v for k, v in _norm_stats(d).items() if v != 0} for d in db.patient_stats.find()}
    preds = {d["appointmentId"]: d["features"] for d in db.predictions.find().sort("predictedAt", 1)}
    client.close()
    return facts, stats, preds


def test_reschedule_chain_with_merge_all_orders(mongo_uri: str, registry: FileRegistry) -> None:
    src, dst = str(uuid.uuid4()), str(uuid.uuid4())
    a, b, c_id, other = (str(uuid.uuid4()) for _ in range(4))
    t_ab = NOW + timedelta(minutes=10)
    unrelated = booked(src, other, channel="web", age="unknown")
    unrelated["data"]["bookedAt"] = iso(t_ab)  # the same millisecond as the first reschedule
    natural = (
        booked(src, a, channel="staff", age="40-49"),
        _rescheduled_at(src, a, b, t_ab, NOW + timedelta(days=5)),
        _rescheduled_at(src, b, c_id, t_ab + timedelta(minutes=10), NOW + timedelta(days=7)),
        _merge(src, dst),
    )
    ref_facts, ref_stats, ref_preds = _replay(mongo_uri, registry, (unrelated, *natural))
    assert {f["patientId"] for f in ref_facts.values()} == {dst}
    assert (ref_facts[c_id]["channel"], ref_facts[c_id]["ageBand"]) == ("staff", "40-49")

    wrong = []
    for order in itertools.permutations(range(len(natural))):
        facts, stats, preds = _replay(mongo_uri, registry, (unrelated, *(natural[i] for i in order)))
        if (facts, stats, preds[c_id], preds[other]) != (ref_facts, ref_stats, ref_preds[c_id], ref_preds[other]):
            wrong.append(order)
    assert wrong == []


@pytest.mark.parametrize("end_patient", ["source", "target"])
@pytest.mark.parametrize("kind", ["noshow", "fulfilled"])
def test_booking_end_and_merge_all_orders(mongo_uri: str, registry: FileRegistry, kind: str, end_patient: str) -> None:
    src, dst, appt = (str(uuid.uuid4()) for _ in range(3))
    start = NOW - timedelta(days=1)
    natural = (
        _booked_at(src, appt, start),
        _status_at(src if end_patient == "source" else dst, appt, kind, start + timedelta(hours=1)),
        _merge(src, dst),
    )
    ref = _replay(mongo_uri, registry, natural)
    assert ref[1][dst]["lastNoshowAt" if kind == "noshow" else "lastVisitAt"] == start

    wrong = [  # facts and statistics only: an appointment that had ended before its booking arrived is never scored
        o
        for o in itertools.permutations(range(3))
        if _replay(mongo_uri, registry, tuple(natural[i] for i in o))[:2] != ref[:2]
    ]
    assert wrong == []


@pytest.mark.parametrize("kind", ["noshow", "fulfilled"])
def test_last_stat_timestamp_with_two_appointments_and_a_merge_all_orders(
    mongo_uri: str, registry: FileRegistry, kind: str
) -> None:
    """A is booked under the source ID, B (older) under the target ID; the merge reaches ml at any point."""
    src, dst, a, b = (str(uuid.uuid4()) for _ in range(4))
    a_start, b_start = NOW - timedelta(days=1), NOW - timedelta(days=3)
    natural = (
        _booked_at(src, a, a_start),
        _status_at(dst, a, kind, a_start + timedelta(hours=1)),
        _booked_at(dst, b, b_start),
        _status_at(dst, b, kind, NOW),
        _merge(src, dst),
    )
    ref = _replay(mongo_uri, registry, natural)
    assert ref[1][dst]["lastNoshowAt" if kind == "noshow" else "lastVisitAt"] == a_start
    assert ref[1][dst]["bookedTotal"] == 2

    wrong = [  # facts and statistics only: an appointment that had ended before its booking arrived is never scored
        o
        for o in itertools.permutations(range(5))
        if _replay(mongo_uri, registry, tuple(natural[i] for i in o))[:2] != ref[:2]
    ]
    assert wrong == []


def test_merges_delivered_in_reverse_order(env: tuple[Any, NoShowConsumer]) -> None:
    db, c = env
    first, second, last = (str(uuid.uuid4()) for _ in range(3))
    c.handle(_merge(second, last))
    c.handle(_merge(first, second))
    booking = booked(first)
    c.handle(booking)
    assert db.appointment_facts.find_one({"_id": booking["data"]["appointmentId"]})["patientId"] == last


def test_merge_back_keeps_the_statistics(env: tuple[Any, NoShowConsumer]) -> None:
    db, c = env
    first, second, appt = (str(uuid.uuid4()) for _ in range(3))
    c.handle(booked(first, appt))
    c.handle(status(first, appt, "noshow"))
    c.handle(_merge(first, second))
    c.handle(_merge(second, first))
    assert counters(db, first) == expected_counters("noshow")
    assert db.appointment_facts.find_one({"_id": appt})["patientId"] == first


@pytest.mark.parametrize(("channel", "age", "expected"), [("web", "unknown", 1), ("staff", "40-49", 2)])
def test_replacement_is_scored_again_only_when_its_features_change(
    env: tuple[Any, NoShowConsumer], channel: str, age: str, expected: int
) -> None:
    db, c = env
    pid = str(uuid.uuid4())
    a, b, c_id = (str(uuid.uuid4()) for _ in range(3))
    c.handle(_rescheduled_at(pid, b, c_id, NOW + timedelta(minutes=20), NOW + timedelta(days=7)))
    c.handle(_rescheduled_at(pid, a, b, NOW + timedelta(minutes=10), NOW + timedelta(days=5)))
    assert scored(db, c_id) == 1  # the earlier reschedule brought no new feature
    original = booked(pid, a, channel=channel, age=age)
    c.handle(original)
    c.handle(original)
    assert scored(db, c_id) == expected


@pytest.mark.parametrize("case", ["past", "consent-withdrawn"])
def test_backfill_does_not_score_again(env: tuple[Any, NoShowConsumer], case: str) -> None:
    db, c = env
    pid, a, b = (str(uuid.uuid4()) for _ in range(3))
    new_start = NOW - timedelta(days=1) if case == "past" else NOW + timedelta(days=5)
    c.handle(_rescheduled_at(pid, a, b, NOW, new_start))
    before = scored(db, b)
    if case == "consent-withdrawn":
        c.consent_checker = StaticConsentChecker(allow_all=False)
    c.handle(booked(pid, a, channel="staff", age="40-49"))
    assert db.appointment_facts.find_one({"_id": b})["channel"] == "staff"
    assert scored(db, b) == before


def test_self_merge_is_a_no_op(env: tuple[Any, NoShowConsumer]) -> None:
    db, c = env
    pid, appt = str(uuid.uuid4()), str(uuid.uuid4())
    c.handle(booked(pid, appt))
    c.handle(status(pid, appt, "noshow"))
    c.handle(_merge(pid, pid))
    assert counters(db, pid) == expected_counters("noshow")
    assert db.appointment_facts.find_one({"_id": appt})["patientId"] == pid
    assert db.appointment_state.find_one({"_id": "merged:" + pid}) is None


def test_rescore_after_merge_uses_the_current_history(mongo_uri: str, registry: FileRegistry) -> None:
    src, dst, d0, a, b = (str(uuid.uuid4()) for _ in range(5))
    dst_history = (_booked_at(dst, d0, NOW - timedelta(days=2)), _status_at(dst, d0, "noshow", NOW - timedelta(days=1)))
    e1_a = booked(src, a, channel="staff", age="40-49")
    e3_ab = _rescheduled_at(src, a, b, NOW + timedelta(minutes=10), NOW + timedelta(days=10))

    _, _, got_preds = _replay(mongo_uri, registry, (*dst_history, e3_ab, _merge(src, dst), e1_a))

    assert got_preds[b]["prior_noshow"] == 1
    assert got_preds[b]["is_first_visit"] == 0
    assert (got_preds[b]["channel"], got_preds[b]["age_band"]) == ("staff", "40-49")


def test_late_historical_noshow_reaches_the_replacement(mongo_uri: str, registry: FileRegistry) -> None:
    """X was missed before A was booked; its E5 is delivered only after the reschedule of A."""
    pid, a, b, x = (str(uuid.uuid4()) for _ in range(4))
    e1_x = _booked_at(pid, x, NOW - timedelta(days=2))
    e5_x = _status_at(pid, x, "noshow", NOW - timedelta(days=1))
    e1_a = booked(pid, a, channel="staff", age="40-49")
    e3_ab = _rescheduled_at(pid, a, b, NOW + timedelta(minutes=10), NOW + timedelta(days=10))

    _, _, ref_preds = _replay(mongo_uri, registry, (e1_x, e5_x, e1_a, e3_ab))
    _, _, got_preds = _replay(mongo_uri, registry, (e1_x, e3_ab, e5_x, e1_a))

    assert got_preds[b]["prior_noshow"] == 1
    assert got_preds[b] == ref_preds[b]


@pytest.mark.parametrize("damage", [{"$unset": {"features": ""}}, {"$set": {"features": {}}}], ids=["missing", "empty"])
def test_rescore_does_not_depend_on_the_stored_features(
    env: tuple[Any, NoShowConsumer], damage: dict[str, Any]
) -> None:
    db, c = env
    pid, a, b = (str(uuid.uuid4()) for _ in range(3))
    c.handle(_rescheduled_at(pid, a, b, NOW + timedelta(minutes=10), NOW + timedelta(days=5)))
    complete = set(db.predictions.find_one({"appointmentId": b})["features"])
    db.predictions.update_many({"appointmentId": b}, damage)

    c.handle(booked(pid, a, channel="staff", age="40-49"))

    assert db.appointment_facts.find_one({"_id": a}) is not None
    assert scored(db, b) == 2
    feats = db.predictions.find_one({"appointmentId": b})["features"]
    assert set(feats) == complete
    assert (feats["channel"], feats["age_band"]) == ("staff", "40-49")
