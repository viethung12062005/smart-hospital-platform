"""Extraction job model, MongoDB indexes, state machine, retry backoff and dead-letter tracking (AI-22; 06 §3)."""

import uuid
from datetime import UTC, datetime, timedelta
from enum import StrEnum
from typing import Any

from prometheus_client import Counter
from pymongo import ASCENDING, DESCENDING, ReturnDocument
from pymongo.client_session import ClientSession
from pymongo.database import Database
from pymongo.errors import DuplicateKeyError

from shp_platform.ids import uuid7

COLLECTION = "extraction_jobs"
EVENT_TYPE = "shp.document.document-uploaded.v1"

# LOINC document types supported by the extraction pipeline (12 §4, 01 §4.10)
DOC_TYPE_LAB_RESULT = "11502-2"
DOC_TYPE_PRESCRIPTION = "57833-6"
DOC_TYPE_REFERRAL = "57133-1"

SUPPORTED_DOC_TYPES: frozenset[str] = frozenset({DOC_TYPE_LAB_RESULT, DOC_TYPE_PRESCRIPTION, DOC_TYPE_REFERRAL})

DOC_TYPE_ALIASES: dict[str, str] = {
    DOC_TYPE_LAB_RESULT: DOC_TYPE_LAB_RESULT,
    "lab_result": DOC_TYPE_LAB_RESULT,
    "lab-result": DOC_TYPE_LAB_RESULT,
    DOC_TYPE_PRESCRIPTION: DOC_TYPE_PRESCRIPTION,
    "prescription": DOC_TYPE_PRESCRIPTION,
    DOC_TYPE_REFERRAL: DOC_TYPE_REFERRAL,
    "referral": DOC_TYPE_REFERRAL,
}


def normalize_doc_type(raw: str | None) -> str | None:
    """Return canonical LOINC docType if supported, else None."""
    if not raw:
        return None
    return DOC_TYPE_ALIASES.get(raw.strip().lower()) or DOC_TYPE_ALIASES.get(raw.strip())


# Backoff schedule in minutes for retries 1, 2, 3 (AC-13.2; 06 §3)
RETRY_BACKOFF_MINUTES: tuple[int, ...] = (1, 5, 15)
MAX_RETRIES: int = len(RETRY_BACKOFF_MINUTES)
DEFAULT_LEASE_SECONDS: int = 300  # 5 minutes lease for active worker stages
DEFAULT_REVIEW_LOCK_SECONDS: int = 120  # 2 minutes TTL for in-flight AI6 review locks
SUGGEST_ACCEPT_THRESHOLD: float = 0.85

EXTRACTION_JOBS_TOTAL = Counter("shp_ai_extraction_jobs_total", "Extraction jobs by outcome", ["status"])
EXTRACTION_DEAD_LETTERS_TOTAL = Counter(
    "shp_ai_extraction_dead_letters_total", "Extraction jobs moved to failed/dead-letter", ["stage"]
)

Doc = dict[str, Any]


class JobStatus(StrEnum):
    QUEUED = "queued"
    OCR_RUNNING = "ocr_running"
    EXTRACTING = "extracting"
    NEEDS_REVIEW = "needs-review"
    REVIEWING = "reviewing"
    ACCEPTED = "accepted"
    REJECTED = "rejected"
    FAILED = "failed"


ACTIVE_WORKER_STATUSES: frozenset[JobStatus] = frozenset({JobStatus.OCR_RUNNING, JobStatus.EXTRACTING})

TRANSITIONS: dict[JobStatus, frozenset[JobStatus]] = {
    JobStatus.QUEUED: frozenset({JobStatus.OCR_RUNNING, JobStatus.FAILED}),
    JobStatus.OCR_RUNNING: frozenset({JobStatus.EXTRACTING, JobStatus.QUEUED, JobStatus.FAILED}),
    JobStatus.EXTRACTING: frozenset({JobStatus.NEEDS_REVIEW, JobStatus.QUEUED, JobStatus.FAILED}),
    JobStatus.NEEDS_REVIEW: frozenset({JobStatus.REVIEWING, JobStatus.ACCEPTED, JobStatus.REJECTED}),
    JobStatus.REVIEWING: frozenset({JobStatus.ACCEPTED, JobStatus.REJECTED, JobStatus.NEEDS_REVIEW}),
    JobStatus.FAILED: frozenset({JobStatus.QUEUED}),
    JobStatus.ACCEPTED: frozenset(),
    JobStatus.REJECTED: frozenset(),
}


class JobNotFoundError(LookupError):
    """Raised when an extraction job ID does not exist."""


class InvalidStateTransitionError(ValueError):
    """Raised when an extraction job state transition is not permitted."""


class StaleLeaseError(RuntimeError):
    """Raised when a worker attempts to mutate a job with a missing or stale lease token."""


def utc_now() -> datetime:
    return datetime.now(UTC)


def ensure_indexes(db: Database[Doc]) -> None:
    """Create extraction_jobs indexes idempotently (06 §3)."""
    col = db[COLLECTION]
    col.create_index(
        [("documentId", ASCENDING), ("documentVersion", ASCENDING)],
        name="ux_extraction_doc_version",
        unique=True,
    )
    col.create_index(
        [("status", ASCENDING), ("nextAttemptAt", ASCENDING)],
        name="ix_extraction_status_next_attempt",
    )
    col.create_index(
        [("status", ASCENDING), ("leaseExpiresAt", ASCENDING)],
        name="ix_extraction_status_lease",
    )
    col.create_index(
        [("patientId", ASCENDING), ("createdAt", DESCENDING)],
        name="ix_extraction_patient_created",
    )


def create_job(
    db: Database[Doc],
    session: ClientSession | None,
    *,
    document_id: str,
    document_version: int,
    patient_id: str,
    doc_type: str,
    content_type: str,
    encounter_id: str | None = None,
    uploaded_by: str | None = None,
    now: datetime | None = None,
) -> str | None:
    """Insert a new queued extraction job; returns None if `(documentId, documentVersion)` already exists."""
    ts = now or utc_now()
    job_id = str(uuid7())
    doc: Doc = {
        "_id": job_id,
        "documentId": document_id,
        "documentVersion": document_version,
        "patientId": patient_id,
        "encounterId": encounter_id,
        "sourceDocType": doc_type,
        "contentType": content_type,
        "uploadedBy": uploaded_by,
        "status": JobStatus.QUEUED.value,
        "attempts": 0,
        "lastError": None,
        "nextAttemptAt": ts,
        "leaseExpiresAt": None,
        "leaseToken": None,
        "ocr": None,
        "classification": None,
        "fields": [],
        "overallConfidence": 0.0,
        "suggestedAccept": False,
        "fallback": None,
        "deadLetter": None,
        "review": None,
        "reviewLock": None,
        "reviewAttempts": 0,
        "createdObservationsByField": {},
        "model": None,
        "provider": None,
        "fallbackLevel": None,
        "tokens": None,
        "costUsd": None,
        "promptVersion": None,
        "createdAt": ts,
        "updatedAt": ts,
    }
    if (
        db[COLLECTION].find_one(
            {"documentId": document_id, "documentVersion": document_version},
            {"_id": 1},
            session=session,
        )
        is not None
    ):
        return None
    try:
        db[COLLECTION].insert_one(doc, session=session)
    except DuplicateKeyError:
        return None
    EXTRACTION_JOBS_TOTAL.labels(status=JobStatus.QUEUED.value).inc()
    return job_id


def get_job(db: Database[Doc], job_id: str) -> Doc | None:
    return db[COLLECTION].find_one({"_id": job_id})


def claim_next_job(
    db: Database[Doc],
    *,
    now: datetime | None = None,
    lease_seconds: int = DEFAULT_LEASE_SECONDS,
) -> Doc | None:
    """Atomically claim the earliest due queued job (or reclaim an expired-lease active job) into `ocr_running`."""
    ts = now or utc_now()
    lease_until = ts + timedelta(seconds=lease_seconds)
    lease_token = uuid.uuid4().hex

    claimed = db[COLLECTION].find_one_and_update(
        {"status": JobStatus.QUEUED.value, "nextAttemptAt": {"$lte": ts}},
        {
            "$set": {
                "status": JobStatus.OCR_RUNNING.value,
                "leaseExpiresAt": lease_until,
                "leaseToken": lease_token,
                "updatedAt": ts,
            }
        },
        sort=[("nextAttemptAt", ASCENDING), ("createdAt", ASCENDING)],
        return_document=ReturnDocument.AFTER,
    )
    if claimed is not None:
        return claimed

    # Reclaim jobs stuck in active stages (ocr_running / extracting) whose worker lease has expired.
    active_stages = [JobStatus.OCR_RUNNING.value, JobStatus.EXTRACTING.value]
    while True:
        stale = db[COLLECTION].find_one(
            {"status": {"$in": active_stages}, "leaseExpiresAt": {"$lte": ts}},
            sort=[("leaseExpiresAt", ASCENDING)],
        )
        if stale is None:
            return None
        stale_id = str(stale["_id"])
        stale_status = JobStatus(stale["status"])
        attempts = int(stale.get("attempts", 0)) + 1
        stage = "ocr" if stale_status == JobStatus.OCR_RUNNING else "extract"
        reason = f"worker lease expired during {stage}"

        if attempts <= MAX_RETRIES:
            reclaim_token = uuid.uuid4().hex
            reclaimed = db[COLLECTION].find_one_and_update(
                {
                    "_id": stale_id,
                    "status": stale_status.value,
                    "leaseExpiresAt": {"$lte": ts},
                },
                {
                    "$set": {
                        "status": JobStatus.OCR_RUNNING.value,
                        "attempts": attempts,
                        "lastError": reason,
                        "leaseExpiresAt": lease_until,
                        "leaseToken": reclaim_token,
                        "updatedAt": ts,
                    }
                },
                return_document=ReturnDocument.AFTER,
            )
            if reclaimed is not None:
                return reclaimed
        else:
            dead = db[COLLECTION].find_one_and_update(
                {
                    "_id": stale_id,
                    "status": stale_status.value,
                    "leaseExpiresAt": {"$lte": ts},
                },
                {
                    "$set": {
                        "status": JobStatus.FAILED.value,
                        "attempts": attempts,
                        "lastError": reason,
                        "nextAttemptAt": None,
                        "leaseExpiresAt": None,
                        "leaseToken": None,
                        "deadLetter": {
                            "stage": stage,
                            "reason": reason,
                            "attempts": attempts,
                            "failedAt": ts,
                        },
                        "updatedAt": ts,
                    }
                },
                return_document=ReturnDocument.AFTER,
            )
            if dead is not None:
                EXTRACTION_JOBS_TOTAL.labels(status=JobStatus.FAILED.value).inc()
                EXTRACTION_DEAD_LETTERS_TOTAL.labels(stage=stage).inc()


def transition_status(
    db: Database[Doc],
    job_id: str,
    from_status: JobStatus,
    to_status: JobStatus,
    *,
    set_fields: Doc | None = None,
    lease_token: str | None = None,
    review_lock_token: str | None = None,
    now: datetime | None = None,
    lease_seconds: int = DEFAULT_LEASE_SECONDS,
) -> Doc:
    """Transition a job between valid states atomically, fencing active worker stages with `lease_token`."""
    if to_status not in TRANSITIONS[from_status]:
        raise InvalidStateTransitionError(f"cannot transition {from_status.value} -> {to_status.value}")
    if from_status in ACTIVE_WORKER_STATUSES and not lease_token:
        raise StaleLeaseError(f"lease_token is required to transition from {from_status.value}")

    ts = now or utc_now()
    update_fields: Doc = {"status": to_status.value, "updatedAt": ts}
    if to_status in ACTIVE_WORKER_STATUSES:
        update_fields["leaseExpiresAt"] = ts + timedelta(seconds=lease_seconds)
        if from_status not in ACTIVE_WORKER_STATUSES:
            update_fields["leaseToken"] = uuid.uuid4().hex
    else:
        update_fields["leaseExpiresAt"] = None
        update_fields["leaseToken"] = None

    if set_fields:
        update_fields.update(set_fields)

    flt: Doc = {"_id": job_id, "status": from_status.value}
    if lease_token is not None:
        flt["leaseToken"] = lease_token
    if review_lock_token is not None:
        flt["reviewLock.token"] = review_lock_token

    updated = db[COLLECTION].find_one_and_update(
        flt,
        {"$set": update_fields},
        return_document=ReturnDocument.AFTER,
    )
    if updated is None:
        existing = db[COLLECTION].find_one({"_id": job_id}, {"status": 1, "leaseToken": 1, "reviewLock": 1})
        if existing is None:
            raise JobNotFoundError(f"extraction job not found: {job_id}")
        if lease_token is not None and existing.get("leaseToken") != lease_token:
            raise StaleLeaseError(f"stale lease token for job {job_id}")
        if review_lock_token is not None:
            current_lock = existing.get("reviewLock")
            current_token = current_lock.get("token") if isinstance(current_lock, dict) else None
            if current_token != review_lock_token:
                raise InvalidStateTransitionError(f"stale review lock token for job {job_id}")
        raise InvalidStateTransitionError(f"expected status {from_status.value}, found {existing.get('status')}")
    EXTRACTION_JOBS_TOTAL.labels(status=to_status.value).inc()
    return updated


def transition_to_extracting(
    db: Database[Doc],
    job_id: str,
    *,
    lease_token: str,
    ocr: Doc,
    now: datetime | None = None,
    lease_seconds: int = DEFAULT_LEASE_SECONDS,
) -> Doc:
    """Atomically transition a leased job from `ocr_running` to `extracting` with OCR metadata."""
    return transition_status(
        db,
        job_id,
        JobStatus.OCR_RUNNING,
        JobStatus.EXTRACTING,
        set_fields={"ocr": ocr},
        lease_token=lease_token,
        now=now,
        lease_seconds=lease_seconds,
    )


def complete_extraction(
    db: Database[Doc],
    job_id: str,
    *,
    lease_token: str,
    set_fields: Doc,
    now: datetime | None = None,
) -> Doc:
    """Atomically transition a leased job from `extracting` to `needs-review` with extraction outputs."""
    return transition_status(
        db,
        job_id,
        JobStatus.EXTRACTING,
        JobStatus.NEEDS_REVIEW,
        set_fields=set_fields,
        lease_token=lease_token,
        now=now,
    )


def record_failure(
    db: Database[Doc],
    job_id: str,
    error: str,
    *,
    stage: str,
    lease_token: str,
    terminal: bool = False,
    now: datetime | None = None,
) -> Doc:
    """Record a step failure under a valid `lease_token`, scheduling 1/5/15m retry or dead-letter `failed`."""
    if not lease_token:
        raise StaleLeaseError(f"lease_token is required to record failure for job {job_id}")
    ts = now or utc_now()
    existing = db[COLLECTION].find_one({"_id": job_id, "leaseToken": lease_token})
    if existing is None:
        if db[COLLECTION].find_one({"_id": job_id}, {"_id": 1}) is None:
            raise JobNotFoundError(f"extraction job not found: {job_id}")
        raise StaleLeaseError(f"stale lease token for job {job_id}")

    current = JobStatus(existing["status"])
    attempts = int(existing.get("attempts", 0)) + 1
    trimmed_error = error[:500]
    is_dead_letter = terminal or attempts > MAX_RETRIES

    if not is_dead_letter:
        delay = timedelta(minutes=RETRY_BACKOFF_MINUTES[attempts - 1])
        target = JobStatus.QUEUED
        set_fields: Doc = {
            "attempts": attempts,
            "lastError": trimmed_error,
            "nextAttemptAt": ts + delay,
        }
    else:
        target = JobStatus.FAILED
        set_fields = {
            "attempts": attempts,
            "lastError": trimmed_error,
            "nextAttemptAt": None,
            "deadLetter": {
                "stage": stage,
                "reason": trimmed_error,
                "attempts": attempts,
                "failedAt": ts,
            },
        }

    updated = transition_status(
        db,
        job_id,
        current,
        target,
        set_fields=set_fields,
        lease_token=lease_token,
        now=ts,
    )
    if is_dead_letter:
        EXTRACTION_DEAD_LETTERS_TOTAL.labels(stage=stage).inc()
    return updated


def acquire_review_lock(
    db: Database[Doc],
    job_id: str,
    *,
    reviewer: str,
    now: datetime | None = None,
    lock_seconds: int = DEFAULT_REVIEW_LOCK_SECONDS,
) -> tuple[Doc, bool]:
    """Atomically acquire `reviewing` lock (or reclaim an expired one), returning `(job, has_prior_attempt)`."""
    ts = now or utc_now()
    lock_doc: Doc = {
        "by": reviewer,
        "at": ts,
        "expiresAt": ts + timedelta(seconds=lock_seconds),
        "token": uuid.uuid4().hex,
    }

    updated = db[COLLECTION].find_one_and_update(
        {"_id": job_id, "status": JobStatus.NEEDS_REVIEW.value},
        {
            "$set": {
                "status": JobStatus.REVIEWING.value,
                "leaseExpiresAt": None,
                "leaseToken": None,
                "reviewLock": lock_doc,
                "updatedAt": ts,
            },
            "$inc": {"reviewAttempts": 1},
        },
        return_document=ReturnDocument.AFTER,
    )
    if updated is not None:
        EXTRACTION_JOBS_TOTAL.labels(status=JobStatus.REVIEWING.value).inc()
        has_prior_attempt = int(updated.get("reviewAttempts", 0)) > 1
        return updated, has_prior_attempt

    reclaimed = db[COLLECTION].find_one_and_update(
        {
            "_id": job_id,
            "status": JobStatus.REVIEWING.value,
            "reviewLock.expiresAt": {"$lte": ts},
        },
        {
            "$set": {
                "reviewLock": lock_doc,
                "updatedAt": ts,
            },
            "$inc": {"reviewAttempts": 1},
        },
        return_document=ReturnDocument.AFTER,
    )
    if reclaimed is not None:
        return reclaimed, True

    existing = db[COLLECTION].find_one({"_id": job_id}, {"status": 1})
    if existing is None:
        raise JobNotFoundError(f"extraction job not found: {job_id}")
    raise InvalidStateTransitionError(f"expected status {JobStatus.NEEDS_REVIEW.value}, found {existing.get('status')}")


def record_created_observation(
    db: Database[Doc],
    job_id: str,
    created_by_field: dict[str, str],
    *,
    lock_token: str | None = None,
    now: datetime | None = None,
) -> None:
    """Persist created Clinical Observation IDs (keyed by field fingerprint) while the job is in `reviewing`."""
    ts = now or utc_now()
    flt: Doc = {"_id": job_id, "status": JobStatus.REVIEWING.value}
    if lock_token is not None:
        flt["reviewLock.token"] = lock_token
    db[COLLECTION].update_one(
        flt,
        {"$set": {"createdObservationsByField": dict(created_by_field), "updatedAt": ts}},
    )


def release_review_lock(
    db: Database[Doc],
    job_id: str,
    *,
    lock_token: str | None = None,
    now: datetime | None = None,
) -> Doc | None:
    """Revert `reviewing` -> `needs-review` on failure while preserving `createdObservationsByField`."""
    ts = now or utc_now()
    if lock_token is not None:
        updated = db[COLLECTION].find_one_and_update(
            {
                "_id": job_id,
                "status": JobStatus.REVIEWING.value,
                "reviewLock.token": lock_token,
            },
            {
                "$set": {
                    "status": JobStatus.NEEDS_REVIEW.value,
                    "reviewLock": None,
                    "updatedAt": ts,
                }
            },
            return_document=ReturnDocument.AFTER,
        )
        if updated is not None:
            EXTRACTION_JOBS_TOTAL.labels(status=JobStatus.NEEDS_REVIEW.value).inc()
        return updated
    return transition_status(
        db,
        job_id,
        JobStatus.REVIEWING,
        JobStatus.NEEDS_REVIEW,
        set_fields={"reviewLock": None},
        now=ts,
    )


def reset_for_retry(db: Database[Doc], job_id: str, *, now: datetime | None = None) -> Doc:
    """Admin retry trigger: move a `failed` job back to `queued` with reset attempts."""
    ts = now or utc_now()
    return transition_status(
        db,
        job_id,
        JobStatus.FAILED,
        JobStatus.QUEUED,
        set_fields={
            "attempts": 0,
            "lastError": None,
            "nextAttemptAt": ts,
            "deadLetter": None,
        },
        now=ts,
    )
