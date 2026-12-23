"""Backfill the consent projection ``ml.patient_consents`` from ``clinical.consents`` (AC-CS.1, E13).

An E13 event published before the ``ml`` queue is bound never reaches ``ml``, so the training export
leaves that patient out, or keeps a patient who has withdrawn. This tool projects the highest
AI-processing consent version of each patient, with the same document shape as the E13 consumer.

- Dry-run by default; ``--apply`` writes.
- Idempotent: a projection with the same or a newer version is never overwritten, also when the
  E13 consumer writes at the same time.
- A patient without a consent record is never added.
- Prints counts only, never patient ids. Errors show the error type only, because a MongoDB error
  message can contain a document id or a host name.

Connection strings come from the environment: ``CLINICAL_MONGODB_URI`` (read access is enough) and
``ML_MONGODB_URI``.
"""

from __future__ import annotations

import argparse
import importlib
import os
import sys
from collections.abc import Iterator
from typing import Any

PURPOSE_AI = "ai-processing"
DUPLICATE_KEY = 11000
FIELDS = {
    "_id": 0,
    "patientId": 1,
    "version": 1,
    "status": 1,
    "termsVersion": 1,
    "recordedAt": 1,
}


def latest_consents(consents: Any) -> Iterator[dict[str, Any]]:
    """Yield the highest AI-processing consent version of each patient."""
    previous = None
    for doc in consents.find({"purpose": PURPOSE_AI}, FIELDS).sort(
        [("patientId", 1), ("version", -1)]
    ):
        if doc["patientId"] != previous:
            previous = doc["patientId"]
            yield doc


def _write(projection: Any, patient_id: str, fields: dict[str, Any]) -> str:
    """Create the projection or replace an older one; the version check is part of the update filter."""
    try:
        created = projection.update_one(
            {"_id": patient_id}, {"$setOnInsert": fields}, upsert=True
        )
        if created.upserted_id is not None:
            return "created"
    except Exception as exc:
        # DuplicateKeyError: the E13 consumer inserted this patient at the same time. The driver is
        # not imported here, so check the code.
        if getattr(exc, "code", None) != DUPLICATE_KEY:
            raise
    updated = projection.update_one(
        {"_id": patient_id, "version": {"$lt": fields["version"]}}, {"$set": fields}
    )
    return "updated" if updated.matched_count else "unchanged"


def _plan(projection: Any, patient_id: str, fields: dict[str, Any]) -> str:
    existing = projection.find_one({"_id": patient_id}, {"version": 1})
    if existing is None:
        return "created"
    return "updated" if existing["version"] < fields["version"] else "unchanged"


def backfill(consents: Any, projection: Any, *, apply: bool = False) -> dict[str, int]:
    """Project the latest consents and return counts; writes only with ``apply``."""
    counts = {"patients": 0, "granted": 0, "created": 0, "updated": 0, "unchanged": 0}
    step = _write if apply else _plan
    for doc in latest_consents(consents):
        granted = doc["status"] == "granted"
        fields = {
            "aiProcessing": granted,
            "version": int(doc["version"]),
            "termsVersion": doc["termsVersion"],
            "recordedAt": doc["recordedAt"],
        }
        counts["patients"] += 1
        counts["granted"] += granted
        counts[step(projection, doc["patientId"], fields)] += 1
    counts["ml_allowed"] = projection.count_documents({"aiProcessing": True})
    return counts


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(
        description="Backfill ml.patient_consents from clinical.consents (dry-run by default)."
    )
    parser.add_argument(
        "--apply",
        action="store_true",
        help="Write the changes; without it nothing is written.",
    )
    args = parser.parse_args(argv)

    clinical_uri = os.environ.get("CLINICAL_MONGODB_URI")
    ml_uri = os.environ.get("ML_MONGODB_URI")
    if not clinical_uri or not ml_uri:
        print(
            "ERROR: set CLINICAL_MONGODB_URI and ML_MONGODB_URI in the environment.",
            file=sys.stderr,
        )
        return 2

    # Only this command needs the driver; the lint, type check and tests of tools/synthetic run without it.
    pymongo = importlib.import_module("pymongo")
    try:
        with (
            pymongo.MongoClient(clinical_uri) as clinical,
            pymongo.MongoClient(ml_uri) as ml,
        ):
            majority = pymongo.read_concern.ReadConcern("majority")
            consents = clinical["clinical"].get_collection(
                "consents", read_concern=majority
            )
            counts = backfill(consents, ml["ml"]["patient_consents"], apply=args.apply)
    except (pymongo.errors.PyMongoError, ValueError) as exc:
        print(f"ERROR: MongoDB access failed ({type(exc).__name__}).", file=sys.stderr)
        return 1

    prefix = "" if args.apply else "would be "
    print("mode: " + ("apply" if args.apply else "dry-run, nothing written"))
    print(f"patients with a consent record in clinical: {counts['patients']}")
    print(f"latest version granted in clinical: {counts['granted']}")
    print(f"{prefix}created in ml: {counts['created']}")
    print(f"{prefix}updated in ml: {counts['updated']}")
    print(f"already current in ml: {counts['unchanged']}")
    print(f"aiProcessing true in ml now: {counts['ml_allowed']}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
