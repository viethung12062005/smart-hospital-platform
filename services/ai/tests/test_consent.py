"""End-to-end AI-processing consent enforcement tests for summary, extraction, retries and cache (AC-CS.1, AC-SM.1)."""

import json
import re
import uuid
from collections.abc import Callable, Sequence
from datetime import UTC, datetime
from typing import Any

import httpx
import pytest

from shp_ai.directory import ClinicalDirectory
from shp_ai.extraction.jobs import EVENT_TYPE, JobStatus, get_job
from shp_ai.extraction.ocr import OcrResult
from shp_ai.extraction.service import CONSENT_EVENT_TYPE, ExtractionPipeline, make_consumer_handler
from shp_platform import audit, events
from shp_platform.errors import ShpError
from shp_platform.llm import ChatMessage, FakeProvider
from shp_platform.service_token import StaticToken

from .conftest import ADMIN, DOCTOR, bearer, fake_providers

PID = "11111111-1111-4111-8111-111111111111"
SUMMARY_URL = f"/api/v1/ai/patients/{PID}/summary"


class _FakeExchanger:
    def exchange(self, token: str, audience: str) -> str:
        return f"obo-{audience}"


def _clinical_reader_http() -> httpx.Client:
    def handler(req: httpx.Request) -> httpx.Response:
        path = req.url.path
        if path.endswith("/Condition"):
            return httpx.Response(
                200,
                json={
                    "entry": [
                        {
                            "resource": {
                                "id": "c1",
                                "code": {"coding": [{"code": "I10", "display": "Hypertension"}]},
                                "clinicalStatus": {"coding": [{"code": "active"}]},
                                "onsetDateTime": "2024-03-01",
                            }
                        }
                    ]
                },
            )
        if path.endswith("/AllergyIntolerance") or path.endswith("/Observation"):
            return httpx.Response(200, json={"entry": []})
        if path.endswith("/timeline"):
            return httpx.Response(200, json={"items": []})
        if path.endswith(f"/Patient/{PID}"):  # read to mask the patient's name before the model call
            return httpx.Response(200, json={"resourceType": "Patient", "id": PID, "name": [{"text": "Trần Thị Mẫu"}]})
        return httpx.Response(404)

    return httpx.Client(transport=httpx.MockTransport(handler), base_url="http://clinical")


def _directory_http(state: dict[str, Any]) -> ClinicalDirectory:
    def handler(req: httpx.Request) -> httpx.Response:
        path = req.url.path
        if path == f"/internal/v1/identity/{DOCTOR['sub']}":
            return httpx.Response(200, json={"fhirUser": "Practitioner/prac-1", "disabled": False})
        if path == "/internal/v1/care-relationships/check":
            return httpx.Response(200, json={"care": True, "via": "appointment"})
        if path == f"/internal/v1/patients/{PID}/consents/check":
            if state["down"]:
                raise httpx.ConnectError("clinical consent endpoint down")
            if state.get("http_500"):
                return httpx.Response(500, json={"code": "internal-error"})
            return httpx.Response(
                200,
                json={"patientId": PID, "purpose": "ai-processing", "granted": state["granted"], "version": state["v"]},
            )
        return httpx.Response(404)

    return ClinicalDirectory(
        "http://clinical.internal",
        StaticToken("svc-ai-tok"),
        http=httpx.Client(transport=httpx.MockTransport(handler)),
    )


def _summary_provider(calls: list[int]) -> FakeProvider:
    def reply(msgs: Sequence[ChatMessage]) -> str:
        calls.append(1)
        keys = dict(re.findall(r'<record id="(E\d+)" type="(\w+)"', msgs[-1].content))
        cond_key = next((k for k, t in keys.items() if t == "condition"), "E1")
        return json.dumps(
            {
                "chronicConditions": [{"text": "Hypertension (I10)", "sources": [cond_key]}],
                "allergies": [],
                "recentVisits": [],
                "abnormalResults": [],
            }
        )

    return FakeProvider("deepseek", reply=reply)


def test_summary_consent_lifecycle_cache_idempotency_and_fail_closed(api: Any) -> None:
    state = {"granted": False, "v": 0, "down": False, "http_500": False}
    model_calls: list[int] = []
    directory = _directory_http(state)
    tc, deps = api(
        providers=fake_providers(deepseek=_summary_provider(model_calls)),
        directory=directory,
        exchanger=_FakeExchanger(),
        clinical_http=_clinical_reader_http(),
    )
    deps.settings.clinical_url = "http://clinical"

    with tc:
        # 1. Default (not granted): 403 consent-required, 0 model calls, denied audit
        r0 = tc.post(SUMMARY_URL, json={}, headers={**bearer(**DOCTOR), "Idempotency-Key": "idem-consent-0"})
        assert r0.status_code == 403, r0.text
        assert r0.json()["code"] == "consent-required"
        assert len(model_calls) == 0
        assert (
            deps.db.outbox.count_documents({"eventType": audit.EVENT_TYPE, "payload.data.reason": "consent-required"})
            == 1
        )

        # 2. Grant consent -> 200 summary generated and cached
        state["granted"] = True
        state["v"] = 1
        r1 = tc.post(SUMMARY_URL, json={}, headers={**bearer(**DOCTOR), "Idempotency-Key": "idem-consent-1"})
        assert r1.status_code == 200, r1.text
        assert len(model_calls) == 1
        assert deps.db.summary_cache.count_documents({"patientId": PID}) == 1

        # 3. Withdraw consent -> new request AND replay of same Idempotency-Key BOTH fail with 403 consent-required
        #    and NEVER return the cached summary or call the model
        state["granted"] = False
        state["v"] = 2
        r2 = tc.post(SUMMARY_URL, json={}, headers={**bearer(**DOCTOR), "Idempotency-Key": "idem-consent-2"})
        assert r2.status_code == 403
        assert r2.json()["code"] == "consent-required"
        assert len(model_calls) == 1

        r2_replay = tc.post(SUMMARY_URL, json={}, headers={**bearer(**DOCTOR), "Idempotency-Key": "idem-consent-1"})
        assert r2_replay.status_code == 403
        assert r2_replay.json()["code"] == "consent-required"
        assert len(model_calls) == 1

        # 4. E13 consent-changed event delivered through real bus handler purges summary_cache
        e13 = events.create(
            "clinical",
            CONSENT_EVENT_TYPE,
            f"Patient/{PID}",
            {
                "consentId": str(uuid.uuid4()),
                "patientId": PID,
                "purpose": "ai-processing",
                "status": "withdrawn",
                "version": 2,
                "termsVersion": "2026-12-v1",
                "recordedAt": datetime.now(UTC).isoformat().replace("+00:00", "Z"),
            },
        )
        handler = make_consumer_handler(deps)
        handler(json.dumps(e13).encode("utf-8"), 1)
        assert deps.db.summary_cache.count_documents({"patientId": PID}) == 0

        # 5. Consent service down -> FAIL CLOSED (503 dependency-unavailable, 0 new model calls, audited)
        state["granted"] = True
        state["down"] = True
        r3 = tc.post(SUMMARY_URL, json={}, headers={**bearer(**DOCTOR), "Idempotency-Key": "idem-consent-3"})
        assert r3.status_code == 503
        assert r3.json()["code"] == "dependency-unavailable"
        assert len(model_calls) == 1
        assert (
            deps.db.outbox.count_documents(
                {"eventType": audit.EVENT_TYPE, "payload.data.reason": "consent-check-unavailable"}
            )
            == 1
        )


def test_extraction_withdrawal_between_queueing_and_processing_retry_and_fail_closed(api: Any) -> None:
    state = {"granted": True, "v": 1, "down": False}
    model_calls: list[int] = []
    fetch_calls: list[int] = []
    ocr_calls: list[int] = []

    class _SpyFetcher:
        def fetch(self, document_id: str) -> tuple[bytes, str]:
            fetch_calls.append(1)
            return b"%PDF-1.4 fake", "application/pdf"

    class _SpyOcr:
        def extract(self, data: bytes, content_type: str) -> OcrResult:
            ocr_calls.append(1)
            return OcrResult(text="Glucose 6.5 mmol/L", engine="tesseract", pages=1, boxes=[], page_sizes={})

    def _spy_llm(_: Sequence[ChatMessage]) -> str:
        model_calls.append(1)
        return json.dumps({"docType": "11502-2", "fields": []})

    tc, deps = api(
        providers=fake_providers(deepseek=FakeProvider("deepseek", reply=_spy_llm)),
        directory=_directory_http(state),
    )

    with tc:
        # 1. Queue extraction job via real E8 bus consumer while patient has consent
        doc_id = str(uuid.uuid4())
        e8 = events.create(
            "document",
            EVENT_TYPE,
            f"DocumentReference/{doc_id}",
            {
                "documentId": doc_id,
                "version": 1,
                "patientId": PID,
                "encounterId": str(uuid.uuid4()),
                "type": "11502-2",
                "contentType": "application/pdf",
                "size": 1024,
                "uploadedBy": "Practitioner/prac-1",
                "availableAt": datetime.now(UTC).isoformat().replace("+00:00", "Z"),
            },
        )
        make_consumer_handler(deps)(json.dumps(e8).encode("utf-8"), 1)
        queued = deps.db.extraction_jobs.find_one({"documentId": doc_id})
        assert queued is not None
        job_id = str(queued["_id"])
        assert queued["status"] == JobStatus.QUEUED.value

        # 2. Patient withdraws consent BEFORE worker processes the queued job
        state["granted"] = False
        state["v"] = 2

        pipeline = ExtractionPipeline(deps, fetcher=_SpyFetcher(), ocr_engine=_SpyOcr())
        result_job = pipeline.process_next_job()
        assert result_job is not None
        assert result_job["status"] == JobStatus.FAILED.value
        assert result_job["lastError"] == "consent-required"
        assert len(fetch_calls) == 0
        assert len(ocr_calls) == 0
        assert len(model_calls) == 0
        refusals = list(deps.db.outbox.find({"eventType": audit.EVENT_TYPE, "payload.data.reason": "consent-required"}))
        assert len(refusals) == 1
        # The envelope id is the record's eventId (the audit service rejects any other id).
        assert refusals[0]["payload"]["id"] == refusals[0]["payload"]["data"]["eventId"]

        # 3. Admin retry while consent is withdrawn -> 403 consent-required, job stays failed
        r_retry = tc.post(f"/api/v1/ai/extractions/{job_id}/retry", headers=bearer(**ADMIN))
        assert r_retry.status_code == 403
        assert r_retry.json()["code"] == "consent-required"
        assert get_job(deps.db, job_id)["status"] == JobStatus.FAILED.value  # type: ignore[index]

        # 4. Consent service down during job processing -> FAIL CLOSED, no fetch/OCR/LLM
        doc_id_2 = str(uuid.uuid4())
        e8_2 = events.create(
            "document",
            EVENT_TYPE,
            f"DocumentReference/{doc_id_2}",
            {
                "documentId": doc_id_2,
                "version": 1,
                "patientId": PID,
                "encounterId": str(uuid.uuid4()),
                "type": "11502-2",
                "contentType": "application/pdf",
                "size": 1024,
                "uploadedBy": "Practitioner/prac-1",
                "availableAt": datetime.now(UTC).isoformat().replace("+00:00", "Z"),
            },
        )
        make_consumer_handler(deps)(json.dumps(e8_2).encode("utf-8"), 1)
        state["granted"] = True
        state["down"] = True
        res2 = pipeline.process_next_job()
        assert res2 is not None
        assert "consent-check-unavailable" in str(res2["lastError"])
        assert len(fetch_calls) == 0
        assert len(ocr_calls) == 0
        assert len(model_calls) == 0


def test_consent_check_rollout_mismatch_logs_and_metrics(caplog: pytest.LogCaptureFixture) -> None:
    """If ai is deployed before clinical (404) or without Keycloak role (403), fail closed with visible log + metric."""
    from shp_ai.directory import CONSENT_CHECK_ERRORS, CONSENT_CHECKS

    def _check_status(status: int, expected_reason: str, expected_msg: str) -> None:
        transport = httpx.MockTransport(lambda req: httpx.Response(status))
        directory = ClinicalDirectory(
            "http://clinical",
            StaticToken("svc-tok"),
            http=httpx.Client(transport=transport),
        )
        before_err = CONSENT_CHECK_ERRORS.labels(reason=expected_reason)._value.get()
        before_unavail = CONSENT_CHECKS.labels(outcome="unavailable")._value.get()
        caplog.clear()
        with caplog.at_level("WARNING", logger="shp.ai.consent"):
            with pytest.raises(ShpError) as exc_info:
                directory.has_ai_consent(PID)
        assert exc_info.value.info.code == "dependency-unavailable"
        assert CONSENT_CHECK_ERRORS.labels(reason=expected_reason)._value.get() == before_err + 1
        assert CONSENT_CHECKS.labels(outcome="unavailable")._value.get() == before_unavail + 1
        assert any(expected_msg in rec.message for rec in caplog.records)
        assert PID not in caplog.text

    _check_status(404, "endpoint_not_found", "404")
    _check_status(403, "unauthorized", "403")


def _raise_with_url(req: httpx.Request) -> httpx.Response:
    raise httpx.ConnectError(f"cannot reach {req.url}")


@pytest.mark.parametrize(
    ("handler", "expected_msg"),
    [
        (_raise_with_url, "ConnectError"),
        (lambda req: httpx.Response(404), "404"),
        (lambda req: httpx.Response(403), "403"),
        (lambda req: httpx.Response(500), "500"),
        (lambda req: httpx.Response(200, text="not json"), "non-JSON"),
        (lambda req: httpx.Response(200, json={"granted": "yes"}), "malformed"),
    ],
)
def test_consent_failure_log_has_no_patient_id(
    caplog: pytest.LogCaptureFixture, handler: Callable[[httpx.Request], httpx.Response], expected_msg: str
) -> None:
    directory = ClinicalDirectory(
        "http://clinical", StaticToken("svc-tok"), http=httpx.Client(transport=httpx.MockTransport(handler))
    )
    with caplog.at_level("WARNING"), pytest.raises(ShpError):
        directory.has_ai_consent(PID)
    assert expected_msg in caplog.text
    assert PID not in caplog.text
