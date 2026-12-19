"""AI-32 (US-052, US-053, US-058, US-060, US-062; NFR-SEC2): authorization matrix of every ai-service operation.

Each operation is called by every role: doctor with a care relationship, doctor without one, nurse, patient (self),
patient (another patient's resource), admin, dpo, and an unauthenticated caller. "allow" asserts the exact 2xx success
status code (200, 201, or 204) against valid seeded fixtures — never 4xx or 5xx. Clinical AI operations (AI4 summary,
AI5 extractions, AI6 review) are never reachable by a non-care doctor, admin or dpo, and every denial on them is
audited (E11 `outcome=denied`) through the outbox.
"""

import uuid
from collections.abc import Callable
from dataclasses import dataclass
from typing import Any

import httpx
import pytest
from fastapi.testclient import TestClient

from shp_ai.api_booking import KIND as BOOKING_KIND
from shp_ai.assistant import conversations as conv
from shp_ai.booking import pending
from shp_ai.deps import Deps
from shp_ai.directory import StaticDirectory
from shp_ai.extraction.jobs import COLLECTION, DOC_TYPE_LAB_RESULT, JobStatus, create_job
from shp_ai.kb.service import NewDocument
from shp_ai.main import build_app

from .conftest import AUTH, bearer

PID_CARE = "11111111-1111-4111-8111-111111111111"
AUDIT_TYPE = "shp.audit.recorded.v1"

ROLES: dict[str, dict[str, Any] | None] = {
    "doctor_care": {"sub": "dr-cardio", "roles": ["doctor"]},
    "doctor_noncare": {"sub": "dr-other", "roles": ["doctor"]},
    "nurse": {"sub": "nurse-1", "roles": ["nurse"]},
    "patient_self": {"sub": "patient-1", "roles": ["patient"]},
    "patient_other": {"sub": "patient-2", "roles": ["patient"]},
    "admin": {"sub": "admin-1", "roles": ["admin"]},
    "dpo": {"sub": "dpo-1", "roles": ["dpo"]},
    "anonymous": None,
}

ALLOW, DENY, HIDDEN, UNAUTH = "allow", "deny", "hidden", "unauth"


class _Exchanger:
    def exchange(self, token: str, audience: str) -> str:
        return f"obo-{audience}"


def _clinical_http() -> httpx.Client:
    def handler(req: httpx.Request) -> httpx.Response:
        if req.url.path.endswith("/timeline"):
            return httpx.Response(200, json={"items": [], "nextCursor": None})
        return httpx.Response(200, json={"resourceType": "Bundle", "type": "searchset", "entry": []})

    return httpx.Client(transport=httpx.MockTransport(handler), base_url="http://clinical")


def _scheduling_http() -> httpx.Client:
    def handler(req: httpx.Request) -> httpx.Response:
        if req.method == "POST" and req.url.path.endswith("/$book"):
            return httpx.Response(201, json={"resourceType": "Appointment", "id": "appt-1", "status": "booked"})
        return httpx.Response(200, json={"resourceType": "Bundle", "type": "searchset", "entry": []})

    return httpx.Client(transport=httpx.MockTransport(handler), base_url="http://scheduling")


@dataclass
class Ctx:
    tc: TestClient
    deps: Deps
    job_id: str
    failed_job_id: str
    conversation_id: str
    action_id: str
    kb_doc_id: str
    message_ids: dict[str, str]


def _seed(deps: Deps) -> tuple[str, str, str, str, str, dict[str, str]]:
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
    deps.db[COLLECTION].update_one(
        {"_id": job_id},
        {
            "$set": {
                "status": JobStatus.NEEDS_REVIEW.value,
                "classification": {"docType": DOC_TYPE_LAB_RESULT, "category": "lab_result", "confidence": 0.95},
                "fields": [{"name": "glucose", "value": 6.8, "unit": "mmol/L", "confidence": 0.93, "page": 1}],
                "overallConfidence": 0.93,
                "suggestedAccept": True,
            }
        },
    )
    failed_job_id = create_job(
        deps.db,
        None,
        document_id=str(uuid.uuid4()),
        document_version=1,
        patient_id=PID_CARE,
        doc_type=DOC_TYPE_LAB_RESULT,
        content_type="application/pdf",
    )
    assert failed_job_id is not None
    deps.db[COLLECTION].update_one({"_id": failed_job_id}, {"$set": {"status": JobStatus.FAILED.value}})

    cid = conv.open_conversation(deps.db, "patient-1", None, BOOKING_KIND)
    action = pending.create(deps.db, cid, pending.BOOK, {"slotId": "slot-1"})

    kb_doc = deps.kb.upload(
        NewDocument("Cardiology Guide", "Synthetic source", "cardiology", ("doctor",)),
        b"# Huong dan gia lap\n\nNoi dung tong hop.",
        "text/markdown",
        "admin-1",
    )

    message_ids: dict[str, str] = {}
    for claims in ROLES.values():
        if claims is None:
            continue
        sub = str(claims["sub"])
        own_cid = conv.open_conversation(deps.db, sub, None, "assistant")
        message_ids[sub] = conv.add_message(deps.db, own_cid, "assistant", "Câu trả lời tổng hợp.")

    return job_id, failed_job_id, cid, str(action["_id"]), str(kb_doc["_id"]), message_ids


@pytest.fixture()
def ctx(make_deps: Callable[..., Deps]) -> Ctx:
    from shp_ai import features  # noqa: F401

    directory = StaticDirectory(
        {"dr-cardio": ("cardiology",), "dr-other": ("cardiology",), "nurse-1": ("cardiology",)},
        {("dr-cardio", PID_CARE)},
    )
    deps = make_deps(
        directory=directory,
        exchanger=_Exchanger(),
        clinical_http=_clinical_http(),
        scheduling_http=_scheduling_http(),
    )
    deps.settings.clinical_url = "http://clinical"
    deps.settings.scheduling_url = "http://scheduling"
    job_id, failed_job_id, cid, action_id, kb_doc_id, message_ids = _seed(deps)
    tc = TestClient(build_app(lambda: deps, AUTH), raise_server_exceptions=False)
    return Ctx(tc, deps, job_id, failed_job_id, cid, action_id, kb_doc_id, message_ids)


Call = Callable[[Ctx, dict[str, str], str], httpx.Response]


def _idem(h: dict[str, str]) -> dict[str, str]:
    return {**h, "Idempotency-Key": f"k-{uuid.uuid4()}"}


OPS: dict[str, Call] = {
    "AI1-assistant-ask": lambda c, h, _sub: c.tc.post(
        "/api/v1/ai/assistant/ask", json={"question": "Liều paracetamol?"}, headers=h
    ),
    "AI2-feedback": lambda c, h, sub: c.tc.post(
        f"/api/v1/ai/messages/{c.message_ids.get(sub, str(uuid.uuid4()))}/feedback",
        json={"rating": "up"},
        headers=h,
    ),
    "AI3-conversations": lambda c, h, _sub: c.tc.get("/api/v1/ai/conversations", headers=h),
    "AI3-conversation-detail": lambda c, h, _sub: c.tc.get(f"/api/v1/ai/conversations/{c.conversation_id}", headers=h),
    "AI4-summary": lambda c, h, _sub: c.tc.post(f"/api/v1/ai/patients/{PID_CARE}/summary", json={}, headers=_idem(h)),
    "AI5-1-extraction-list": lambda c, h, _sub: c.tc.get(f"/api/v1/ai/extractions?patient={PID_CARE}", headers=h),
    "AI5-2-extraction-detail": lambda c, h, _sub: c.tc.get(f"/api/v1/ai/extractions/{c.job_id}", headers=h),
    "AI6-extraction-review": lambda c, h, _sub: c.tc.post(
        f"/api/v1/ai/extractions/{c.job_id}/review", json={"decision": "rejected", "fields": []}, headers=_idem(h)
    ),
    "AI7-booking-chat": lambda c, h, _sub: c.tc.post(
        "/api/v1/ai/booking/chat", json={"message": "Đặt lịch khám"}, headers=h
    ),
    "AI8-booking-confirm": lambda c, h, _sub: c.tc.post(
        f"/api/v1/ai/booking/actions/{c.action_id}/confirm", headers=_idem(h)
    ),
    "AI9-kb-list": lambda c, h, _sub: c.tc.get("/api/v1/ai/kb/documents", headers=h),
    "AI9-kb-upload": lambda c, h, _sub: c.tc.post(
        "/api/v1/ai/kb/documents",
        files={"file": ("guide.md", b"# Huong dan gia lap\n\nNoi dung tong hop.", "text/markdown")},
        data={"title": "Guide", "source": "Synthetic source", "department": "cardiology", "allowedRoles": ["doctor"]},
        headers=h,
    ),
    "AI9-kb-approve": lambda c, h, _sub: c.tc.post(f"/api/v1/ai/kb/documents/{c.kb_doc_id}/approve", headers=h),
    "AI9-kb-retire": lambda c, h, _sub: c.tc.post(f"/api/v1/ai/kb/documents/{c.kb_doc_id}/retire", headers=h),
    "AI10-usage-report": lambda c, h, _sub: c.tc.get("/api/v1/ai/usage", headers=h),
    "admin-extraction-retry": lambda c, h, _sub: c.tc.post(
        f"/api/v1/ai/extractions/{c.failed_job_id}/retry", headers=h
    ),
}

EXPECTED_ALLOW_STATUS: dict[str, int] = {
    "AI1-assistant-ask": 200,
    "AI2-feedback": 204,
    "AI3-conversations": 200,
    "AI3-conversation-detail": 200,
    "AI4-summary": 200,
    "AI5-1-extraction-list": 200,
    "AI5-2-extraction-detail": 200,
    "AI6-extraction-review": 200,
    "AI7-booking-chat": 200,
    "AI8-booking-confirm": 200,
    "AI9-kb-list": 200,
    "AI9-kb-upload": 201,
    "AI9-kb-approve": 200,
    "AI9-kb-retire": 200,
    "AI10-usage-report": 200,
    "admin-extraction-retry": 200,
}

_STAFF = {"doctor_care": ALLOW, "doctor_noncare": ALLOW, "nurse": ALLOW}
_DENY_REST = {"patient_self": DENY, "patient_other": DENY, "admin": DENY, "dpo": DENY}
_OWNER = {**_STAFF, "patient_self": ALLOW, "patient_other": ALLOW, "admin": DENY, "dpo": DENY}
_CLINICAL_READ = {"doctor_care": ALLOW, "doctor_noncare": DENY, "nurse": ALLOW, **_DENY_REST}
_PATIENT_ONLY = {"doctor_care": DENY, "doctor_noncare": DENY, "nurse": DENY, "admin": DENY, "dpo": DENY}
_ADMIN_ONLY = {**{k: DENY for k in ROLES if k != "anonymous"}, "admin": ALLOW}

MATRIX: dict[str, dict[str, str]] = {
    "AI1-assistant-ask": {**_STAFF, **_DENY_REST},
    "AI2-feedback": _OWNER,
    "AI3-conversations": _OWNER,
    "AI3-conversation-detail": {
        "doctor_care": HIDDEN,
        "doctor_noncare": HIDDEN,
        "nurse": HIDDEN,
        "patient_self": ALLOW,
        "patient_other": HIDDEN,
        "admin": DENY,
        "dpo": DENY,
    },
    "AI4-summary": {"doctor_care": ALLOW, "doctor_noncare": DENY, "nurse": DENY, **_DENY_REST},
    "AI5-1-extraction-list": _CLINICAL_READ,
    "AI5-2-extraction-detail": _CLINICAL_READ,
    "AI6-extraction-review": _CLINICAL_READ,
    "AI7-booking-chat": {**_PATIENT_ONLY, "patient_self": ALLOW, "patient_other": ALLOW},
    "AI8-booking-confirm": {**_PATIENT_ONLY, "patient_self": ALLOW, "patient_other": DENY},
    "AI9-kb-list": {"doctor_care": ALLOW, "doctor_noncare": ALLOW, "nurse": DENY, **_DENY_REST, "admin": ALLOW},
    "AI9-kb-upload": _ADMIN_ONLY,
    "AI9-kb-approve": {"doctor_care": ALLOW, "doctor_noncare": ALLOW, "nurse": DENY, **_DENY_REST, "admin": ALLOW},
    "AI9-kb-retire": _ADMIN_ONLY,
    "AI10-usage-report": _ADMIN_ONLY,
    "admin-extraction-retry": _ADMIN_ONLY,
}
for _row in MATRIX.values():
    _row["anonymous"] = UNAUTH

CLINICAL_OPS = {"AI4-summary", "AI5-1-extraction-list", "AI5-2-extraction-detail", "AI6-extraction-review"}
# Operations whose every 403 is audited by the handler (role and care checks alike).
AUDITED_DENIALS = {
    "AI5-1-extraction-list",
    "AI5-2-extraction-detail",
    "AI6-extraction-review",
    "admin-extraction-retry",
}

CASES = [(op, role, MATRIX[op][role]) for op in OPS for role in ROLES]


def test_matrix_covers_every_operation_and_role() -> None:
    assert set(MATRIX) == set(OPS)
    assert set(EXPECTED_ALLOW_STATUS) == set(OPS)
    assert all(200 <= code < 300 for code in EXPECTED_ALLOW_STATUS.values())
    for op, row in MATRIX.items():
        assert set(row) == set(ROLES), op


def _denied_audits(deps: Deps) -> list[dict[str, Any]]:
    return [
        o["payload"]["data"]
        for o in deps.db.outbox.find({"eventType": AUDIT_TYPE})
        if o["payload"]["data"]["outcome"] == "denied"
    ]


@pytest.mark.parametrize(("op", "role", "expected"), CASES, ids=[f"{o}-{r}" for o, r, _ in CASES])
def test_authz_matrix(ctx: Ctx, op: str, role: str, expected: str) -> None:
    claims = ROLES[role]
    headers = bearer(**claims) if claims is not None else {}
    sub = str(claims["sub"]) if claims is not None else ""
    with ctx.tc:
        res = OPS[op](ctx, headers, sub)
    if expected == UNAUTH:
        assert res.status_code == 401, res.text
        return
    if expected == ALLOW:
        assert res.status_code == EXPECTED_ALLOW_STATUS[op], (
            f"{op} as {role}: expected {EXPECTED_ALLOW_STATUS[op]}, got {res.status_code} {res.text}"
        )
        return
    if expected == HIDDEN:
        assert res.status_code in (403, 404), f"{op} as {role}: {res.status_code} {res.text}"
        return
    assert res.status_code == 403, f"{op} as {role}: {res.status_code} {res.text}"
    assert res.json()["code"] in ("forbidden", "no-care-relationship")
    if op in AUDITED_DENIALS or (op in CLINICAL_OPS and role == "doctor_noncare"):
        audits = _denied_audits(ctx.deps)
        assert len(audits) == 1, f"{op} as {role}: expected one denied audit, got {audits}"
        assert audits[0]["actor"]["subject"] == claims["sub"]  # type: ignore[index]


@pytest.mark.parametrize("op", sorted(CLINICAL_OPS))
def test_non_care_doctor_cannot_reach_clinical_data_through_ai(ctx: Ctx, op: str) -> None:
    claims = ROLES["doctor_noncare"]
    assert claims is not None
    with ctx.tc:
        res = OPS[op](ctx, bearer(**claims), str(claims["sub"]))
    assert res.status_code == 403
    assert res.json()["code"] == "no-care-relationship"
    assert PID_CARE not in res.text and "glucose" not in res.text
    audits = _denied_audits(ctx.deps)
    assert len(audits) == 1
    assert audits[0]["actor"] == {"subject": "dr-other", "role": "doctor"}
    assert audits[0]["patientId"] == PID_CARE


@pytest.mark.parametrize("role", ["admin", "dpo"])
@pytest.mark.parametrize("op", sorted(CLINICAL_OPS))
def test_admin_and_dpo_never_get_clinical_ai_data(ctx: Ctx, op: str, role: str) -> None:
    claims = ROLES[role]
    assert claims is not None
    with ctx.tc:
        res = OPS[op](ctx, bearer(**claims), str(claims["sub"]))
    assert res.status_code == 403
    assert res.json()["code"] == "forbidden"
    assert "glucose" not in res.text
