"""Tests for document extraction job model, E8 consumer, OCR + Blob storage, and LLM extraction (AI-22..24)."""

import io
import json
import subprocess
import uuid
from collections.abc import Callable
from datetime import UTC, datetime, timedelta
from typing import Any
from unittest.mock import patch

import httpx
import pytest
from opentelemetry.sdk.trace import TracerProvider
from pypdf import PdfWriter

from shp_ai import features, wiring  # noqa: F401
from shp_ai.deps import Deps
from shp_ai.extraction import (
    COLLECTION,
    DOC_TYPE_LAB_RESULT,
    DOC_TYPE_PRESCRIPTION,
    DOC_TYPE_REFERRAL,
    EVENT_TYPE,
    ExtractionPipeline,
    FakeDocumentFetcher,
    FakeOcrEngine,
    HttpDocumentFetcher,
    InvalidStateTransitionError,
    JobStatus,
    OcrBox,
    OcrError,
    OcrResult,
    StaleLeaseError,
    TesseractOcrEngine,
    claim_next_job,
    complete_extraction,
    get_job,
    ingest_document_uploaded,
    parse_tesseract_tsv,
    record_failure,
    reset_for_retry,
    start_extraction_consumer,
    transition_status,
    transition_to_extracting,
    validate_extraction,
)
from shp_platform import events
from shp_platform.events import Outcome
from shp_platform.llm import FakeProvider
from shp_platform.service_token import StaticToken
from tests.conftest import fake_providers

TRACER = TracerProvider().get_tracer("shp.ai")


def _uploaded_event(
    *,
    document_id: str | None = None,
    version: int = 1,
    patient_id: str | None = None,
    doc_type: str = DOC_TYPE_LAB_RESULT,
    content_type: str = "image/png",
    encounter_id: str | None = None,
) -> bytes:
    doc_id = document_id or str(uuid.uuid4())
    pat_id = patient_id or str(uuid.uuid4())
    data: dict[str, Any] = {
        "documentId": doc_id,
        "version": version,
        "patientId": pat_id,
        "type": doc_type,
        "contentType": content_type,
        "size": 1024,
        "uploadedBy": "dr-cardio",
        "availableAt": "2026-12-01T08:00:00Z",
    }
    if encounter_id:
        data["encounterId"] = encounter_id
    evt = events.create("document", EVENT_TYPE, f"Document/{doc_id}", data)
    return json.dumps(evt).encode("utf-8")


def _sample_pdf_bytes() -> bytes:
    """Create a minimal valid single-page PDF containing extractable text."""
    writer = PdfWriter()
    page = writer.add_blank_page(width=200, height=200)
    # Attach a simple content stream with Helvetica font and text "Glucose 6.8 mmol/L"
    from pypdf.generic import DecodedStreamObject, DictionaryObject, NameObject

    font = DictionaryObject(
        {
            NameObject("/Type"): NameObject("/Font"),
            NameObject("/Subtype"): NameObject("/Type1"),
            NameObject("/BaseFont"): NameObject("/Helvetica"),
        }
    )
    font_ref = writer._add_object(font)
    page[NameObject("/Resources")] = DictionaryObject(
        {NameObject("/Font"): DictionaryObject({NameObject("/F1"): font_ref})}
    )
    stream = DecodedStreamObject()
    stream.set_data(b"BT /F1 12 Tf 10 100 Td (Glucose 6.8 mmol/L) Tj ET")
    page[NameObject("/Contents")] = writer._add_object(stream)
    buf = io.BytesIO()
    writer.write(buf)
    return buf.getvalue()


# ---------------------------------------------------------------------------
# AI-22: Job model, unique index, E8 consumer idempotency, state machine, retry
# ---------------------------------------------------------------------------


def test_consumer_registration_and_indexes(make_deps: Callable[..., Deps]) -> None:
    deps = make_deps()
    assert start_extraction_consumer in wiring.STARTERS
    indexes = deps.db[COLLECTION].index_information()
    assert "ux_extraction_doc_version" in indexes
    assert indexes["ux_extraction_doc_version"]["unique"] is True
    assert "ix_extraction_status_next_attempt" in indexes
    assert "ix_extraction_patient_created" in indexes


def test_document_uploaded_idempotency_and_unique_doc_version(make_deps: Callable[..., Deps]) -> None:
    deps = make_deps()
    doc_id = str(uuid.uuid4())
    pat_id = str(uuid.uuid4())
    raw = _uploaded_event(document_id=doc_id, version=1, patient_id=pat_id, doc_type=DOC_TYPE_LAB_RESULT)

    res1, job_id1 = ingest_document_uploaded(deps.client, deps.db, "ai", raw, tracer=TRACER)
    assert res1.outcome is Outcome.PROCESSED
    assert job_id1 is not None

    # Exact duplicate event ID -> inbox blocks it
    res2, job_id2 = ingest_document_uploaded(deps.client, deps.db, "ai", raw, tracer=TRACER)
    assert res2.outcome is Outcome.DUPLICATE
    assert job_id2 is None

    # Different event ID, same (documentId, documentVersion) -> unique constraint prevents duplicate job
    raw_same_ver = _uploaded_event(document_id=doc_id, version=1, patient_id=pat_id, doc_type=DOC_TYPE_LAB_RESULT)
    res3, job_id3 = ingest_document_uploaded(deps.client, deps.db, "ai", raw_same_ver, tracer=TRACER)
    assert res3.outcome is Outcome.PROCESSED
    assert job_id3 is None
    assert deps.db[COLLECTION].count_documents({"documentId": doc_id, "documentVersion": 1}) == 1

    # New document version -> creates a new job
    raw_v2 = _uploaded_event(document_id=doc_id, version=2, patient_id=pat_id, doc_type=DOC_TYPE_LAB_RESULT)
    res4, job_id4 = ingest_document_uploaded(deps.client, deps.db, "ai", raw_v2, tracer=TRACER)
    assert res4.outcome is Outcome.PROCESSED
    assert job_id4 is not None and job_id4 != job_id1
    assert deps.db[COLLECTION].count_documents({"documentId": doc_id}) == 2


def test_consumer_dead_letters_invalid_event_and_skips_unsupported_doc_type(make_deps: Callable[..., Deps]) -> None:
    deps = make_deps()
    bad_res, bad_id = ingest_document_uploaded(deps.client, deps.db, "ai", b"not-json", tracer=TRACER)
    assert bad_res.outcome is Outcome.DEAD_LETTER
    assert bad_id is None

    unsupported = _uploaded_event(doc_type="99999-9")
    skip_res, skip_id = ingest_document_uploaded(deps.client, deps.db, "ai", unsupported, tracer=TRACER)
    assert skip_res.outcome is Outcome.PROCESSED
    assert skip_id is None
    assert deps.db[COLLECTION].count_documents({}) == 0


def test_state_transitions_and_retry_backoff_to_failed_and_admin_reset(make_deps: Callable[..., Deps]) -> None:
    deps = make_deps()
    t0 = datetime(2026, 12, 1, 10, 0, 0, tzinfo=UTC)
    raw = _uploaded_event(doc_type=DOC_TYPE_LAB_RESULT)
    _, job_id = ingest_document_uploaded(deps.client, deps.db, "ai", raw, tracer=TRACER, now=t0)
    assert job_id is not None

    # Invalid transition: queued -> needs-review is forbidden
    with pytest.raises(InvalidStateTransitionError):
        transition_status(deps.db, job_id, JobStatus.QUEUED, JobStatus.NEEDS_REVIEW, now=t0)

    # Retry 1: 1 minute backoff
    claimed = claim_next_job(deps.db, now=t0)
    assert claimed is not None and claimed["status"] == JobStatus.OCR_RUNNING.value
    j1 = record_failure(
        deps.db, job_id, "transient ocr timeout", stage="ocr", lease_token=claimed["leaseToken"], now=t0
    )
    assert j1["status"] == JobStatus.QUEUED.value
    assert j1["attempts"] == 1
    assert j1["nextAttemptAt"] == t0 + timedelta(minutes=1)
    assert claim_next_job(deps.db, now=t0 + timedelta(seconds=59)) is None

    # Retry 2: 5 minute backoff
    t1 = t0 + timedelta(minutes=1)
    c2 = claim_next_job(deps.db, now=t1)
    assert c2 is not None
    j2 = record_failure(deps.db, job_id, "transient ocr timeout 2", stage="ocr", lease_token=c2["leaseToken"], now=t1)
    assert j2["status"] == JobStatus.QUEUED.value
    assert j2["attempts"] == 2
    assert j2["nextAttemptAt"] == t1 + timedelta(minutes=5)

    # Retry 3: 15 minute backoff
    t2 = t1 + timedelta(minutes=5)
    c3 = claim_next_job(deps.db, now=t2)
    assert c3 is not None
    j3 = record_failure(deps.db, job_id, "transient ocr timeout 3", stage="ocr", lease_token=c3["leaseToken"], now=t2)
    assert j3["status"] == JobStatus.QUEUED.value
    assert j3["attempts"] == 3
    assert j3["nextAttemptAt"] == t2 + timedelta(minutes=15)

    # Attempt 4 fails -> failed + deadLetter
    t3 = t2 + timedelta(minutes=15)
    c4 = claim_next_job(deps.db, now=t3)
    assert c4 is not None
    j4 = record_failure(deps.db, job_id, "permanent ocr error", stage="ocr", lease_token=c4["leaseToken"], now=t3)
    assert j4["status"] == JobStatus.FAILED.value
    assert j4["attempts"] == 4
    assert j4["nextAttemptAt"] is None
    assert j4["deadLetter"]["stage"] == "ocr"
    assert j4["deadLetter"]["attempts"] == 4
    assert j4["deadLetter"]["reason"] == "permanent ocr error"

    # Admin retry resets back to queued
    t4 = t3 + timedelta(minutes=1)
    reset = reset_for_retry(deps.db, job_id, now=t4)
    assert reset["status"] == JobStatus.QUEUED.value
    assert reset["attempts"] == 0
    assert reset["deadLetter"] is None
    assert reset["lastError"] is None
    assert reset["nextAttemptAt"] == t4


# ---------------------------------------------------------------------------
# AI-23: OCR step (Tesseract TSV, pypdf fallback, HTTP fetcher, Blob storage)
# ---------------------------------------------------------------------------


def test_tesseract_tsv_parser_and_engine() -> None:
    tsv = (
        "level\tpage_num\tblock_num\tpar_num\tline_num\tword_num\tleft\ttop\twidth\theight\tconf\ttext\n"
        "5\t1\t1\t1\t1\t1\t10\t20\t50\t12\t95\tGlucose\n"
        "5\t1\t1\t1\t1\t2\t65\t20\t30\t12\t92\t6.8\n"
        "5\t1\t1\t1\t1\t3\t100\t20\t45\t12\t94\tmmol/L\n"
    )
    parsed = parse_tesseract_tsv(tsv)
    assert parsed.engine == "tesseract"
    assert parsed.pages == 1
    assert parsed.text == "Glucose 6.8 mmol/L"
    assert len(parsed.boxes) == 3
    assert parsed.boxes[0].bbox == (10, 20, 50, 12)
    assert parsed.boxes[0].confidence == pytest.approx(0.95)

    completed = subprocess.CompletedProcess(args=["tesseract"], returncode=0, stdout=tsv, stderr="")
    with patch("shp_ai.extraction.ocr.subprocess.run", return_value=completed):
        engine = TesseractOcrEngine()
        res = engine.extract(b"fake-png-bytes", "image/png")
    assert res.text == "Glucose 6.8 mmol/L"
    assert res.pages == 1


def test_tesseract_falls_back_to_pypdf_for_text_pdf_and_raises_on_image_error() -> None:
    pdf_bytes = _sample_pdf_bytes()
    with patch("shp_ai.extraction.ocr.subprocess.run", side_effect=FileNotFoundError("tesseract")):
        engine = TesseractOcrEngine()
        res = engine.extract(pdf_bytes, "application/pdf")
        assert res.engine == "pypdf"
        assert res.pages == 1
        assert "Glucose 6.8 mmol/L" in res.text

        with pytest.raises(OcrError, match="tesseract binary not found"):
            engine.extract(b"not-a-pdf", "image/png")


def test_http_document_fetcher_calls_d9_and_downloads_blob() -> None:
    seen: list[tuple[str, str, str | None]] = []

    def handler(req: httpx.Request) -> httpx.Response:
        seen.append((req.method, str(req.url), req.headers.get("authorization")))
        if req.url.path == "/internal/v1/documents/doc-123/read-url":
            return httpx.Response(200, json={"url": "https://blob.example/signed/doc-123?sig=secret"})
        if str(req.url) == "https://blob.example/signed/doc-123?sig=secret":
            return httpx.Response(200, content=b"PDF-DATA", headers={"content-type": "application/pdf"})
        return httpx.Response(404)

    client = httpx.Client(transport=httpx.MockTransport(handler))
    fetcher = HttpDocumentFetcher("http://document:8080", StaticToken("svc-token"), http=client)
    data, ct = fetcher.fetch("doc-123")
    assert data == b"PDF-DATA"
    assert ct == "application/pdf"
    assert seen[0] == ("POST", "http://document:8080/internal/v1/documents/doc-123/read-url", "Bearer svc-token")
    assert seen[1] == ("GET", "https://blob.example/signed/doc-123?sig=secret", None)


def test_pipeline_stores_ocr_text_in_blob_and_retries_on_ocr_failure(make_deps: Callable[..., Deps]) -> None:
    llm_reply = json.dumps(
        {
            "classification": {"docType": DOC_TYPE_LAB_RESULT, "category": "lab_result", "confidence": 0.96},
            "fields": [
                {
                    "name": "glucose",
                    "value": 6.8,
                    "unit": "mmol/L",
                    "confidence": 0.93,
                    "page": 1,
                    "bbox": [10, 20, 80, 14],
                }
            ],
        }
    )
    deps = make_deps(providers=fake_providers(deepseek=FakeProvider("deepseek", reply=lambda _m: llm_reply)))
    doc_id = str(uuid.uuid4())
    t0 = datetime(2026, 12, 1, 12, 0, 0, tzinfo=UTC)
    _, job_id = ingest_document_uploaded(
        deps.client,
        deps.db,
        "ai",
        _uploaded_event(document_id=doc_id, doc_type=DOC_TYPE_LAB_RESULT),
        now=t0,
        tracer=TRACER,
    )
    assert job_id is not None

    fetcher = FakeDocumentFetcher({doc_id: (b"Glucose 6.8 mmol/L", "image/png")})
    # Fail OCR once, then succeed on retry
    ocr = FakeOcrEngine(
        result=OcrResult(engine="tesseract", pages=1, text="Glucose 6.8 mmol/L"),
        error="temporary tesseract crash",
        fail_times=1,
    )
    pipeline = ExtractionPipeline(deps, fetcher=fetcher, ocr_engine=ocr)

    # First attempt fails OCR -> queued with +1m backoff
    after_fail = pipeline.process_next_job(now=t0)
    assert after_fail is not None
    assert after_fail["status"] == JobStatus.QUEUED.value
    assert after_fail["attempts"] == 1
    assert after_fail["nextAttemptAt"] == t0 + timedelta(minutes=1)

    # Second attempt at t0 + 1m succeeds -> OCR text stored in Blob, only metadata in Mongo
    after_ok = pipeline.process_next_job(now=t0 + timedelta(minutes=1))
    assert after_ok is not None
    assert after_ok["status"] == JobStatus.NEEDS_REVIEW.value
    assert after_ok["ocr"] == {"engine": "tesseract", "pages": 1, "textBlobPath": f"{job_id}/ocr.txt"}
    assert "text" not in after_ok["ocr"]
    stored_blob = deps.blobs.get(deps.settings.ocr_container, f"{job_id}/ocr.txt")
    assert stored_blob.decode("utf-8") == "Glucose 6.8 mmol/L"


# ---------------------------------------------------------------------------
# AI-24: Validator, confidence, 0.85 threshold, and human-review fallback
# ---------------------------------------------------------------------------


def test_validator_plausibility_and_confidence_rules() -> None:
    # Lab result: valid values above threshold
    lab_ok = validate_extraction(
        DOC_TYPE_LAB_RESULT,
        [
            {"name": "glucose", "value": 6.8, "unit": "mmol/L", "confidence": 0.93, "page": 1, "bbox": [1, 2, 3, 4]},
            {"name": "hba1c", "value": 6.4, "unit": "%", "confidence": 0.88, "page": 1, "bbox": None},
            {"name": "hemoglobin", "value": 13.5, "unit": "g/dL", "confidence": 0.91, "page": 1},
            {"name": "systolic_bp", "value": 125, "unit": "mmHg", "confidence": 0.90, "page": 1},
            {"name": "creatinine", "value": 82, "unit": "umol/L", "confidence": 0.86, "page": 1},
        ],
    )
    assert lab_ok.overall_confidence == pytest.approx(0.86)
    assert lab_ok.suggested_accept is True
    assert lab_ok.errors == []

    # Lab result: confidence below 0.85 -> suggestedAccept False
    lab_low = validate_extraction(
        DOC_TYPE_LAB_RESULT,
        [
            {"name": "glucose", "value": 120, "unit": "mg/dL", "confidence": 0.92},
            {"name": "hba1c", "value": 7.1, "unit": "%", "confidence": 0.84},
        ],
    )
    assert lab_low.overall_confidence == pytest.approx(0.84)
    assert lab_low.suggested_accept is False

    # Lab result: implausible value -> overallConfidence 0.0
    lab_bad = validate_extraction(
        DOC_TYPE_LAB_RESULT,
        [{"name": "glucose", "value": 5000, "unit": "mmol/L", "confidence": 0.99}],
    )
    assert lab_bad.overall_confidence == 0.0
    assert lab_bad.suggested_accept is False
    assert lab_bad.errors

    # Prescription: min of required fields, and 0.0 if a required field is missing
    rx_ok = validate_extraction(
        DOC_TYPE_PRESCRIPTION,
        [
            {"name": "medication_name", "value": "Metformin", "unit": None, "confidence": 0.95},
            {"name": "dosage", "value": "500 mg", "unit": None, "confidence": 0.90},
            {"name": "frequency", "value": "twice daily", "unit": None, "confidence": 0.87},
            {"name": "duration", "value": "30 days", "unit": None, "confidence": 0.50},
        ],
    )
    assert rx_ok.overall_confidence == pytest.approx(0.87)
    assert rx_ok.suggested_accept is True

    rx_missing = validate_extraction(
        DOC_TYPE_PRESCRIPTION,
        [
            {"name": "medication_name", "value": "Metformin", "unit": None, "confidence": 0.95},
            {"name": "dosage", "value": "500 mg", "unit": None, "confidence": 0.92},
        ],
    )
    assert rx_missing.overall_confidence == 0.0
    assert rx_missing.suggested_accept is False
    assert any("frequency" in e for e in rx_missing.errors)

    # Referral: required specialty + reason
    ref_ok = validate_extraction(
        DOC_TYPE_REFERRAL,
        [
            {"name": "specialty", "value": "Cardiology", "unit": None, "confidence": 0.91},
            {"name": "reason", "value": "Chest pain on exertion", "unit": None, "confidence": 0.85},
            {"name": "urgency", "value": "urgent", "unit": None, "confidence": 0.70},
        ],
    )
    assert ref_ok.overall_confidence == pytest.approx(0.85)
    assert ref_ok.suggested_accept is True


def test_pipeline_llm_exhausted_falls_back_to_human_review(make_deps: Callable[..., Deps]) -> None:
    failing_deepseek = FakeProvider("deepseek", failures=["timeout"])
    failing_gemini = FakeProvider("gemini", failures=["rate-limited"])
    deps = make_deps(providers=fake_providers(deepseek=failing_deepseek, gemini=failing_gemini))

    doc_id = str(uuid.uuid4())
    _, job_id = ingest_document_uploaded(
        deps.client, deps.db, "ai", _uploaded_event(document_id=doc_id, doc_type=DOC_TYPE_REFERRAL), tracer=TRACER
    )
    assert job_id is not None

    fetcher = FakeDocumentFetcher({doc_id: (b"Refer to Cardiology for chest pain", "image/png")})
    ocr = FakeOcrEngine(result=OcrResult(engine="tesseract", pages=1, text="Refer to Cardiology for chest pain"))
    pipeline = ExtractionPipeline(deps, fetcher=fetcher, ocr_engine=ocr)

    done = pipeline.process_job(job_id)
    assert done["status"] == JobStatus.NEEDS_REVIEW.value
    assert done["overallConfidence"] == 0.0
    assert done["suggestedAccept"] is False
    assert done["fallback"] == "human-review"
    assert done["fields"] == []
    assert done["classification"]["docType"] == DOC_TYPE_REFERRAL

    # Verify persisted state matches
    persisted = get_job(deps.db, job_id)
    assert persisted is not None
    assert persisted["fallback"] == "human-review"
    assert persisted["status"] == JobStatus.NEEDS_REVIEW.value


# ---------------------------------------------------------------------------
# Regression tests for cross-review w-8a46f6a8 blockers
# ---------------------------------------------------------------------------


def test_stale_lease_recovery_from_ocr_running_and_extracting(make_deps: Callable[..., Deps]) -> None:
    deps = make_deps()
    t0 = datetime(2026, 12, 1, 14, 0, 0, tzinfo=UTC)
    _, job_id = ingest_document_uploaded(deps.client, deps.db, "ai", _uploaded_event(), now=t0, tracer=TRACER)
    assert job_id is not None

    # Worker 1 claims job -> ocr_running with 5-minute lease
    c1 = claim_next_job(deps.db, now=t0, lease_seconds=300)
    assert c1 is not None
    assert c1["status"] == JobStatus.OCR_RUNNING.value
    assert c1["leaseExpiresAt"] == t0 + timedelta(seconds=300)
    # Active lease prevents double-claim
    assert claim_next_job(deps.db, now=t0 + timedelta(seconds=299), lease_seconds=300) is None

    # Worker 1 crashes in ocr_running -> Worker 2 reclaims at lease expiry (attempts=1)
    t1 = t0 + timedelta(seconds=300)
    c2 = claim_next_job(deps.db, now=t1, lease_seconds=300)
    assert c2 is not None
    assert c2["_id"] == job_id
    assert c2["status"] == JobStatus.OCR_RUNNING.value
    assert c2["attempts"] == 1
    assert c2["leaseExpiresAt"] == t1 + timedelta(seconds=300)

    # Worker 2 finishes OCR and transitions to extracting (fresh lease), then crashes
    in_extract = transition_status(
        deps.db,
        job_id,
        JobStatus.OCR_RUNNING,
        JobStatus.EXTRACTING,
        lease_token=c2["leaseToken"],
        now=t1,
        lease_seconds=300,
    )
    assert in_extract["leaseExpiresAt"] == t1 + timedelta(seconds=300)
    assert claim_next_job(deps.db, now=t1 + timedelta(seconds=299), lease_seconds=300) is None

    # Worker 3 reclaims from extracting at lease expiry (attempts=2)
    t2 = t1 + timedelta(seconds=300)
    c3 = claim_next_job(deps.db, now=t2, lease_seconds=300)
    assert c3 is not None
    assert c3["_id"] == job_id
    assert c3["status"] == JobStatus.OCR_RUNNING.value
    assert c3["attempts"] == 2
    assert "extract" in (c3["lastError"] or "")

    # Crash again -> attempts=3 (still within MAX_RETRIES=3)
    t3 = t2 + timedelta(seconds=300)
    c4 = claim_next_job(deps.db, now=t3, lease_seconds=300)
    assert c4 is not None and c4["attempts"] == 3

    # Crash 4th time -> exceeds MAX_RETRIES -> moved to failed + deadLetter, not reclaimed
    t4 = t3 + timedelta(seconds=300)
    assert claim_next_job(deps.db, now=t4, lease_seconds=300) is None
    dead = get_job(deps.db, job_id)
    assert dead is not None
    assert dead["status"] == JobStatus.FAILED.value
    assert dead["attempts"] == 4
    assert dead["leaseExpiresAt"] is None
    assert dead["deadLetter"] is not None
    assert dead["deadLetter"]["stage"] == "ocr"


def test_scanned_pdf_ocr_rasterizes_with_pdftoppm_and_preserves_pages_and_boxes() -> None:
    from pathlib import Path

    # Build a 2-page PDF with empty text layer (simulates scanned image PDF)
    writer = PdfWriter()
    writer.add_blank_page(width=200, height=200)
    writer.add_blank_page(width=200, height=200)
    buf = io.BytesIO()
    writer.write(buf)
    scanned_pdf = buf.getvalue()

    tsv_p1 = (
        "level\tpage_num\tblock_num\tpar_num\tline_num\tword_num\tleft\ttop\twidth\theight\tconf\ttext\n"
        "5\t1\t1\t1\t1\t1\t10\t20\t50\t12\t95\tGlucose\n"
    )
    tsv_p2 = (
        "level\tpage_num\tblock_num\tpar_num\tline_num\tword_num\tleft\ttop\twidth\theight\tconf\ttext\n"
        "5\t1\t1\t1\t1\t1\t15\t30\t40\t12\t90\t6.8\n"
    )
    calls: list[tuple[list[str], bool]] = []

    def fake_run(cmd: list[str], **kwargs: Any) -> subprocess.CompletedProcess[str]:
        calls.append((list(cmd), bool(kwargs.get("shell", False))))
        if cmd[0] == "pdftoppm":
            prefix = Path(cmd[3])
            (prefix.parent / "page-1.png").write_bytes(b"PNG1")
            (prefix.parent / "page-2.png").write_bytes(b"PNG2")
            return subprocess.CompletedProcess(args=cmd, returncode=0, stdout="", stderr="")
        if cmd[0] == "tesseract":
            stdout = tsv_p1 if cmd[1].endswith("page-1.png") else tsv_p2
            return subprocess.CompletedProcess(args=cmd, returncode=0, stdout=stdout, stderr="")
        raise AssertionError(f"unexpected command: {cmd}")

    engine = TesseractOcrEngine()
    with patch("shp_ai.extraction.ocr.subprocess.run", side_effect=fake_run):
        res = engine.extract(scanned_pdf, "application/pdf")

    assert res.engine == "tesseract"
    assert res.pages == 2
    assert res.text == "Glucose\n\n6.8"
    assert len(res.boxes) == 2
    assert res.boxes[0].page == 1 and res.boxes[0].bbox == (10, 20, 50, 12)
    assert res.boxes[1].page == 2 and res.boxes[1].bbox == (15, 30, 40, 12)
    assert all(shell is False for _, shell in calls)

    # Missing pdftoppm raises OcrError cleanly
    with patch("shp_ai.extraction.ocr.subprocess.run", side_effect=FileNotFoundError("pdftoppm")):
        with pytest.raises(OcrError, match="pdftoppm binary not found"):
            engine.extract(scanned_pdf, "application/pdf")

    # Failing pdftoppm raises OcrError cleanly
    fail_proc = subprocess.CompletedProcess(args=["pdftoppm"], returncode=1, stdout="", stderr="corrupt pdf")
    with patch("shp_ai.extraction.ocr.subprocess.run", return_value=fail_proc):
        with pytest.raises(OcrError, match="pdftoppm failed"):
            engine.extract(scanned_pdf, "application/pdf")


def test_validator_duplicate_required_fields_cannot_bypass_threshold() -> None:
    # Duplicate required field with same value: must use min(confidence), never max
    rx_dup_same = validate_extraction(
        DOC_TYPE_PRESCRIPTION,
        [
            {"name": "medication_name", "value": "Metformin", "unit": None, "confidence": 0.96},
            {"name": "medication_name", "value": "Metformin", "unit": None, "confidence": 0.60},
            {"name": "dosage", "value": "500 mg", "unit": None, "confidence": 0.92},
            {"name": "frequency", "value": "twice daily", "unit": None, "confidence": 0.91},
        ],
    )
    assert rx_dup_same.overall_confidence == pytest.approx(0.60)
    assert rx_dup_same.suggested_accept is False

    # Duplicate required field where one occurrence is invalid: must fail validation (0.0)
    rx_dup_invalid = validate_extraction(
        DOC_TYPE_PRESCRIPTION,
        [
            {"name": "medication_name", "value": "Metformin", "unit": None, "confidence": 0.96},
            {"name": "dosage", "value": "500 mg", "unit": None, "confidence": 0.95},
            {"name": "dosage", "value": -50, "unit": "mg", "confidence": 0.95},
            {"name": "frequency", "value": "twice daily", "unit": None, "confidence": 0.91},
        ],
    )
    assert rx_dup_invalid.overall_confidence == 0.0
    assert rx_dup_invalid.suggested_accept is False
    assert rx_dup_invalid.errors

    # Duplicate required field with conflicting values: must fail validation (0.0) + warning
    ref_conflict = validate_extraction(
        DOC_TYPE_REFERRAL,
        [
            {"name": "specialty", "value": "Cardiology", "unit": None, "confidence": 0.95},
            {"name": "specialty", "value": "Neurology", "unit": None, "confidence": 0.92},
            {"name": "reason", "value": "Chest pain on exertion", "unit": None, "confidence": 0.94},
        ],
    )
    assert ref_conflict.overall_confidence == 0.0
    assert ref_conflict.suggested_accept is False
    assert any("conflicting duplicate required field: specialty" in e for e in ref_conflict.errors)


def test_validator_duplicate_fields_with_unhashable_dict_list_values() -> None:
    # Duplicate required fields carrying raw dict/list JSON values must not raise TypeError
    rx_unhashable = validate_extraction(
        DOC_TYPE_PRESCRIPTION,
        [
            {"name": "medication_name", "value": {"drug": "Metformin"}, "unit": None, "confidence": 0.95},
            {"name": "medication_name", "value": ["Metformin", "500mg"], "unit": None, "confidence": 0.92},
            {"name": "dosage", "value": "500 mg", "unit": None, "confidence": 0.93},
            {"name": "frequency", "value": "twice daily", "unit": None, "confidence": 0.91},
        ],
    )
    assert rx_unhashable.overall_confidence == 0.0
    assert rx_unhashable.suggested_accept is False
    assert any("conflicting duplicate required field: medication_name" in e for e in rx_unhashable.errors)

    lab_unhashable = validate_extraction(
        DOC_TYPE_LAB_RESULT,
        [
            {"name": "glucose", "value": {"amount": 6.8}, "unit": "mmol/L", "confidence": 0.95},
            {"name": "glucose", "value": [6.8, 7.0], "unit": "mmol/L", "confidence": 0.92},
        ],
    )
    assert lab_unhashable.overall_confidence == 0.0
    assert lab_unhashable.suggested_accept is False
    assert any("conflicting duplicate field: glucose" in e for e in lab_unhashable.errors)


def test_stale_lease_token_fences_expired_worker_transitions(make_deps: Callable[..., Deps]) -> None:
    llm_reply = json.dumps(
        {
            "classification": {"docType": DOC_TYPE_LAB_RESULT, "category": "lab_result", "confidence": 0.96},
            "fields": [{"name": "glucose", "value": 6.8, "unit": "mmol/L", "confidence": 0.94, "page": 1}],
        }
    )
    deps = make_deps(providers=fake_providers(deepseek=FakeProvider("deepseek", reply=lambda _m: llm_reply)))
    doc_id = str(uuid.uuid4())
    t0 = datetime(2026, 12, 1, 16, 0, 0, tzinfo=UTC)
    _, job_id = ingest_document_uploaded(
        deps.client,
        deps.db,
        "ai",
        _uploaded_event(document_id=doc_id, doc_type=DOC_TYPE_LAB_RESULT),
        now=t0,
        tracer=TRACER,
    )
    assert job_id is not None

    # Worker 1 claims job and receives lease token tok1
    c1 = claim_next_job(deps.db, now=t0, lease_seconds=60)
    assert c1 is not None
    tok1 = c1["leaseToken"]
    assert isinstance(tok1, str) and len(tok1) > 0

    # Lease expires; Worker 2 reclaims job and receives a distinct lease token tok2
    t1 = t0 + timedelta(seconds=61)
    c2 = claim_next_job(deps.db, now=t1, lease_seconds=60)
    assert c2 is not None
    tok2 = c2["leaseToken"]
    assert isinstance(tok2, str) and tok2 != tok1

    # Expired Worker 1 cannot transition_to_extracting, complete_extraction, record_failure, or process_job
    with pytest.raises(StaleLeaseError):
        transition_to_extracting(deps.db, job_id, lease_token=tok1, ocr={"engine": "tesseract", "pages": 1}, now=t1)
    with pytest.raises(StaleLeaseError):
        record_failure(deps.db, job_id, "late worker failure", stage="ocr", lease_token=tok1, now=t1)

    fetcher = FakeDocumentFetcher({doc_id: (b"Glucose 6.8 mmol/L", "image/png")})
    ocr = FakeOcrEngine(result=OcrResult(engine="tesseract", pages=1, text="Glucose 6.8 mmol/L"))
    pipeline = ExtractionPipeline(deps, fetcher=fetcher, ocr_engine=ocr)
    with pytest.raises(StaleLeaseError):
        pipeline.process_job(job_id, lease_token=tok1, now=t1)

    # Worker 2's job state is untouched and still owned by tok2
    mid = get_job(deps.db, job_id)
    assert mid is not None
    assert mid["status"] == JobStatus.OCR_RUNNING.value
    assert mid["leaseToken"] == tok2

    # Worker 2 transitions to extracting; expired Worker 1 still cannot complete_extraction
    transition_to_extracting(
        deps.db, job_id, lease_token=tok2, ocr={"engine": "tesseract", "pages": 1, "textBlobPath": f"{job_id}/ocr.txt"}
    )
    with pytest.raises(StaleLeaseError):
        complete_extraction(deps.db, job_id, lease_token=tok1, set_fields={"fields": []})

    # Worker 2 completes extraction cleanly with tok2
    done = complete_extraction(
        deps.db,
        job_id,
        lease_token=tok2,
        set_fields={"fields": [{"name": "glucose", "value": 6.8, "unit": "mmol/L", "confidence": 0.94}]},
    )
    assert done["status"] == JobStatus.NEEDS_REVIEW.value
    assert done["leaseToken"] is None


def test_pipeline_populates_bbox_and_page_from_ocr_boxes_when_llm_returns_null(
    make_deps: Callable[..., Deps],
) -> None:
    llm_reply = json.dumps(
        {
            "classification": {"docType": DOC_TYPE_REFERRAL, "category": "referral", "confidence": 0.96},
            "fields": [
                {
                    "name": "specialty",
                    "value": "Cardiology",
                    "unit": None,
                    "confidence": 0.94,
                    "page": 1,
                    "bbox": None,
                },
                {
                    "name": "reason",
                    "value": "Chest pain on exertion",
                    "unit": None,
                    "confidence": 0.91,
                    "page": 1,
                    "bbox": None,
                },
            ],
        }
    )
    deps = make_deps(providers=fake_providers(deepseek=FakeProvider("deepseek", reply=lambda _m: llm_reply)))
    doc_id = str(uuid.uuid4())
    _, job_id = ingest_document_uploaded(
        deps.client, deps.db, "ai", _uploaded_event(document_id=doc_id, doc_type=DOC_TYPE_REFERRAL), tracer=TRACER
    )
    assert job_id is not None

    fetcher = FakeDocumentFetcher({doc_id: (b"Referral scan", "image/png")})
    ocr = FakeOcrEngine(
        result=OcrResult(
            engine="tesseract",
            pages=2,
            text="Specialty: Cardiology\n\nReason: Chest pain on exertion",
            boxes=[
                OcrBox(text="Specialty:", page=1, bbox=(20, 40, 80, 16), confidence=0.95),
                OcrBox(text="Cardiology", page=1, bbox=(110, 40, 90, 16), confidence=0.96),
                OcrBox(text="Reason:", page=2, bbox=(20, 80, 70, 16), confidence=0.93),
                OcrBox(text="Chest", page=2, bbox=(100, 80, 50, 16), confidence=0.94),
                OcrBox(text="pain", page=2, bbox=(155, 80, 40, 16), confidence=0.92),
                OcrBox(text="on", page=2, bbox=(200, 82, 24, 14), confidence=0.91),
                OcrBox(text="exertion.", page=2, bbox=(230, 80, 70, 18), confidence=0.95),
            ],
        )
    )
    pipeline = ExtractionPipeline(deps, fetcher=fetcher, ocr_engine=ocr)
    done = pipeline.process_job(job_id)

    assert done["status"] == JobStatus.NEEDS_REVIEW.value
    by_name = {f["name"]: f for f in done["fields"]}
    assert by_name["specialty"]["page"] == 1
    assert by_name["specialty"]["bbox"] == [110, 40, 90, 16]
    # Matched on page 2 even though LLM guessed page 1; union bbox spans [100..300, 80..98]
    assert by_name["reason"]["page"] == 2
    assert by_name["reason"]["bbox"] == [100, 80, 200, 18]

    # When Tesseract TSV provides level-1 page dimensions, boxes are normalized to [0..1] for WEB-33 overlay
    tsv_with_page = (
        "level\tpage_num\tblock_num\tpar_num\tline_num\tword_num\tleft\ttop\twidth\theight\tconf\ttext\n"
        "1\t1\t0\t0\t0\t0\t0\t0\t1000\t2000\t-1\t\n"
        "5\t1\t1\t1\t1\t1\t100\t200\t120\t40\t95\tGlucose\n"
        "5\t1\t1\t1\t1\t2\t250\t200\t80\t40\t94\t6.8\n"
        "5\t1\t1\t1\t1\t3\t340\t200\t100\t40\t93\tmmol/L\n"
    )
    parsed_ocr = parse_tesseract_tsv(tsv_with_page)
    assert parsed_ocr.page_sizes == {1: (1000, 2000)}

    lab_reply = json.dumps(
        {
            "classification": {"docType": DOC_TYPE_LAB_RESULT, "category": "lab_result", "confidence": 0.97},
            "fields": [
                {"name": "glucose", "value": 6.8, "unit": "mmol/L", "confidence": 0.95, "page": 1, "bbox": None}
            ],
        }
    )
    deps_norm = make_deps(providers=fake_providers(deepseek=FakeProvider("deepseek", reply=lambda _m: lab_reply)))
    doc_id2 = str(uuid.uuid4())
    _, job_id2 = ingest_document_uploaded(
        deps_norm.client,
        deps_norm.db,
        "ai",
        _uploaded_event(document_id=doc_id2, doc_type=DOC_TYPE_LAB_RESULT),
        tracer=TRACER,
    )
    assert job_id2 is not None
    done_norm = ExtractionPipeline(
        deps_norm,
        fetcher=FakeDocumentFetcher({doc_id2: (b"Lab scan", "image/png")}),
        ocr_engine=FakeOcrEngine(result=parsed_ocr),
    ).process_job(job_id2)
    assert done_norm["fields"][0]["bbox"] == [0.25, 0.1, 0.08, 0.02]


def test_align_fields_prefers_ocr_box_over_llm_guess_and_falls_back_when_unmatched() -> None:
    from shp_ai.extraction.extractor import align_fields_to_ocr_boxes

    boxes = [
        OcrBox(text="Glucose", page=1, bbox=(100, 200, 120, 40), confidence=0.95),
        OcrBox(text="6.8", page=1, bbox=(250, 200, 80, 40), confidence=0.94),
        OcrBox(text="mmol/L", page=1, bbox=(340, 200, 100, 40), confidence=0.93),
    ]
    page_sizes = {1: (1000, 2000)}
    fields = [
        # Valid LLM-guessed bbox, but OCR box matches -> prefer real OCR box
        {"name": "glucose", "value": 6.8, "unit": "mmol/L", "page": 1, "bbox": [0.01, 0.02, 0.03, 0.04]},
        # Valid LLM-guessed bbox, no OCR box match -> keep LLM bbox as fallback
        {"name": "hba1c", "value": 7.1, "unit": "%", "page": 1, "bbox": [0.5, 0.5, 0.1, 0.05]},
        # Invalid LLM-guessed bbox, no OCR box match -> None
        {"name": "hemoglobin", "value": 14.2, "unit": "g/dL", "page": 1, "bbox": [-1, 0, 10, 10]},
    ]
    aligned = align_fields_to_ocr_boxes(fields, boxes, page_sizes)
    assert aligned[0]["bbox"] == [0.25, 0.1, 0.08, 0.02]
    assert aligned[1]["bbox"] == [0.5, 0.5, 0.1, 0.05]
    assert aligned[2]["bbox"] is None


def test_validator_normalizes_blood_pressure_dosage_and_vietnamese_wbc_unit() -> None:
    # Pair of systolic_bp + diastolic_bp is merged into canonical blood_pressure; G/L for wbc -> 10^9/L
    lab = validate_extraction(
        DOC_TYPE_LAB_RESULT,
        [
            {"name": "systolic_bp", "value": 135, "unit": "mmHg", "confidence": 0.94, "page": 1},
            {"name": "diastolic_bp", "value": 85, "unit": "mmHg", "confidence": 0.91, "page": 1},
            {"name": "wbc", "value": 7.4, "unit": "G/L", "confidence": 0.95, "page": 1},
        ],
    )
    assert lab.errors == []
    assert lab.suggested_accept is True
    assert lab.overall_confidence == pytest.approx(0.91)
    by_name = {f.name: f for f in lab.fields}
    assert set(by_name) == {"blood_pressure", "wbc"}
    assert by_name["blood_pressure"].value == "135/85"
    assert by_name["blood_pressure"].unit == "mmHg"
    assert by_name["blood_pressure"].confidence == pytest.approx(0.91)
    assert by_name["wbc"].unit == "10^9/L"

    # String dosage "500 mg" with unit=None is split into numeric value + unit
    rx = validate_extraction(
        DOC_TYPE_PRESCRIPTION,
        [
            {"name": "medication_name", "value": "Metformin", "unit": None, "confidence": 0.96},
            {"name": "dosage", "value": "500 mg", "unit": None, "confidence": 0.93},
            {"name": "frequency", "value": "2 lần/ngày", "unit": None, "confidence": 0.92},
        ],
    )
    assert rx.errors == []
    assert rx.suggested_accept is True
    dose = next(f for f in rx.fields if f.name == "dosage")
    assert dose.value == pytest.approx(500.0)
    assert dose.unit == "mg"


def test_default_llm_config_uses_gemini_3_5_flash_lite_free_tier_fallback() -> None:
    from shp_ai.llm_config import DEFAULT

    for task_name, cfg in DEFAULT["tasks"].items():
        gemini_steps = [s for s in cfg["chain"] if s["provider"] == "gemini"]
        assert gemini_steps, f"{task_name} missing gemini fallback"
        assert all(s["model"] == "gemini-3.5-flash-lite" for s in gemini_steps)
    assert DEFAULT["pricing"]["gemini"] == [0.0, 0.0]  # free tier


def test_validator_blood_pressure_bounds_match_clinical_vital_signs() -> None:
    # Clinical VitalSigns enforces systolic [50, 260] and diastolic [30, 160] mmHg
    out_of_range = validate_extraction(
        DOC_TYPE_LAB_RESULT,
        [{"name": "blood_pressure", "value": "275/170", "unit": "mmHg", "confidence": 0.95}],
    )
    assert out_of_range.errors
    assert out_of_range.suggested_accept is False

    valid = validate_extraction(
        DOC_TYPE_LAB_RESULT,
        [{"name": "blood_pressure", "value": "260/160", "unit": "mmHg", "confidence": 0.95}],
    )
    assert valid.errors == []
    assert valid.suggested_accept is True
