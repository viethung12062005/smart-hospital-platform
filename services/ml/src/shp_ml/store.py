"""Initialize the `ml` MongoDB database at service startup (ML-11; 04 §2.2). Idempotent, safe to re-run.

Same rules as contracts/db/mongo-notification-ml.js (ageBand/channel/outcome validators). `predictions` is a time
series if the infrastructure script created it that way; if the service creates it, it is a regular collection with
a unique (appointmentId, shadow) index.
"""

from typing import Any

from pymongo import ASCENDING, DESCENDING
from pymongo.database import Database
from pymongo.errors import CollectionInvalid

from shp_platform.mongo import ensure_messaging_indexes

PREDICTION_TTL_SECONDS = 400 * 24 * 3600
FACTS_VALIDATOR = {
    "$jsonSchema": {
        "bsonType": "object",
        "required": ["_id", "patientId", "specialty", "channel", "ageBand", "bookedAt", "startAt", "outcome"],
        "properties": {
            "ageBand": {"bsonType": "string", "pattern": "^([0-9]{1,3}-[0-9]{1,3}|unknown)$"},
            "channel": {"enum": ["web", "chatbot", "staff"]},
            "outcome": {"enum": ["pending", "fulfilled", "noshow", "cancelled"]},
            "bookedAt": {"bsonType": "date"},
            "startAt": {"bsonType": "date"},
        },
    }
}
STATE_VALIDATOR = {
    "$jsonSchema": {
        "bsonType": "object",
        "required": ["_id"],
        "properties": {
            "_id": {"bsonType": "string"},
            "booked": {"bsonType": "bool"},
            "patientId": {"bsonType": "string"},
            "outcome": {"enum": ["fulfilled", "noshow", "cancelled"]},
            "outcomeAt": {"bsonType": "date"},
            "version": {"bsonType": ["int", "long"], "minimum": 0},
            "newAppointmentId": {"bsonType": "string"},
        },
    }
}
CONSENTS_VALIDATOR = {
    "$jsonSchema": {
        "bsonType": "object",
        "required": ["_id", "aiProcessing", "version", "termsVersion", "recordedAt"],
        "properties": {
            "_id": {"bsonType": "string"},
            "aiProcessing": {"bsonType": "bool"},
            "version": {"bsonType": ["int", "long"], "minimum": 1},
            "termsVersion": {"bsonType": "string"},
            "recordedAt": {"bsonType": "date"},
        },
    }
}


def ensure_schema(db: Database[dict[str, Any]]) -> None:
    names = set(db.list_collection_names())
    if "appointment_facts" not in names:
        try:
            db.create_collection("appointment_facts", validator=FACTS_VALIDATOR)
        except CollectionInvalid:
            pass
    db.appointment_facts.create_index([("startAt", ASCENDING)])
    db.appointment_facts.create_index([("patientId", ASCENDING), ("startAt", DESCENDING)])
    # one document per appointment, written by both its booking and an early end (consumer.py); created here, not inside
    # the first consumer transaction
    if "appointment_state" not in names:
        try:
            db.create_collection("appointment_state", validator=STATE_VALIDATOR)
        except CollectionInvalid:
            pass
    db.appointment_state.create_index([("patientId", ASCENDING)], sparse=True)
    if "patient_consents" not in names:
        try:
            db.create_collection("patient_consents", validator=CONSENTS_VALIDATOR)
        except CollectionInvalid:
            pass
    db.patient_consents.create_index([("aiProcessing", ASCENDING)])
    if "predictions" not in names:
        try:
            db.create_collection("predictions")
        except CollectionInvalid:
            pass
    info = db.command("listCollections", filter={"name": "predictions"})["cursor"]["firstBatch"]
    timeseries = bool(info and info[0].get("type") == "timeseries")
    db.predictions.create_index([("modelVersion", ASCENDING), ("predictedAt", ASCENDING)])
    db.predictions.create_index([("appointmentId", ASCENDING)])
    if not timeseries:
        db.predictions.create_index(
            [("predictedAt", ASCENDING)], expireAfterSeconds=PREDICTION_TTL_SECONDS, name="ttl_predictedAt"
        )
        db.predictions.create_index(
            [("appointmentId", ASCENDING), ("shadow", ASCENDING), ("modelVersion", ASCENDING)],
            unique=True,
            name="ux_prediction",
        )
    ensure_messaging_indexes(db)
