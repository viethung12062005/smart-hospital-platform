"""Audit resources built from path ids (E11): an id that is not a valid resource id is never copied into a record."""

import uuid

import pytest

from shp_platform import audit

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
