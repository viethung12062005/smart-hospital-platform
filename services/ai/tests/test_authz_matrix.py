"""AI-32 (US-052, US-053, US-058, US-060, US-062; NFR-SEC2): authorization matrix of every ai-service operation.

Each operation is called by every role: doctor with a care relationship, doctor without one, nurse, patient (self),
patient (another patient's resource), admin, dpo, and an unauthenticated caller. "allow" asserts the exact 2xx success
status code (200, 201, or 204) against valid seeded fixtures — never 4xx or 5xx. Clinical AI operations (AI4 summary,
AI5 extractions, AI6 review) are never reachable by a non-care doctor, admin or dpo, and every denial on them is
audited (E11 `outcome=denied`) through the outbox.
"""

import json
import re
import uuid
from collections import Counter
from collections.abc import Callable
from dataclasses import dataclass
from typing import Any

import httpx
import pytest
from fastapi import FastAPI
from fastapi.testclient import TestClient

from shp_ai.api_booking import KIND as BOOKING_KIND
from shp_ai.assistant import conversations as conv
from shp_ai.booking import pending
from shp_ai.deps import Deps
from shp_ai.directory import StaticDirectory
from shp_ai.extraction.jobs import COLLECTION, DOC_TYPE_LAB_RESULT, JobStatus, create_job
from shp_ai.kb.service import NewDocument
from shp_ai.main import build_app
from shp_platform.errors import ShpError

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


def _put_feedback(c: Ctx, h: dict[str, str], sub: str) -> httpx.Response:
    """PUT needs an earlier rating by the same caller: the caller's own answer gets one (no audit, it is setup)."""
    mid = c.message_ids.get(sub)
    if mid is not None:
        try:
            conv.feedback(c.deps.db, sub, mid, "up", None, False)
        except ShpError:
            pass  # already rated by this caller
    res: httpx.Response = c.tc.put(
        f"/api/v1/ai/messages/{mid or uuid.uuid4()}/feedback", json={"rating": "down"}, headers=h
    )
    return res


OPS: dict[str, Call] = {
    "AI1-assistant-ask": lambda c, h, _sub: c.tc.post(
        "/api/v1/ai/assistant/ask", json={"question": "Liều paracetamol?"}, headers=h
    ),
    "AI2-feedback": lambda c, h, sub: c.tc.post(
        f"/api/v1/ai/messages/{c.message_ids.get(sub, str(uuid.uuid4()))}/feedback",
        json={"rating": "up"},
        headers=h,
    ),
    "AI2-feedback-put": lambda c, h, sub: _put_feedback(c, h, sub),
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
    "AI2-feedback-put": 204,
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
    "AI2-feedback-put": _OWNER,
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
    # Pure admin keeps the committed matrix row. The rule in contracts/authz/matrix.yaml (header, line 30) and
    # 15-authorization.md §2 could be read to bar admin here too; that conflict is for the SA.
    "admin-extraction-retry": _ADMIN_ONLY,
}
for _row in MATRIX.values():
    _row["anonymous"] = UNAUTH

CLINICAL_OPS = {"AI4-summary", "AI5-1-extraction-list", "AI5-2-extraction-detail", "AI6-extraction-review"}
NON_PATIENT_OPS = {"AI9-kb-list", "AI9-kb-upload", "AI9-kb-approve", "AI9-kb-retire", "AI10-usage-report"}
PATIENT_DATA_OPS = set(OPS) - NON_PATIENT_OPS

# Every patient-data route (method, path with parameters normalised to "{}") and the operation that exercises it.
ROUTE_OPS: dict[tuple[str, str], str] = {
    ("POST", "/api/v1/ai/assistant/ask"): "AI1-assistant-ask",
    ("POST", "/api/v1/ai/messages/{}/feedback"): "AI2-feedback",
    ("PUT", "/api/v1/ai/messages/{}/feedback"): "AI2-feedback-put",
    ("GET", "/api/v1/ai/conversations"): "AI3-conversations",
    ("GET", "/api/v1/ai/conversations/{}"): "AI3-conversation-detail",
    ("POST", "/api/v1/ai/patients/{}/summary"): "AI4-summary",
    ("GET", "/api/v1/ai/extractions"): "AI5-1-extraction-list",
    ("GET", "/api/v1/ai/extractions/{}"): "AI5-2-extraction-detail",
    ("POST", "/api/v1/ai/extractions/{}/review"): "AI6-extraction-review",
    ("POST", "/api/v1/ai/extractions/{}/retry"): "admin-extraction-retry",
    ("POST", "/api/v1/ai/booking/chat"): "AI7-booking-chat",
    ("POST", "/api/v1/ai/booking/actions/{}/confirm"): "AI8-booking-confirm",
}
# Routes that carry no patient data, each with the reason. The walk below fails on a route that is in neither this list
# nor ROUTE_OPS, so a new route cannot skip the audit check by its name.
NO_PATIENT_DATA_ROUTES: dict[tuple[str, str], str] = {
    ("POST", "/api/v1/ai/kb/documents"): "AI9 upload: a guideline document the admin adds, no patient record",
    ("GET", "/api/v1/ai/kb/documents"): "AI9 list: guideline metadata, no patient record",
    ("GET", "/api/v1/ai/kb/documents/{}/content"): "AI9 read: guideline text, no patient record",
    ("PUT", "/api/v1/ai/kb/documents/{}"): "AI9 replace: a guideline document, no patient record",
    ("POST", "/api/v1/ai/kb/documents/{}/approve"): "AI9 approve: a guideline document, no patient record",
    ("POST", "/api/v1/ai/kb/documents/{}/retire"): "AI9 retire: a guideline document, no patient record",
    ("GET", "/api/v1/ai/usage"): "AI10 usage report: token counts and cost per task, no patient record",
    ("GET", "/health/live"): "liveness probe: a fixed status, no record",
    ("GET", "/health/ready"): "readiness probe: database ping and service state, no patient record",
    ("GET", "/info"): "service name, version and git sha, no patient record",
    ("GET", "/metrics"): "Prometheus counters and timings, no patient record",
}
HTTP_METHODS = {"get", "put", "post", "delete", "patch"}

# A path id the resource pattern refuses: not a UUID, longer than 64 characters, and characters outside the pattern.
BAD_PATH_IDS = ("not_a_uuid", "a" * 70, "dotted.id")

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


def _outcomes(deps: Deps) -> list[str]:
    return [o["payload"]["data"]["outcome"] for o in deps.db.outbox.find({"eventType": AUDIT_TYPE})]


@pytest.mark.parametrize(("op", "role", "expected"), CASES, ids=[f"{o}-{r}" for o, r, _ in CASES])
def test_authz_matrix(ctx: Ctx, op: str, role: str, expected: str) -> None:
    claims = ROLES[role]
    headers = bearer(**claims) if claims is not None else {}
    sub = str(claims["sub"]) if claims is not None else ""
    before = Counter(_outcomes(ctx.deps))
    with ctx.tc:
        res = OPS[op](ctx, headers, sub)
    if expected == UNAUTH:
        assert res.status_code == 401, res.text
        return
    # NFR-SEC5: every decision on patient data (allow and deny) writes one audit row.
    delta = Counter(_outcomes(ctx.deps)) - before
    if op in PATIENT_DATA_OPS:
        assert sum(delta.values()) >= 1, f"{op} as {role}: decision not audited ({res.status_code})"
    if expected == ALLOW:
        assert res.status_code == EXPECTED_ALLOW_STATUS[op], (
            f"{op} as {role}: expected {EXPECTED_ALLOW_STATUS[op]}, got {res.status_code} {res.text}"
        )
        return
    if expected == HIDDEN:
        assert res.status_code in (403, 404), f"{op} as {role}: {res.status_code} {res.text}"
    else:
        assert res.status_code == 403, f"{op} as {role}: {res.status_code} {res.text}"
        assert res.json()["code"] in ("forbidden", "no-care-relationship")
    if op in PATIENT_DATA_OPS:
        assert delta["denied"] == 1, f"{op} as {role}: expected one denied audit, got {delta}"
        audits = _denied_audits(ctx.deps)
        assert audits[-1]["actor"]["subject"] == claims["sub"]  # type: ignore[index]


COMBINED_ROLES: dict[str, dict[str, Any]] = {
    "doctor+admin": {"sub": "dr-cardio", "roles": ["doctor", "admin"]},
    "doctor+dpo": {"sub": "dr-cardio", "roles": ["doctor", "dpo"]},
}


@pytest.mark.parametrize("role", sorted(COMBINED_ROLES))
@pytest.mark.parametrize("op", sorted(CLINICAL_OPS))
def test_combined_admin_or_dpo_account_is_refused_clinical_data(ctx: Ctx, op: str, role: str) -> None:
    # dr-cardio holds a care relationship, so only the admin/dpo deny can refuse this caller. That denial is this
    # service's reading of contracts/authz/matrix.yaml (header, line 30); the Java engine applies the same rule (15 §2).
    claims = COMBINED_ROLES[role]
    with ctx.tc:
        res = OPS[op](ctx, bearer(**claims), str(claims["sub"]))
    assert res.status_code == 403, f"{op} as {role}: {res.status_code} {res.text}"
    assert res.json()["code"] == "forbidden"
    assert "glucose" not in res.text and PID_CARE not in res.text
    audits = _denied_audits(ctx.deps)
    assert len(audits) == 1, f"{op} as {role}: expected one denied audit, got {audits}"
    assert audits[0]["actor"]["subject"] == "dr-cardio"


def test_every_patient_data_route_has_an_audited_decision_for_every_role(ctx: Ctx) -> None:
    """Walks every route of the app: a patient-data route must be mapped to a matrix operation, and every role's
    call to it (allow or refuse) must write at least one audit row."""
    routes = _walked_routes(ctx.tc)
    assert set(ROUTE_OPS) <= routes, f"expected routes missing from the app: {sorted(set(ROUTE_OPS) - routes)}"
    overlap = sorted(set(ROUTE_OPS) & set(NO_PATIENT_DATA_ROUTES))
    assert not overlap, f"routes listed as both patient-data and no-patient-data: {overlap}"
    stale = sorted(set(NO_PATIENT_DATA_ROUTES) - routes)
    assert not stale, f"no-patient-data routes that the app no longer has: {stale}"
    unclassified = sorted(routes - set(ROUTE_OPS) - set(NO_PATIENT_DATA_ROUTES))
    assert not unclassified, f"routes that are neither patient-data nor listed as no-patient-data: {unclassified}"
    problems: list[str] = []
    for key in sorted(ROUTE_OPS):
        op = ROUTE_OPS[key]
        for role, claims in ROLES.items():
            if claims is None:
                continue
            before = Counter(_outcomes(ctx.deps))
            with ctx.tc:
                res = OPS[op](ctx, bearer(**claims), str(claims["sub"]))
            if sum((Counter(_outcomes(ctx.deps)) - before).values()) == 0:
                problems.append(f"{key[0]} {key[1]} as {role} -> {res.status_code}: no audit row")
    assert not problems, "\n".join(problems)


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


def _audit_records(deps: Deps) -> list[dict[str, Any]]:
    return [o["payload"]["data"] for o in deps.db.outbox.find({"eventType": AUDIT_TYPE})]


def _walked_routes(tc: TestClient) -> set[tuple[str, str]]:
    """Every (method, path) of the app, with path parameters written as {}. The OpenAPI document lists every
    operation, including routers included through `include_router`."""
    app = tc.app
    assert isinstance(app, FastAPI)
    return {
        (method.upper(), re.sub(r"\{[^}]+\}", "{}", path))
        for path, operations in app.openapi()["paths"].items()
        for method in operations
        if method in HTTP_METHODS
    }


def test_route_outside_both_groups_fails_the_walk(ctx: Ctx) -> None:
    """A new route whose name has no patient-data marker must not pass the walk unchecked."""
    app = ctx.tc.app
    assert isinstance(app, FastAPI)

    async def timeline(patient_id: str) -> dict[str, Any]:
        return {"patientId": patient_id}

    app.add_api_route("/api/v1/ai/timeline/{patient_id}", timeline, methods=["GET"])
    with pytest.raises(AssertionError, match="timeline"):
        test_every_patient_data_route_has_an_audited_decision_for_every_role(ctx)


# Operations with a path id, called with a path id that the resource pattern refuses.
PATH_ID_CALLS: dict[str, Callable[[Ctx, str, dict[str, str]], httpx.Response]] = {
    "AI2-feedback": lambda c, bad, h: c.tc.post(
        f"/api/v1/ai/messages/{bad}/feedback", json={"rating": "up"}, headers=h
    ),
    "AI2-feedback-put": lambda c, bad, h: c.tc.put(
        f"/api/v1/ai/messages/{bad}/feedback", json={"rating": "up"}, headers=h
    ),
    "AI3-conversation-detail": lambda c, bad, h: c.tc.get(f"/api/v1/ai/conversations/{bad}", headers=h),
    "AI4-summary": lambda c, bad, h: c.tc.post(f"/api/v1/ai/patients/{bad}/summary", json={}, headers=_idem(h)),
    "AI5-2-extraction-detail": lambda c, bad, h: c.tc.get(f"/api/v1/ai/extractions/{bad}", headers=h),
    "AI6-extraction-review": lambda c, bad, h: c.tc.post(
        f"/api/v1/ai/extractions/{bad}/review", json={"decision": "rejected", "fields": []}, headers=_idem(h)
    ),
    "admin-extraction-retry": lambda c, bad, h: c.tc.post(f"/api/v1/ai/extractions/{bad}/retry", headers=h),
    "AI8-booking-confirm": lambda c, bad, h: c.tc.post(f"/api/v1/ai/booking/actions/{bad}/confirm", headers=_idem(h)),
    "AI9-kb-approve": lambda c, bad, h: c.tc.post(f"/api/v1/ai/kb/documents/{bad}/approve", headers=h),
    "AI9-kb-retire": lambda c, bad, h: c.tc.post(f"/api/v1/ai/kb/documents/{bad}/retire", headers=h),
}
PATH_ID_ROLES = [role for role in [*ROLES, *COMBINED_ROLES] if role != "anonymous"]


@pytest.mark.parametrize("role", PATH_ID_ROLES)
@pytest.mark.parametrize("op", sorted(PATH_ID_CALLS))
def test_malformed_path_id_is_refused_or_missing_with_one_audit(ctx: Ctx, op: str, role: str) -> None:
    """A path id the resource pattern refuses gives 403 or 404, never 500, and one audit record that does not copy the
    id (NFR-SEC5). AI4 summary is the exception: its path type is a UUID, so the request fails validation before the
    handler runs (the service answers 400 validation-failed with path.patient_id; FastAPI's own 422 is accepted too)
    and no decision is made, so no audit record is expected."""
    claims = COMBINED_ROLES[role] if role in COMBINED_ROLES else ROLES[role]
    assert claims is not None
    for bad in BAD_PATH_IDS:
        seen = {r["eventId"] for r in _audit_records(ctx.deps)}
        with ctx.tc:
            res = PATH_ID_CALLS[op](ctx, bad, bearer(**claims))
        ctx_msg = f"{op} as {role} with id {bad[:12]!r}: {res.status_code} {res.text}"
        assert res.status_code != 500, ctx_msg
        if op not in PATIENT_DATA_OPS:
            continue
        new = [r for r in _audit_records(ctx.deps) if r["eventId"] not in seen]
        if op == "AI4-summary" and res.status_code in (400, 422):
            assert not new, ctx_msg
            continue
        assert res.status_code in (403, 404), ctx_msg
        assert len(new) == 1, f"{ctx_msg}: expected one audit record, got {new}"
        assert bad not in json.dumps(new[0]), ctx_msg


def _bearer_as(role: str) -> dict[str, str]:
    claims = ROLES[role]
    assert claims is not None, role
    return bearer(**claims)


def test_conversations_list_query_failure_writes_one_error_event(ctx: Ctx, monkeypatch: pytest.MonkeyPatch) -> None:
    def failing(*_args: Any, **_kwargs: Any) -> list[dict[str, Any]]:
        raise RuntimeError("query failed")

    monkeypatch.setattr(conv, "list_conversations", failing)
    before = Counter(_outcomes(ctx.deps))
    with ctx.tc:
        res = ctx.tc.get("/api/v1/ai/conversations", headers=_bearer_as("patient_self"))
    assert res.status_code == 500
    assert Counter(_outcomes(ctx.deps)) - before == Counter({"error": 1})


def test_conversation_detail_query_failure_writes_one_error_event(ctx: Ctx, monkeypatch: pytest.MonkeyPatch) -> None:
    def failing(*_args: Any, **_kwargs: Any) -> dict[str, Any]:
        raise RuntimeError("query failed")

    monkeypatch.setattr(conv, "get_conversation", failing)
    before = Counter(_outcomes(ctx.deps))
    with ctx.tc:
        res = ctx.tc.get(f"/api/v1/ai/conversations/{ctx.conversation_id}", headers=_bearer_as("patient_self"))
    assert res.status_code == 500
    assert Counter(_outcomes(ctx.deps)) - before == Counter({"error": 1})


def test_review_without_idempotency_key_writes_one_refused_event(ctx: Ctx) -> None:
    seen = {r["eventId"] for r in _audit_records(ctx.deps)}
    with ctx.tc:
        res = ctx.tc.post(
            f"/api/v1/ai/extractions/{ctx.job_id}/review",
            json={"decision": "rejected", "fields": []},
            headers=_bearer_as("doctor_care"),
        )
    assert res.status_code == 428, res.text  # the existing contract for a missing Idempotency-Key
    assert res.json()["code"] == "idempotency-key-required"
    new = [r for r in _audit_records(ctx.deps) if r["eventId"] not in seen]
    assert len(new) == 1, new
    assert new[0]["outcome"] == "error"
    assert new[0]["reason"] == "idempotency-key-required"


def test_retry_of_unknown_job_writes_one_denied_event(ctx: Ctx) -> None:
    seen = {r["eventId"] for r in _audit_records(ctx.deps)}
    with ctx.tc:
        res = ctx.tc.post(f"/api/v1/ai/extractions/{uuid.uuid4()}/retry", headers=_bearer_as("admin"))
    assert res.status_code == 404, res.text
    new = [r for r in _audit_records(ctx.deps) if r["eventId"] not in seen]
    assert len(new) == 1, new
    assert new[0]["outcome"] == "denied"
    assert new[0]["reason"] == "not-found"


def test_retry_of_job_in_wrong_state_writes_one_refused_event(ctx: Ctx) -> None:
    seen = {r["eventId"] for r in _audit_records(ctx.deps)}
    with ctx.tc:
        res = ctx.tc.post(f"/api/v1/ai/extractions/{ctx.job_id}/retry", headers=_bearer_as("admin"))
    assert res.status_code == 409, res.text
    new = [r for r in _audit_records(ctx.deps) if r["eventId"] not in seen]
    assert len(new) == 1, new
    assert new[0]["outcome"] == "error"
    assert new[0]["reason"] == "invalid-state-transition"
