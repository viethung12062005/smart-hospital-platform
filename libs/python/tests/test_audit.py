"""Audit resources built from path ids (E11): an id that is not a valid resource id is never copied into a record."""

import uuid
from typing import Any

import pytest

from shp_platform import audit, events

GOOD = str(uuid.uuid4())


def test_valid_uuid_id_is_kept_in_the_resource() -> None:
    assert audit.path_resource("ExtractionJob", GOOD) == f"ExtractionJob/{GOOD}"


def test_uuid_is_written_in_canonical_form() -> None:
    assert audit.path_resource("Conversation", GOOD.upper()) == f"Conversation/{GOOD}"


@pytest.mark.parametrize("raw", ["not_a_uuid", "a" * 70, "dotted.id", "Robert Smith", ""])
def test_refused_id_is_dropped_and_the_record_still_builds(raw: str) -> None:
    resource = audit.path_resource("ExtractionJob", raw)
    assert resource == "ExtractionJob"
    rec = audit.build(
        service="ai",
        action="read",
        outcome="denied",
        actor_subject="subject-1",
        actor_role="doctor",
        resource=resource,
        reason="not-found",
    )
    assert rec["resource"] == "ExtractionJob"
    assert raw == "" or raw not in str(rec)


def _record(**overrides: object) -> dict[str, Any]:
    args: dict[str, Any] = dict(
        service="ml",
        action="read",
        outcome="success",
        actor_subject="subject-1",
        actor_role="doctor",
        resource="Prediction",
    )
    args.update(overrides)
    return audit.build(**args)


def test_to_event_id_is_the_record_event_id() -> None:
    rec = _record()
    evt = audit.to_event(rec)
    assert evt["id"] == rec["eventId"] == evt["data"]["eventId"]
    assert evt["subject"] == f"Audit/{rec['eventId']}"


def test_to_event_id_is_stable_for_the_same_record() -> None:
    rec = _record()
    assert audit.to_event(rec)["id"] == audit.to_event(rec)["id"]


def test_to_event_refuses_a_record_id_that_is_not_a_uuid() -> None:
    rec = _record()
    rec["eventId"] = "not-a-uuid"
    with pytest.raises(events.EventError):
        audit.to_event(rec)


def test_events_create_without_event_id_still_makes_a_new_id_each_time() -> None:
    rec = _record()
    args = ("ml", audit.EVENT_TYPE, f"Audit/{rec['eventId']}", rec)
    assert events.create(*args)["id"] != events.create(*args)["id"]
