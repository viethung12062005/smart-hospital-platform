"""AI-32 (NFR-SEC2): event contracts of ai-service.

- E8 `shp.document.document-uploaded.v1` (consumed): the example payload validates against the shared schema and runs
  end to end through `ingest_document_uploaded` into `extraction_jobs` and the inbox (idempotent on redelivery).
- E11 `shp.audit.recorded.v1` (produced via the outbox): every audit event ai-service emits for AI1, AI4, AI6 and for
  denied calls validates against `envelope.json` + `audit/recorded.v1.json` and carries no PII, prompt or answer.
"""

import json
import uuid
from collections.abc import Callable, Sequence
from importlib import resources
from typing import Any

import httpx
from fastapi.testclient import TestClient
from jsonschema import Draft202012Validator, FormatChecker
from opentelemetry.sdk.trace import TracerProvider

from shp_ai.deps import Deps, record_audit
from shp_ai.directory import StaticDirectory
from shp_ai.extraction.jobs import COLLECTION, DOC_TYPE_LAB_RESULT, EVENT_TYPE, JobStatus, create_job
from shp_ai.extraction.service import ingest_document_uploaded
from shp_ai.kb.service import NewDocument
from shp_platform import events
from shp_platform.events import Outcome
from shp_platform.llm import ChatMessage, FakeProvider
from shp_platform.security import Principal

from .conftest import bearer, fake_providers

TRACER = TracerProvider().get_tracer("shp.ai")

PID_CARE = "11111111-1111-4111-8111-111111111111"
AUDIT_TYPE = "shp.audit.recorded.v1"
QUESTION = (
    "Liều dùng thuốc paracetamol 500mg giảm đau hạ sốt uống tối đa mỗi ngày cho bệnh nhân Nguyễn Văn Mẫu "
    "CCCD 001099012345?"
)
AI1_KB_QUOTE = "Liều dùng thuốc paracetamol 500mg giảm đau hạ sốt uống tối đa 4g mỗi ngày theo phác đồ nội viện."
AI1_ANSWER_SENTINEL = "SENTINEL_AI_ASSISTANT_ANSWER_SECRET_PHRASE"
AI4_CONDITION_TEXT = "Tăng huyết áp nguyên phát"
AI4_SUMMARY_SENTINEL = "SENTINEL_AI_SUMMARY_SECRET_PHRASE"


def _schema(path: str) -> Draft202012Validator:
    text = resources.files("shp_platform").joinpath("schemas", path).read_text(encoding="utf-8")
    return Draft202012Validator(json.loads(text), format_checker=FormatChecker())


ENVELOPE = _schema("envelope.json")
DOCUMENT_UPLOADED = _schema("document/document-uploaded.v1.json")
AUDIT_RECORDED = _schema("audit/recorded.v1.json")


def _example_document_uploaded() -> dict[str, Any]:
    return {
        "documentId": str(uuid.uuid4()),
        "version": 1,
        "patientId": PID_CARE,
        "encounterId": str(uuid.uuid4()),
        "type": "lab-result",
        "contentType": "application/pdf",
        "size": 182344,
        "uploadedBy": "nurse-1",
        "availableAt": "2026-12-01T10:00:00Z",
    }


def test_e8_example_validates_and_ingests_into_jobs_and_inbox(make_deps: Callable[..., Deps]) -> None:
    deps = make_deps()
    data = _example_document_uploaded()
    assert list(DOCUMENT_UPLOADED.iter_errors(data)) == []
    evt = events.create("document", EVENT_TYPE, f"DocumentReference/{data['documentId']}", data)
    assert list(ENVELOPE.iter_errors(evt)) == []

    raw = json.dumps(evt)
    result, job_id = ingest_document_uploaded(deps.client, deps.db, "ai-test", raw, tracer=TRACER)
    assert result.outcome == Outcome.PROCESSED and job_id is not None
    job = deps.db[COLLECTION].find_one({"_id": job_id})
    assert job is not None
    assert job["documentId"] == data["documentId"]
    assert job["patientId"] == PID_CARE
    assert job["status"] == JobStatus.QUEUED.value
    assert deps.db.inbox.count_documents({}) == 1

    again, second = ingest_document_uploaded(deps.client, deps.db, "ai-test", raw, 2, tracer=TRACER)
    assert again.outcome == Outcome.DUPLICATE and second is None
    assert deps.db[COLLECTION].count_documents({}) == 1
    assert deps.db.inbox.count_documents({}) == 1


def test_e8_payload_missing_required_field_is_dead_lettered(make_deps: Callable[..., Deps]) -> None:
    deps = make_deps()
    data = _example_document_uploaded()
    evt = events.create("document", EVENT_TYPE, f"DocumentReference/{data['documentId']}", data)
    del evt["data"]["patientId"]
    assert list(DOCUMENT_UPLOADED.iter_errors(evt["data"]))
    result, job_id = ingest_document_uploaded(deps.client, deps.db, "ai-test", json.dumps(evt), tracer=TRACER)
    assert result.outcome == Outcome.DEAD_LETTER and job_id is None
    assert deps.db[COLLECTION].count_documents({}) == 0


class _Exchanger:
    def exchange(self, token: str, audience: str) -> str:
        return f"obo-{audience}"


def _clinical_http() -> httpx.Client:
    def handler(req: httpx.Request) -> httpx.Response:
        if req.url.path == "/fhir/Condition":
            return httpx.Response(
                200,
                json={
                    "resourceType": "Bundle",
                    "type": "searchset",
                    "entry": [
                        {
                            "resource": {
                                "resourceType": "Condition",
                                "id": "cond-1",
                                "code": {"coding": [{"code": "I10", "display": AI4_CONDITION_TEXT}]},
                                "clinicalStatus": {"coding": [{"code": "active"}]},
                                "onsetDateTime": "2025-06-01",
                            }
                        }
                    ],
                },
            )
        if req.url.path.endswith("/timeline"):
            return httpx.Response(200, json={"items": [], "nextCursor": None})
        return httpx.Response(200, json={"resourceType": "Bundle", "type": "searchset", "entry": []})

    return httpx.Client(transport=httpx.MockTransport(handler), base_url="http://clinical")


def _sentinel_llm_reply(msgs: Sequence[ChatMessage]) -> str:
    content = msgs[-1].content
    if "<records>" in content:
        return json.dumps(
            {
                "chronicConditions": [{"text": f"{AI4_SUMMARY_SENTINEL} {AI4_CONDITION_TEXT}", "sources": ["E1"]}],
                "allergies": [],
                "recentVisits": [],
                "abnormalResults": [],
            },
            ensure_ascii=False,
        )
    return json.dumps(
        {
            "answered": True,
            "answer": f"{AI1_ANSWER_SENTINEL} theo phác đồ nội viện [1].",
            "citations": [{"index": 1, "quote": AI1_KB_QUOTE}],
        },
        ensure_ascii=False,
    )


def test_e11_audit_events_from_ai_service_are_valid_and_leak_nothing(api: Any) -> None:
    directory = StaticDirectory(
        {"dr-cardio": ("cardiology",), "dr-other": ("cardiology",), "nurse-1": ("cardiology",)},
        {("dr-cardio", PID_CARE)},
    )
    providers = fake_providers(
        deepseek=FakeProvider("deepseek", reply=_sentinel_llm_reply),
        gemini=FakeProvider("gemini", reply=_sentinel_llm_reply),
        ollama=FakeProvider("ollama", external=False, reply=_sentinel_llm_reply),
    )
    tc, deps = api(providers=providers, directory=directory, exchanger=_Exchanger(), clinical_http=_clinical_http())
    deps.settings.clinical_url = "http://clinical"
    kb_doc = deps.kb.upload(
        NewDocument("Phác đồ thuốc giảm đau", "Synthetic source", "cardiology", ("doctor",)),
        f"# Hướng dẫn dùng thuốc\n\n{AI1_KB_QUOTE}\n".encode(),
        "text/markdown",
        "admin-1",
    )
    deps.kb.approve(kb_doc["_id"], "admin-1", (), is_admin=True)
    deps.kb.index_document(kb_doc["_id"])

    job_id = create_job(
        deps.db,
        None,
        document_id=str(uuid.uuid4()),
        document_version=1,
        patient_id=PID_CARE,
        doc_type=DOC_TYPE_LAB_RESULT,
        content_type="application/pdf",
    )
    assert job_id is not None
    deps.db[COLLECTION].update_one({"_id": job_id}, {"$set": {"status": JobStatus.NEEDS_REVIEW.value, "fields": []}})
    tc = TestClient(tc.app, raise_server_exceptions=False)
    doctor = bearer(sub="dr-cardio", roles=["doctor"])
    other = bearer(sub="dr-other", roles=["doctor"])

    with tc:
        # AI1 (success path): both the user's question and generated answer must never reach the audit event
        r1 = tc.post("/api/v1/ai/assistant/ask", json={"question": QUESTION}, headers=doctor)
        assert r1.status_code == 200, r1.text
        r1_body = r1.json()
        assert r1_body["answered"] is True, r1_body
        assert AI1_ANSWER_SENTINEL in r1_body["answer"]

        # AI4 success + denied (non-care doctor): generated summary text must never reach the audit event
        r4 = tc.post(f"/api/v1/ai/patients/{PID_CARE}/summary", json={}, headers={**doctor, "Idempotency-Key": "s-1"})
        assert r4.status_code == 200, r4.text
        r4_body = r4.json()
        assert r4_body.get("mode") != "structured-timeline", r4_body
        assert AI4_SUMMARY_SENTINEL in json.dumps(r4_body["sections"], ensure_ascii=False)
        assert (
            tc.post(
                f"/api/v1/ai/patients/{PID_CARE}/summary", json={}, headers={**other, "Idempotency-Key": "s-2"}
            ).status_code
            == 403
        )
        # AI6 success (reject) + denied (non-care doctor)
        assert (
            tc.post(
                f"/api/v1/ai/extractions/{job_id}/review",
                json={"decision": "rejected", "fields": []},
                headers={**other, "Idempotency-Key": "r-1"},
            ).status_code
            == 403
        )
        assert (
            tc.post(
                f"/api/v1/ai/extractions/{job_id}/review",
                json={"decision": "rejected", "fields": []},
                headers={**doctor, "Idempotency-Key": "r-2"},
            ).status_code
            == 200
        )

    outbox = list(deps.db.outbox.find({"eventType": AUDIT_TYPE}))
    actions = {(o["payload"]["data"]["action"], o["payload"]["data"]["outcome"]) for o in outbox}
    assert ("ai-query", "success") in actions
    assert ("ai-summary", "success") in actions
    assert ("ai-summary", "denied") in actions
    assert ("update", "success") in actions
    assert sum(1 for o in outbox if o["payload"]["data"]["outcome"] == "denied") == 2

    for o in outbox:
        evt = o["payload"]
        assert evt["type"] == AUDIT_TYPE
        assert evt["source"] == "/services/ai"
        assert list(ENVELOPE.iter_errors(evt)) == [], evt
        assert list(AUDIT_RECORDED.iter_errors(evt["data"])) == [], evt["data"]
        events.validate(evt)
        dumped = json.dumps(evt, ensure_ascii=False)
        for leaked in (
            QUESTION,
            "Nguyễn Văn Mẫu",
            "001099012345",
            "CCCD",
            AI1_ANSWER_SENTINEL,
            AI1_KB_QUOTE,
            AI4_SUMMARY_SENTINEL,
            AI4_CONDITION_TEXT,
            "glucose",
        ):
            assert leaked not in dumped, f"audit event leaks {leaked!r}"
        assert not ({"question", "prompt", "answer", "messages"} & set(evt["data"]))


def test_audit_outbox_event_id_is_the_record_event_id(make_deps: Callable[..., Deps]) -> None:
    """The audit service rejects a record whose envelope id differs from data.eventId (05-storage-audit-blob §1)."""
    deps = make_deps()
    principal = Principal(subject="dr-cardio", roles=frozenset({"doctor"}), token="")  # noqa: S106 - unused
    record_audit(deps, principal, None, action="ai-query", resource="Conversation")
    evt = deps.db.outbox.find_one({"eventType": AUDIT_TYPE})["payload"]
    assert list(ENVELOPE.iter_errors(evt)) == []
    assert list(AUDIT_RECORDED.iter_errors(evt["data"])) == []
    assert evt["id"] == evt["data"]["eventId"]
    assert evt["subject"] == f"Audit/{evt['data']['eventId']}"
