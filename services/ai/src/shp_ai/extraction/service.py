"""Document extraction consumer and end-to-end pipeline (AI-22, AI-23, AI-24; 06 §3 & §5, 12 §4)."""

import json
import logging
import threading
import uuid
from datetime import datetime
from typing import Any

from opentelemetry import trace
from pymongo import MongoClient
from pymongo.client_session import ClientSession
from pymongo.database import Database

from shp_ai import usage, wiring
from shp_ai.blobstore import BlobStoreError
from shp_ai.deps import Deps
from shp_ai.extraction.extractor import TASK, extract_document
from shp_ai.extraction.jobs import (
    EVENT_TYPE,
    Doc,
    InvalidStateTransitionError,
    JobNotFoundError,
    JobStatus,
    StaleLeaseError,
    claim_next_job,
    complete_extraction,
    create_job,
    get_job,
    normalize_doc_type,
    record_failure,
    transition_status,
    transition_to_extracting,
)
from shp_ai.extraction.ocr import (
    DocumentFetcher,
    HttpDocumentFetcher,
    OcrBox,
    OcrEngine,
    OcrError,
    TesseractOcrEngine,
)
from shp_ai.llm_config import DEFAULT, cost_usd
from shp_platform import audit, events, mongo
from shp_platform.bus import Bus, Handler, start_consumer
from shp_platform.errors import ShpError
from shp_platform.events import EventError, Outcome, Result
from shp_platform.service_token import StaticToken

LOG = logging.getLogger("shp.ai.extraction")
CONSENT_EVENT_TYPE = "shp.clinical.consent-changed.v1"


def ingest_document_uploaded(
    client: MongoClient[Doc],
    db: Database[Doc],
    consumer: str,
    raw_event: bytes | str,
    delivery_count: int = 1,
    *,
    tracer: trace.Tracer,
    now: datetime | None = None,
) -> tuple[Result, str | None]:
    """Consume an E8 `document-uploaded` CloudEvent idempotently via Mongo inbox + `extraction_jobs`, in a CONSUMER span
    that continues the producer's trace. The inbox and the job share one Mongo transaction (`mongo.handle_once`), which
    is why this path does not use `events.consume` (its inbox is not in that transaction)."""
    try:
        evt = events.parse(raw_event)
    except EventError as exc:
        return Result(Outcome.DEAD_LETTER, str(exc)), None
    with events.consumer_span(evt, tracer) as span:
        result, job_id = _ingest_valid(client, db, consumer, evt, delivery_count, now=now)
        if result.outcome in (Outcome.RETRY, Outcome.DEAD_LETTER):
            span.set_status(trace.StatusCode.ERROR)
    return result, job_id


def _ingest_valid(
    client: MongoClient[Doc],
    db: Database[Doc],
    consumer: str,
    evt: dict[str, Any],
    delivery_count: int,
    *,
    now: datetime | None,
) -> tuple[Result, str | None]:
    if evt.get("type") != EVENT_TYPE:
        return Result(Outcome.DEAD_LETTER, "unexpected event type"), None

    data = evt["data"]
    canonical_doc_type = normalize_doc_type(str(data.get("type", "")))
    created_id: list[str | None] = [None]

    def _handle(session: ClientSession) -> None:
        if canonical_doc_type is None:
            return
        created_id[0] = create_job(
            db,
            session,
            document_id=str(data["documentId"]),
            document_version=int(data["version"]),
            patient_id=str(data["patientId"]),
            doc_type=canonical_doc_type,
            content_type=str(data["contentType"]),
            encounter_id=str(data["encounterId"]) if data.get("encounterId") else None,
            uploaded_by=str(data["uploadedBy"]) if data.get("uploadedBy") else None,
            now=now,
        )

    try:
        processed = mongo.handle_once(client, db, consumer, evt, _handle)
    except Exception as exc:  # noqa: BLE001
        if delivery_count >= events.MAX_ATTEMPTS:
            return Result(Outcome.DEAD_LETTER, type(exc).__name__), None
        return Result(Outcome.RETRY, type(exc).__name__), None

    if not processed:
        return Result(Outcome.DUPLICATE), None
    return Result(Outcome.PROCESSED), created_id[0]


def ingest_consent_changed(
    client: MongoClient[Doc],
    db: Database[Doc],
    consumer: str,
    raw_event: bytes | str,
    delivery_count: int = 1,
) -> Result:
    """Consume E13 `consent-changed` idempotently: purge cached summaries immediately on withdrawal."""
    try:
        evt = events.parse(raw_event)
    except EventError as exc:
        return Result(Outcome.DEAD_LETTER, str(exc))

    if evt.get("type") != CONSENT_EVENT_TYPE:
        return Result(Outcome.DEAD_LETTER, "unexpected event type")

    data = evt["data"]

    def _handle(session: ClientSession) -> None:
        if data.get("purpose") == "ai-processing" and data.get("status") == "withdrawn":
            db.summary_cache.delete_many({"patientId": str(data["patientId"])}, session=session)

    try:
        processed = mongo.handle_once(client, db, consumer, evt, _handle)
    except Exception as exc:  # noqa: BLE001
        if delivery_count >= events.MAX_ATTEMPTS:
            return Result(Outcome.DEAD_LETTER, type(exc).__name__)
        return Result(Outcome.RETRY, type(exc).__name__)

    return Result(Outcome.PROCESSED if processed else Outcome.DUPLICATE)


def make_consumer_handler(deps: Deps) -> Handler:
    """Build a bus handler for E8 `document-uploaded` and E13 `consent-changed`, traced with the app's tracer."""
    if deps.tracer is None:
        raise RuntimeError("extraction consumer needs the app tracer: build_app sets deps.tracer before startup")
    tracer = deps.tracer

    def _on_message(body: bytes, attempt: int) -> Outcome:
        try:
            evt = events.parse(body)
        except EventError:
            return Outcome.DEAD_LETTER
        if evt.get("type") == CONSENT_EVENT_TYPE:
            return ingest_consent_changed(deps.client, deps.db, deps.settings.consumer_name, body, attempt).outcome
        result, _ = ingest_document_uploaded(
            deps.client, deps.db, deps.settings.consumer_name, body, attempt, tracer=tracer
        )
        return result.outcome

    return _on_message


class ExtractionPipeline:
    """Executes queued extraction jobs: fetch document → OCR → Blob → LLM classify/extract → needs-review."""

    def __init__(
        self,
        deps: Deps,
        fetcher: DocumentFetcher | None = None,
        ocr_engine: OcrEngine | None = None,
    ) -> None:
        self._deps = deps
        tokens = deps.extras.get("service_tokens") or StaticToken()
        self._fetcher: DocumentFetcher = fetcher or HttpDocumentFetcher(deps.settings.document_url, tokens)
        self._ocr: OcrEngine = ocr_engine or TesseractOcrEngine()

    def _run_ocr(self, job: Doc) -> tuple[str, dict[str, Any], list[OcrBox], dict[int, tuple[int, int]]]:
        job_id = str(job["_id"])
        container = self._deps.settings.ocr_container
        boxes_blob_path = f"{job_id}/ocr-boxes.json"
        existing_ocr = job.get("ocr")
        if isinstance(existing_ocr, dict) and isinstance(existing_ocr.get("textBlobPath"), str):
            blob_path = existing_ocr["textBlobPath"]
            cached_text = self._deps.blobs.get(container, blob_path).decode("utf-8")
            cached_boxes: list[OcrBox] = []
            cached_sizes: dict[int, tuple[int, int]] = {}
            try:
                raw_boxes = json.loads(self._deps.blobs.get(container, boxes_blob_path).decode("utf-8"))
                if isinstance(raw_boxes, dict):
                    for b in raw_boxes.get("boxes") or []:
                        bb = b["bbox"]
                        cached_boxes.append(
                            OcrBox(
                                text=str(b["text"]),
                                page=int(b["page"]),
                                bbox=(int(bb[0]), int(bb[1]), int(bb[2]), int(bb[3])),
                                confidence=float(b.get("confidence", 0.0)),
                            )
                        )
                    for k, v in (raw_boxes.get("pageSizes") or {}).items():
                        cached_sizes[int(k)] = (int(v[0]), int(v[1]))
            except (BlobStoreError, KeyError, ValueError, TypeError):
                pass
            return cached_text, dict(existing_ocr), cached_boxes, cached_sizes

        data, fetched_ct = self._fetcher.fetch(str(job["documentId"]))
        content_type = str(job.get("contentType") or fetched_ct)
        ocr_result = self._ocr.extract(data, content_type)
        blob_path = f"{job_id}/ocr.txt"
        self._deps.blobs.put(
            container,
            blob_path,
            ocr_result.text.encode("utf-8"),
            "text/plain; charset=utf-8",
        )
        if ocr_result.boxes:
            serialized = json.dumps(
                {
                    "boxes": [
                        {
                            "text": b.text,
                            "page": b.page,
                            "bbox": list(b.bbox),
                            "confidence": b.confidence,
                        }
                        for b in ocr_result.boxes
                    ],
                    "pageSizes": {str(p): list(sz) for p, sz in ocr_result.page_sizes.items()},
                },
                ensure_ascii=False,
            ).encode("utf-8")
            self._deps.blobs.put(container, boxes_blob_path, serialized, "application/json")
        ocr_meta: dict[str, Any] = {
            "engine": ocr_result.engine,
            "pages": ocr_result.pages,
            "textBlobPath": blob_path,
        }
        return ocr_result.text, ocr_meta, ocr_result.boxes, ocr_result.page_sizes

    def process_job(self, job_id: str, *, lease_token: str | None = None, now: datetime | None = None) -> Doc:
        """Process a single job from `queued` or `ocr_running` through OCR and LLM extraction."""
        db = self._deps.db
        job = get_job(db, job_id)
        if job is None:
            raise JobNotFoundError(f"extraction job not found: {job_id}")

        status = JobStatus(job["status"])
        if status == JobStatus.QUEUED:
            job = transition_status(db, job_id, JobStatus.QUEUED, JobStatus.OCR_RUNNING, now=now)
            active_lease = str(job["leaseToken"])
        elif status == JobStatus.OCR_RUNNING:
            if not lease_token:
                raise StaleLeaseError(f"lease_token is required to process active job {job_id}")
            if job.get("leaseToken") != lease_token:
                raise StaleLeaseError(f"stale lease token for job {job_id}")
            active_lease = lease_token
        else:
            if lease_token is not None and job.get("leaseToken") != lease_token:
                raise StaleLeaseError(f"stale lease token for job {job_id}")
            raise InvalidStateTransitionError(f"cannot process job in status {status.value}")

        denied = self._check_consent(db, job, active_lease, stage="consent-pre-ocr", now=now)
        if denied is not None:
            return denied

        try:
            ocr_text, ocr_meta, ocr_boxes, ocr_page_sizes = self._run_ocr(job)
        except (OcrError, BlobStoreError, KeyError, Exception) as exc:  # noqa: BLE001
            return record_failure(
                db, job_id, str(exc) or type(exc).__name__, stage="ocr", lease_token=active_lease, now=now
            )

        job = transition_to_extracting(db, job_id, lease_token=active_lease, ocr=ocr_meta, now=now)

        denied = self._check_consent(db, job, active_lease, stage="consent-pre-extract", now=now)
        if denied is not None:
            return denied

        try:
            output = extract_document(
                self._deps.router,
                ocr_text,
                source_doc_type=job.get("sourceDocType"),
                ocr_boxes=ocr_boxes,
                ocr_page_sizes=ocr_page_sizes,
            )
            llm_cfg = self._deps.extras.get("llm_config", DEFAULT)
            for attempt in output.attempts:
                attempt_cost = cost_usd(llm_cfg, attempt.provider, attempt.tokens_in, attempt.tokens_out)
                usage.record(db, TASK, attempt, attempt_cost, "system")

            set_fields: Doc = {
                "classification": output.classification,
                "fields": output.fields,
                "overallConfidence": output.overall_confidence,
                "suggestedAccept": output.suggested_accept,
                "fallback": output.fallback,
                "promptVersion": output.prompt_version,
            }
            if output.router is not None and output.router.answered:
                total_cost = cost_usd(
                    llm_cfg, output.router.provider, output.router.tokens_in, output.router.tokens_out
                )
                set_fields.update(
                    {
                        "model": output.router.model,
                        "provider": output.router.provider,
                        "fallbackLevel": output.router.fallback_level,
                        "tokens": {"in": output.router.tokens_in, "out": output.router.tokens_out},
                        "costUsd": total_cost,
                    }
                )
            return complete_extraction(db, job_id, lease_token=active_lease, set_fields=set_fields, now=now)
        except StaleLeaseError:
            raise
        except Exception as exc:  # noqa: BLE001
            return record_failure(
                db, job_id, str(exc) or type(exc).__name__, stage="extract", lease_token=active_lease, now=now
            )

    def _check_consent(
        self, db: Database[Doc], job: Doc, lease_token: str, *, stage: str, now: datetime | None
    ) -> Doc | None:
        """Fail-closed AI-processing consent gate for extraction jobs (AC-CS.1)."""
        job_id = str(job["_id"])
        pid = str(job["patientId"])
        try:
            consented = self._deps.directory.has_ai_consent(pid)
        except (ShpError, Exception) as exc:  # noqa: BLE001
            self._audit_consent_refusal(pid, outcome="error", reason="consent-check-unavailable")
            return record_failure(
                db,
                job_id,
                f"consent-check-unavailable:{type(exc).__name__}",
                stage=stage,
                lease_token=lease_token,
                now=now,
            )
        if not consented:
            self._audit_consent_refusal(pid, outcome="denied", reason="consent-required")
            return record_failure(
                db,
                job_id,
                "consent-required",
                stage=stage,
                lease_token=lease_token,
                terminal=True,
                now=now,
            )
        return None

    def _audit_consent_refusal(self, patient_id: str, *, outcome: str, reason: str) -> None:
        try:
            pid_uuid: uuid.UUID | None = uuid.UUID(patient_id)
        except ValueError:
            pid_uuid = None
        rec = audit.build(
            service="ai",
            action="ai-query",
            outcome=outcome,
            actor_subject="svc-ai",
            actor_role="system",
            resource=f"Patient/{patient_id}",
            patient_id=pid_uuid,
            purpose_of_use="HOPERAT",
            reason=reason,
        )
        evt = events.create("ai", audit.EVENT_TYPE, f"Patient/{patient_id}", rec)
        with self._deps.client.start_session() as s:
            with s.start_transaction():
                mongo.add_to_outbox(self._deps.db, s, evt)

    def process_next_job(self, *, now: datetime | None = None) -> Doc | None:
        """Claim the earliest due queued job and run it through the pipeline."""
        claimed = claim_next_job(self._deps.db, now=now)
        if claimed is None:
            return None
        return self.process_job(str(claimed["_id"]), lease_token=str(claimed["leaseToken"]), now=now)


def start_extraction_consumer(deps: Deps, bus: Bus, stop: threading.Event) -> None:  # pragma: no cover
    """Register the E8 document-uploaded and E13 consent-changed consumer and background extraction worker."""
    start_consumer(
        bus,
        deps.settings.consumer_name,
        [EVENT_TYPE, CONSENT_EVENT_TYPE],
        make_consumer_handler(deps),
        stop,
    )
    pipeline = ExtractionPipeline(deps)

    def _worker() -> None:
        while not stop.wait(2.0):
            try:
                while not stop.is_set() and pipeline.process_next_job() is not None:
                    pass
            except Exception as exc:  # noqa: BLE001
                LOG.warning("extraction worker iteration failed: %s", type(exc).__name__)

    threading.Thread(target=_worker, name="extraction-worker", daemon=True).start()


wiring.STARTERS.append(start_extraction_consumer)
