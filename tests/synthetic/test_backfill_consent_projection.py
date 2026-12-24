"""Tests for the consent projection backfill, with in-memory collections: no MongoDB and no network."""

from __future__ import annotations

import copy
import sys
from datetime import datetime
from types import SimpleNamespace
from typing import Any, Self

import pytest

from tools.synthetic import backfill_consent_projection as tool

AT = datetime(2026, 12, 22, 8, 0)


class FakeConsents:
    def __init__(self, docs: list[dict[str, Any]]) -> None:
        self.docs = docs

    def find(self, query: dict[str, Any], fields: dict[str, int]) -> FakeConsents:
        kept = [d for d in self.docs if all(d[k] == v for k, v in query.items())]
        return FakeConsents([{k: d[k] for k, on in fields.items() if on} for d in kept])

    def sort(self, keys: list[tuple[str, int]]) -> list[dict[str, Any]]:
        docs = list(self.docs)
        for key, direction in reversed(keys):
            docs.sort(key=lambda d: d[key], reverse=direction < 0)
        return docs


class FakeProjection:
    def __init__(self, docs: dict[str, dict[str, Any]]) -> None:
        self.docs = copy.deepcopy(docs)
        self.writes = 0

    def find_one(
        self, query: dict[str, Any], _fields: dict[str, int]
    ) -> dict[str, Any] | None:
        return self.docs.get(query["_id"])

    def update_one(
        self, query: dict[str, Any], update: dict[str, Any], upsert: bool = False
    ) -> Any:
        self.writes += 1
        doc = self.docs.get(query["_id"])
        if doc is None:
            if upsert:
                self.docs[query["_id"]] = dict(update["$setOnInsert"])
            return SimpleNamespace(
                upserted_id=query["_id"] if upsert else None, matched_count=0
            )
        if "version" in query and not doc["version"] < query["version"]["$lt"]:
            return SimpleNamespace(upserted_id=None, matched_count=0)
        doc.update(update.get("$set", {}))
        return SimpleNamespace(upserted_id=None, matched_count=1)

    def count_documents(self, query: dict[str, Any]) -> int:
        return sum(all(d[k] == v for k, v in query.items()) for d in self.docs.values())


def consent(
    patient: str, version: int, status: str, purpose: str = "ai-processing"
) -> dict[str, Any]:
    return {
        "_id": f"{patient}-{version}",
        "patientId": patient,
        "purpose": purpose,
        "version": version,
        "status": status,
        "termsVersion": "v1",
        "recordedAt": AT,
    }


def projected(version: int, allowed: bool) -> dict[str, Any]:
    return {
        "aiProcessing": allowed,
        "version": version,
        "termsVersion": "v1",
        "recordedAt": AT,
    }


CLINICAL = [
    consent("p-granted", 1, "granted"),
    consent("p-withdrawn", 1, "granted"),
    consent("p-withdrawn", 2, "withdrawn"),
    consent("p-regranted", 3, "granted"),
    consent("p-regranted", 1, "granted"),
    consent("p-regranted", 2, "withdrawn"),
    consent("p-newer-in-ml", 1, "granted"),
    consent("p-other-purpose", 1, "granted", purpose="research"),
]
ML = {
    "p-withdrawn": projected(1, True),
    "p-newer-in-ml": projected(2, False),
    "p-only-in-ml": projected(1, False),
}


def test_apply_projects_only_the_highest_version_and_keeps_newer_ones() -> None:
    ml = FakeProjection(ML)
    counts = tool.backfill(FakeConsents(CLINICAL), ml, apply=True)
    assert ml.docs == {
        "p-granted": projected(1, True),
        "p-withdrawn": projected(2, False),
        "p-regranted": projected(3, True),
        "p-newer-in-ml": projected(2, False),
        "p-only-in-ml": projected(1, False),
    }
    assert counts == {
        "patients": 4,
        "granted": 3,
        "created": 2,
        "updated": 1,
        "unchanged": 1,
        "ml_allowed": 2,
    }


def test_a_second_run_changes_nothing() -> None:
    ml = FakeProjection(ML)
    tool.backfill(FakeConsents(CLINICAL), ml, apply=True)
    before = copy.deepcopy(ml.docs)
    counts = tool.backfill(FakeConsents(CLINICAL), ml, apply=True)
    assert ml.docs == before
    assert (counts["created"], counts["updated"], counts["unchanged"]) == (0, 0, 4)


class WriteError(Exception):
    """Stands for a pymongo write error, which has a ``code``."""

    def __init__(self, code: int) -> None:
        super().__init__(code)
        self.code = code


class RacingProjection(FakeProjection):
    """The upsert fails with ``code``, after the E13 consumer inserted ``winner``."""

    def __init__(self, winner: dict[str, Any], code: int = 11000) -> None:
        super().__init__({})
        self.winner = winner
        self.code = code

    def update_one(
        self, query: dict[str, Any], update: dict[str, Any], upsert: bool = False
    ) -> Any:
        if upsert:
            self.docs[query["_id"]] = dict(self.winner)
            raise WriteError(self.code)
        return super().update_one(query, update)


@pytest.mark.parametrize(
    "winner, expected, outcome",
    [
        (projected(1, True), projected(2, False), "updated"),
        (projected(3, True), projected(3, True), "unchanged"),
    ],
)
def test_a_concurrent_insert_is_upgraded_only_when_it_is_older(
    winner: dict[str, Any], expected: dict[str, Any], outcome: str
) -> None:
    ml = RacingProjection(winner)
    counts = tool.backfill(
        FakeConsents([consent("p-race", 2, "withdrawn")]), ml, apply=True
    )
    assert ml.docs == {"p-race": expected}
    assert counts["created"] == 0 and counts[outcome] == 1


def test_another_write_error_is_not_hidden() -> None:
    ml = RacingProjection(projected(1, True), code=91)
    with pytest.raises(WriteError):
        tool.backfill(FakeConsents([consent("p", 2, "withdrawn")]), ml, apply=True)


def test_dry_run_is_the_default_and_counts_like_apply_without_writing() -> None:
    ml = FakeProjection(ML)
    counts = tool.backfill(FakeConsents(CLINICAL), ml)
    assert ml.docs == ML and ml.writes == 0
    assert (counts["created"], counts["updated"], counts["unchanged"]) == (2, 1, 1)


class PyMongoError(Exception):
    """Stands for pymongo.errors.PyMongoError."""


def use_driver(monkeypatch: pytest.MonkeyPatch, client: Any) -> None:
    driver = SimpleNamespace(
        MongoClient=client,
        errors=SimpleNamespace(PyMongoError=PyMongoError),
        read_concern=SimpleNamespace(ReadConcern=str),
    )
    monkeypatch.setitem(sys.modules, "pymongo", driver)
    monkeypatch.setenv("CLINICAL_MONGODB_URI", "clinical-uri")
    monkeypatch.setenv("ML_MONGODB_URI", "ml-uri")


@pytest.mark.parametrize("argv, mode", [([], "dry-run"), (["--apply"], "apply")])
def test_the_command_prints_counts_and_no_patient_id(
    argv: list[str],
    mode: str,
    monkeypatch: pytest.MonkeyPatch,
    capsys: pytest.CaptureFixture[str],
) -> None:
    ml = FakeProjection(ML)

    class Client:
        def __init__(self, uri: str) -> None:
            self.uri = uri

        def __enter__(self) -> Self:
            return self

        def __exit__(self, *_: object) -> None:
            return None

        def __getitem__(self, name: str) -> Any:
            assert (self.uri, name) in {("clinical-uri", "clinical"), ("ml-uri", "ml")}
            if name == "ml":
                return {"patient_consents": ml}
            return SimpleNamespace(
                get_collection=lambda _name, read_concern: FakeConsents(CLINICAL)
            )

    use_driver(monkeypatch, Client)
    assert tool.main(argv) == 0
    captured = capsys.readouterr()
    assert f"mode: {mode}" in captured.out
    assert (ml.writes > 0) == (mode == "apply")
    for patient in {d["patientId"] for d in CLINICAL} | set(ML):
        assert patient not in captured.out + captured.err


def test_a_mongodb_error_does_not_show_its_message(
    monkeypatch: pytest.MonkeyPatch, capsys: pytest.CaptureFixture[str]
) -> None:
    def fail(_uri: str) -> None:
        raise PyMongoError("dup key: patient-123 at private-host")

    use_driver(monkeypatch, fail)
    assert tool.main([]) == 1
    err = capsys.readouterr().err
    assert (
        "PyMongoError" in err and "patient-123" not in err and "private-host" not in err
    )


def test_missing_connection_strings_are_refused(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    monkeypatch.delenv("CLINICAL_MONGODB_URI", raising=False)
    monkeypatch.delenv("ML_MONGODB_URI", raising=False)
    assert tool.main([]) == 2
