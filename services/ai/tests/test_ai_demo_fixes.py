"""Unit and FastAPI endpoint tests covering AI service fixes:
- Bug 1: Admin KB retry indexing on approved documents with indexError.
- Bug 2: Admin KB .md/.markdown upload & replace MIME sniffing when browser sends empty/octet-stream content-type.
- Bug 4: Patient Booking AI Chatbot cancel ETag resolution (GET weak ETag instead of '*'), enriched
  list_my_appointments & propose_cancel summaries, and 409 OperationOutcome suggested-slots parsing.
- Bug 5: OCR Extraction Review expanded _LAB_SPECS / _PRESCRIPTION_FIELDS / _REFERRAL_FIELDS, clinical 409/400/422/403
  error propagation, and break-glass read-only enforcement on POST /review.
"""

from __future__ import annotations

import copy
import json
import time
import uuid
from collections.abc import Callable, Sequence
from datetime import UTC, datetime
from typing import Any
from zoneinfo import ZoneInfo

import httpx
import pytest
from fastapi.testclient import TestClient
from pymongo import ReturnDocument
from pymongo.errors import DuplicateKeyError

from shp_ai import features  # noqa: F401 - registers extra routers on main.EXTRA_ROUTERS
from shp_ai.blobstore import MemoryBlobStore
from shp_ai.booking.scheduling import SchedulingClient, SlotConflictError
from shp_ai.booking.tools import LIST_MY_APPOINTMENTS, PROPOSE_BOOKING, PROPOSE_CANCEL
from shp_ai.deps import Deps
from shp_ai.directory import StaticDirectory
from shp_ai.extraction.jobs import (
    COLLECTION,
    DOC_TYPE_LAB_RESULT,
    DOC_TYPE_PRESCRIPTION,
    DOC_TYPE_REFERRAL,
    JobStatus,
)
from shp_ai.kb import parsers
from shp_ai.kb.embedding import HashingEmbedder
from shp_ai.kb.index import MemoryIndex
from shp_ai.kb.service import sniff
from shp_ai.llm_config import DEFAULT, build_router
from shp_ai.main import build_app
from shp_ai.settings import Settings
from shp_platform.errors import ShpError
from shp_platform.llm import ChatMessage, FakeProvider, Provider, ToolCall

from .conftest import ADMIN, AUTH, DOCTOR, NURSE, PATIENT, bearer, fake_providers

_MISSING = object()


def _get_path(doc: dict[str, Any], path: str) -> Any:
    cur: Any = doc
    for part in path.split("."):
        if not isinstance(cur, dict) or part not in cur:
            return _MISSING
        cur = cur[part]
    return cur


def _set_path(doc: dict[str, Any], path: str, val: Any) -> None:
    parts = path.split(".")
    cur = doc
    for part in parts[:-1]:
        nxt = cur.get(part)
        if not isinstance(nxt, dict):
            nxt = {}
            cur[part] = nxt
        cur = nxt
    cur[parts[-1]] = val


def _unset_path(doc: dict[str, Any], path: str) -> None:
    parts = path.split(".")
    cur = doc
    for part in parts[:-1]:
        nxt = cur.get(part)
        if not isinstance(nxt, dict):
            return
        cur = nxt
    cur.pop(parts[-1], None)


def _matches(doc: dict[str, Any], query: dict[str, Any]) -> bool:
    for key, cond in query.items():
        if key == "$or":
            if not any(_matches(doc, sub) for sub in cond):
                return False
            continue
        actual = _get_path(doc, key)
        if isinstance(cond, dict) and any(k.startswith("$") for k in cond):
            for op, expected in cond.items():
                if op == "$in":
                    items = actual if isinstance(actual, list) else [actual]
                    if not any(x in expected for x in items):
                        return False
                elif op == "$nin":
                    items = actual if isinstance(actual, list) else [actual]
                    if any(x in expected for x in items):
                        return False
                elif op == "$lt":
                    if actual is _MISSING or actual is None or not (actual < expected):
                        return False
                elif op == "$lte":
                    if actual is _MISSING or actual is None or not (actual <= expected):
                        return False
                elif op == "$exists":
                    exists = actual is not _MISSING
                    if exists != bool(expected):
                        return False
                else:
                    raise NotImplementedError(f"unsupported operator {op}")
        else:
            if cond is None:
                if actual is not _MISSING and actual is not None:
                    return False
            elif isinstance(actual, list) and not isinstance(cond, list):
                if cond not in actual:
                    return False
            elif actual != cond:
                return False
    return True


def _apply_update(doc: dict[str, Any], update: dict[str, Any]) -> None:
    for path, val in (update.get("$set") or {}).items():
        _set_path(doc, path, copy.deepcopy(val))
    for path in update.get("$unset") or {}:
        _unset_path(doc, path)
    for path, inc in (update.get("$inc") or {}).items():
        cur = _get_path(doc, path)
        _set_path(doc, path, (0 if cur is _MISSING or cur is None else cur) + inc)


class _FakeCursor:
    def __init__(self, docs: list[dict[str, Any]]) -> None:
        self._docs = docs

    def sort(self, key_or_list: Any, direction: int | None = None) -> _FakeCursor:
        specs = [(key_or_list, direction or 1)] if isinstance(key_or_list, str) else list(key_or_list)
        for field, dir_ in reversed(specs):
            self._docs.sort(key=lambda d: (d.get(field) is None, d.get(field)), reverse=dir_ < 0)
        return self

    def limit(self, n: int) -> _FakeCursor:
        self._docs = self._docs[:n]
        return self

    def __iter__(self) -> Any:
        return iter(copy.deepcopy(self._docs))


class _FakeResult:
    def __init__(self, modified_count: int = 0) -> None:
        self.modified_count = modified_count


class _FakeCollection:
    def __init__(self) -> None:
        self._docs: list[dict[str, Any]] = []

    def create_index(self, *args: Any, **kwargs: Any) -> str:
        return str(kwargs.get("name") or "idx")

    def index_information(self) -> dict[str, Any]:
        return {}

    def insert_one(self, doc: dict[str, Any], **kwargs: Any) -> Any:
        stored = copy.deepcopy(doc)
        stored.setdefault("_id", str(uuid.uuid4()))
        if any(existing.get("_id") == stored["_id"] for existing in self._docs):
            raise DuplicateKeyError("duplicate _id")
        self._docs.append(stored)
        return stored

    def find_one(self, query: dict[str, Any] | None = None, **kwargs: Any) -> dict[str, Any] | None:
        q = query or {}
        for d in self._docs:
            if _matches(d, q):
                return copy.deepcopy(d)
        return None

    def find(self, query: dict[str, Any] | None = None, **kwargs: Any) -> _FakeCursor:
        q = query or {}
        return _FakeCursor([copy.deepcopy(d) for d in self._docs if _matches(d, q)])

    def count_documents(self, query: dict[str, Any] | None = None) -> int:
        q = query or {}
        return sum(1 for d in self._docs if _matches(d, q))

    def update_one(self, query: dict[str, Any], update: dict[str, Any], **kwargs: Any) -> _FakeResult:
        for d in self._docs:
            if _matches(d, query):
                _apply_update(d, update)
                return _FakeResult(1)
        return _FakeResult(0)

    def delete_one(self, query: dict[str, Any], **kwargs: Any) -> _FakeResult:
        for idx, d in enumerate(self._docs):
            if _matches(d, query):
                self._docs.pop(idx)
                return _FakeResult(1)
        return _FakeResult(0)

    def find_one_and_update(
        self,
        query: dict[str, Any],
        update: dict[str, Any],
        *,
        return_document: bool = ReturnDocument.BEFORE,
        sort: list[tuple[str, int]] | None = None,
        **kwargs: Any,
    ) -> dict[str, Any] | None:
        candidates = [d for d in self._docs if _matches(d, query)]
        if not candidates:
            return None
        if sort:
            for field, dir_ in reversed(sort):
                candidates.sort(key=lambda d: (d.get(field) is None, d.get(field)), reverse=dir_ < 0)
        target = candidates[0]
        before = copy.deepcopy(target)
        _apply_update(target, update)
        return copy.deepcopy(target) if return_document == ReturnDocument.AFTER else before


class _FakeDatabase:
    def __init__(self) -> None:
        self._cols: dict[str, _FakeCollection] = {}

    def __getitem__(self, name: str) -> _FakeCollection:
        return self._cols.setdefault(name, _FakeCollection())

    def __getattr__(self, name: str) -> _FakeCollection:
        if name.startswith("_"):
            raise AttributeError(name)
        return self[name]


class _FakeSession:
    in_transaction = True

    def __enter__(self) -> _FakeSession:
        return self

    def __exit__(self, *exc: Any) -> None:
        return None

    def with_transaction(self, fn: Callable[[_FakeSession], Any]) -> Any:
        return fn(self)


class _FakeMongoClient:
    def __init__(self) -> None:
        self._dbs: dict[str, _FakeDatabase] = {}

    def __getitem__(self, name: str) -> _FakeDatabase:
        return self._dbs.setdefault(name, _FakeDatabase())

    def start_session(self) -> _FakeSession:
        return _FakeSession()


class _FakeExchanger:
    def exchange(self, token: str, audience: str) -> str:
        return f"obo-{audience}"


def _build_test_app(
    *,
    providers: list[Provider] | None = None,
    directory: StaticDirectory | None = None,
    **extras: Any,
) -> tuple[TestClient, Deps]:
    db_name = f"ai_unit_{uuid.uuid4().hex[:8]}"
    client = _FakeMongoClient()
    settings = Settings(
        mongodb_db=db_name,
        clinical_url="http://clinical.test",
        scheduling_url="http://scheduling.test",
    )
    deps = Deps(
        settings,
        client,
        MemoryBlobStore(),
        MemoryIndex(),
        HashingEmbedder(),
        directory
        or StaticDirectory(
            {"dr-cardio": ("cardiology",), "nurse-1": ("cardiology",)},
            {("dr-cardio", "11111111-1111-4111-8111-111111111111")},
        ),
        build_router(DEFAULT, providers or fake_providers(), None),
        {"llm_config": DEFAULT, "exchanger": _FakeExchanger(), **extras},
    )
    return TestClient(build_app(lambda: deps, AUTH)), deps


# ===========================================================================
# Bug 1 & Bug 2: Admin KB retry indexing & .md MIME sniffing
# ===========================================================================


def test_bug2_kb_sniff_and_upload_replace_md_with_octet_stream_or_empty_ctype() -> None:
    md_bytes = b"# Phac do Tang Huyet Ap\n\n## 1. Chan doan\nHA >= 140/90 mmHg.\n"
    assert sniff(md_bytes, "", filename="phac-do.md") == parsers.MARKDOWN
    assert sniff(md_bytes, "application/octet-stream", filename="phac-do.MD") == parsers.MARKDOWN
    assert sniff(md_bytes, "application/octet-stream", filename="guide.markdown") == parsers.MARKDOWN

    # NUL bytes or invalid UTF-8 with .md filename must still fail with 415 invalid-file-type
    with pytest.raises(ShpError) as exc_nul:
        sniff(b"# Title\x00binary", "application/octet-stream", filename="bad.md")
    assert exc_nul.value.info.code == "invalid-file-type"

    with pytest.raises(ShpError) as exc_utf8:
        sniff(b"\xff\xfe\xfd", "", filename="bad.md")
    assert exc_utf8.value.info.code == "invalid-file-type"

    # Spoofed declared PDF content-type on non-PDF text named .md or .pdf is still rejected
    with pytest.raises(ShpError) as exc_spoof:
        sniff(md_bytes, "application/pdf", filename="spoof.md")
    assert exc_spoof.value.info.code == "invalid-file-type"

    tc, _ = _build_test_app()
    with tc:
        r_up = tc.post(
            "/api/v1/ai/kb/documents",
            headers=bearer(**ADMIN),
            files={"file": ("protocol.md", md_bytes, "application/octet-stream")},
            data={
                "title": "Phác đồ Tăng Huyết Áp",
                "source": "BYT 2026",
                "department": "cardiology",
                "allowedRoles": ["doctor", "nurse"],
            },
        )
        assert r_up.status_code == 201, r_up.text
        body = r_up.json()
        assert body["contentType"] == parsers.MARKDOWN
        assert body["status"] == "draft"
        doc_id = body["id"]

        r_rep = tc.put(
            f"/api/v1/ai/kb/documents/{doc_id}",
            headers=bearer(**ADMIN),
            files={"file": ("protocol-v2.markdown", md_bytes, "application/octet-stream")},
        )
        assert r_rep.status_code == 200, r_rep.text
        assert r_rep.json()["version"] == 2
        assert r_rep.json()["contentType"] == parsers.MARKDOWN


def test_bug1_kb_retry_indexing_via_approve_clears_index_error_and_reindexes() -> None:
    class FlakyThenHealthyIndex(MemoryIndex):
        def __init__(self) -> None:
            super().__init__()
            self.fail = True

        def upsert(self, chunks: Any) -> None:
            if self.fail:
                raise ConnectionError("opensearch temporarily down")
            super().upsert(chunks)

    flaky_index = FlakyThenHealthyIndex()
    tc, deps = _build_test_app()
    deps.index = flaky_index
    md_bytes = b"# Phac do Tim mach\n\n## 1. Dieu tri\nKiem soat huyet ap muc tieu < 130/80 mmHg.\n"

    with tc:
        r_up = tc.post(
            "/api/v1/ai/kb/documents",
            headers=bearer(**ADMIN),
            files={"file": ("cardio.md", md_bytes, "application/octet-stream")},
            data={
                "title": "Phác đồ Tim mạch",
                "source": "BYT 2026",
                "department": "cardiology",
                "allowedRoles": ["doctor"],
            },
        )
        assert r_up.status_code == 201
        doc_id = r_up.json()["id"]

        # First approve triggers background indexing -> fails after 3 attempts, leaving status="approved" + indexError
        r_app1 = tc.post(f"/api/v1/ai/kb/documents/{doc_id}/approve", headers=bearer(**ADMIN))
        assert r_app1.status_code == 200
        for _ in range(50):
            cur = deps.kb.get(doc_id)
            if cur.get("indexError"):
                break
            time.sleep(0.02)
        cur = deps.kb.get(doc_id)
        assert cur["status"] == "approved"
        assert cur["indexError"] == "ConnectionError"
        assert cur["version"] == 1

        # Restore healthy index and click "Thử lại chỉ mục" (POST /approve)
        flaky_index.fail = False
        r_retry = tc.post(f"/api/v1/ai/kb/documents/{doc_id}/approve", headers=bearer(**ADMIN))
        assert r_retry.status_code == 200, r_retry.text
        retry_body = r_retry.json()
        assert retry_body["status"] == "approved"
        assert retry_body["indexError"] is None
        assert retry_body["version"] == 2

        for _ in range(50):
            cur = deps.kb.get(doc_id)
            if cur["status"] == "indexed":
                break
            time.sleep(0.02)
        cur = deps.kb.get(doc_id)
        assert cur["status"] == "indexed"
        assert cur["indexedVersion"] == 2
        assert "indexError" not in cur

        # Approving an already-indexed document (no indexError) still returns 409 invalid-state-transition
        r_409 = tc.post(f"/api/v1/ai/kb/documents/{doc_id}/approve", headers=bearer(**ADMIN))
        assert r_409.status_code == 409
        assert r_409.json()["code"] == "invalid-state-transition"


# ===========================================================================
# Bug 4: Patient Booking AI Chatbot cancel ETag & 409 suggested slots
# ===========================================================================


def test_bug4_cancel_fetches_real_weak_etag_and_enriches_cancel_summary(monkeypatch: pytest.MonkeyPatch) -> None:
    appt_id = "33333333-3333-4333-8333-333333333333"
    seen_if_match: list[str] = []
    # Pin the hospital clock before the fixed appointment start (2026-12-23T01:30Z), so the appointment stays
    # upcoming whenever the suite runs. The date text asserted below comes from the appointment start, not from now.
    fixed_now = datetime(2026, 12, 20, 10, 0, tzinfo=ZoneInfo("Asia/Ho_Chi_Minh"))
    monkeypatch.setattr("shp_ai.booking.service.hospital_now", lambda: fixed_now)

    def sched_handler(req: httpx.Request) -> httpx.Response:
        if req.method == "GET" and req.url.path == "/fhir/Appointment":
            return httpx.Response(
                200,
                json={
                    "entry": [
                        {
                            "resource": {
                                "resourceType": "Appointment",
                                "id": appt_id,
                                "status": "booked",
                                "start": "2026-12-23T01:30:00Z",
                                "specialty": [{"coding": [{"code": "cardiology"}]}],
                                "participant": [
                                    {"actor": {"reference": "Patient/patient-1"}},
                                    {"actor": {"reference": "Practitioner/doc-1", "display": "BS. Lê Minh Quân"}},
                                ],
                            }
                        }
                    ]
                },
            )
        if req.method == "GET" and req.url.path == f"/fhir/Appointment/{appt_id}":
            return httpx.Response(
                200,
                headers={"ETag": 'W/"3"'},
                json={
                    "resourceType": "Appointment",
                    "id": appt_id,
                    "meta": {"versionId": "3"},
                    "status": "booked",
                    "start": "2026-12-23T01:30:00Z",
                },
            )
        if req.method == "POST" and req.url.path == f"/fhir/Appointment/{appt_id}/$cancel":
            if_match = req.headers.get("if-match", "")
            seen_if_match.append(if_match)
            if if_match == "*" or not if_match.startswith('W/"'):
                return httpx.Response(412, json={"code": "version-conflict"})
            return httpx.Response(200, json={"resourceType": "Appointment", "id": appt_id, "status": "cancelled"})
        raise AssertionError(f"unexpected {req.method} {req.url.path}")

    captured_tool_payloads: list[dict[str, Any]] = []

    def tool_reply(msgs: Sequence[ChatMessage]) -> tuple[ToolCall, ...] | None:
        tool_msgs = [m for m in msgs if m.role == "tool"]
        if not tool_msgs:
            return (ToolCall("c1", LIST_MY_APPOINTMENTS, "{}"),)
        payload = json.loads(tool_msgs[-1].content)
        captured_tool_payloads.append(payload)
        return (ToolCall("c2", PROPOSE_CANCEL, json.dumps({"appointmentId": appt_id})),)

    ds = FakeProvider("deepseek", tool_reply=tool_reply, reply=lambda _m: "Mình đã tạo đề xuất hủy lịch.")
    tc, _ = _build_test_app(
        providers=fake_providers(deepseek=ds),
        scheduling_http=httpx.Client(transport=httpx.MockTransport(sched_handler)),
    )
    with tc:
        r_chat = tc.post(
            "/api/v1/ai/booking/chat",
            json={"message": "Hủy lịch khám sắp tới giúp tôi"},
            headers=bearer(**PATIENT),
        )
        assert r_chat.status_code == 200, r_chat.text
        chat_body = r_chat.json()
        # Verify LIST_MY_APPOINTMENTS output enriched with specialty & doctor display
        assert len(captured_tool_payloads) == 1
        appt_item = captured_tool_payloads[0]["appointments"][0]
        assert appt_item["specialty"] == "cardiology"
        assert appt_item["specialtyDisplay"] == "Tim mạch"
        assert appt_item["doctor"] == "BS. Lê Minh Quân"

        # Verify PROPOSE_CANCEL summary includes human-readable specialty, date/time, and doctor
        pending_action = chat_body["pendingAction"]
        assert pending_action is not None
        assert "Tim mạch" in pending_action["summary"]
        assert "08:30 ngày 23/12/2026" in pending_action["summary"]
        assert "BS. Lê Minh Quân" in pending_action["summary"]

        # Confirm WITHOUT If-Match header -> resolves real ETag W/"3" via GET and succeeds (no 412!)
        r_confirm = tc.post(
            f"/api/v1/ai/booking/actions/{pending_action['actionId']}/confirm",
            headers={**bearer(**PATIENT), "Idempotency-Key": "cancel-idem-1"},
        )
        assert r_confirm.status_code == 200, r_confirm.text
        assert r_confirm.json()["status"] == "done"
        assert seen_if_match == ['W/"3"']


def test_bug4_cancel_etag_fallback_to_meta_version_and_404_propagation() -> None:
    appt_ok = "11111111-1111-4111-8111-111111111111"
    appt_404 = "99999999-9999-4999-8999-999999999999"
    seen_if_match: list[str] = []

    def handler(req: httpx.Request) -> httpx.Response:
        if req.method == "GET" and req.url.path == f"/fhir/Appointment/{appt_ok}":
            # No ETag header -> falls back to meta.versionId
            return httpx.Response(200, json={"resourceType": "Appointment", "id": appt_ok, "meta": {"versionId": "2"}})
        if req.method == "POST" and req.url.path == f"/fhir/Appointment/{appt_ok}/$cancel":
            seen_if_match.append(req.headers.get("if-match", ""))
            return httpx.Response(200, json={"resourceType": "Appointment", "status": "cancelled"})
        if req.method == "GET" and req.url.path == f"/fhir/Appointment/{appt_404}":
            return httpx.Response(404, json={"code": "not-found"})
        raise AssertionError(f"unexpected {req.method} {req.url.path}")

    client = SchedulingClient(
        "http://scheduling.test",
        lambda: "tok",
        httpx.Client(transport=httpx.MockTransport(handler)),
    )
    res = client.cancel(appt_ok, "*", "idem-1")
    assert res["status"] == "cancelled"
    assert seen_if_match == ['W/"2"']

    with pytest.raises(ShpError) as exc_404:
        client.cancel(appt_404, None, "idem-2")
    assert exc_404.value.info.code == "not-found"


def test_bug4_book_409_parses_both_top_level_fhir_extensions_and_legacy_suggested_slots() -> None:
    slot_id = "22222222-2222-4222-8222-222222222222"
    alt_1 = "44444444-4444-4444-8444-444444444444"
    alt_2 = "55555555-5555-4555-8555-555555555555"
    prac_id = "77777777-7777-4777-8777-777777777777"

    # Exact payload structure emitted by SlotUnavailableResponder.java
    fhir_409_outcome = {
        "resourceType": "OperationOutcome",
        "extension": [
            {
                "url": "https://shp.example.org/fhir/StructureDefinition/suggested-slots",
                "extension": [
                    {
                        "url": "slot",
                        "extension": [
                            {"url": "reference", "valueReference": {"reference": f"Slot/{alt_1}"}},
                            {"url": "practitioner", "valueReference": {"reference": f"Practitioner/{prac_id}"}},
                            {"url": "start", "valueInstant": "2026-12-24T01:30:00Z"},
                            {"url": "end", "valueInstant": "2026-12-24T02:00:00Z"},
                        ],
                    },
                    {
                        "extension": [
                            {"url": "reference", "valueReference": {"reference": f"Slot/{alt_2}"}},
                            {"url": "practitioner", "valueReference": {"reference": f"Practitioner/{prac_id}"}},
                            {"url": "start", "valueInstant": "2026-12-24T02:30:00Z"},
                            {"url": "end", "valueInstant": "2026-12-24T03:00:00Z"},
                        ],
                    },
                ],
            }
        ],
        "issue": [
            {
                "severity": "error",
                "code": "conflict",
                "details": {
                    "coding": [{"system": "https://shp.example.org/fhir/CodeSystem/error", "code": "slot-unavailable"}]
                },
                "diagnostics": "Khung giờ này vừa có người đặt.",
            }
        ],
    }

    def sched_handler(req: httpx.Request) -> httpx.Response:
        if req.method == "POST" and req.url.path == "/fhir/Appointment/$book":
            return httpx.Response(409, json=fhir_409_outcome)
        raise AssertionError(f"unexpected {req.method} {req.url.path}")

    ds = FakeProvider(
        "deepseek",
        tool_reply=lambda msgs: (
            (ToolCall("c1", PROPOSE_BOOKING, json.dumps({"slotId": slot_id})),)
            if not any(m.role == "tool" for m in msgs)
            else None
        ),
    )
    tc, deps = _build_test_app(
        providers=fake_providers(deepseek=ds),
        scheduling_http=httpx.Client(transport=httpx.MockTransport(sched_handler)),
    )
    with tc:
        r_chat = tc.post(
            "/api/v1/ai/booking/chat",
            json={"message": f"Đặt slot {slot_id}"},
            headers=bearer(**PATIENT),
        )
        action_id = r_chat.json()["pendingAction"]["actionId"]
        r_confirm = tc.post(
            f"/api/v1/ai/booking/actions/{action_id}/confirm",
            headers={**bearer(**PATIENT), "Idempotency-Key": "book-409-fhir"},
        )
        assert r_confirm.status_code == 200, r_confirm.text
        body = r_confirm.json()
        assert body["status"] == "conflict"
        assert [o["slotId"] for o in body["options"]] == [alt_1, alt_2]
        assert "08:30" in body["options"][0]["label"]
        assert "09:30" in body["options"][1]["label"]

    # Also verify legacy issue[0].extension.suggested-slots dict format still works directly on SchedulingClient
    legacy_outcome = {"issue": [{"extension": {"suggested-slots": [{"id": alt_1, "start": "2026-12-24T01:30:00Z"}]}}]}
    legacy_client = SchedulingClient(
        "http://scheduling.test",
        lambda: "tok",
        httpx.Client(transport=httpx.MockTransport(lambda _r: httpx.Response(409, json=legacy_outcome))),
    )
    with pytest.raises(SlotConflictError) as exc_legacy:
        legacy_client.book(slot_id, "patient-1", None, "idem-legacy")
    assert exc_legacy.value.suggestions[0]["id"] == alt_1


# ===========================================================================
# Bug 5: OCR Extraction Review expanded specs, error propagation, break-glass
# ===========================================================================


def _seed_unit_job(
    deps: Deps,
    *,
    patient_id: str = "11111111-1111-4111-8111-111111111111",
    doc_type: str = DOC_TYPE_LAB_RESULT,
) -> str:
    job_id = str(uuid.uuid4())
    now = datetime(2026, 12, 20, 10, 0, tzinfo=UTC)
    deps.db[COLLECTION].insert_one(
        {
            "_id": job_id,
            "documentId": str(uuid.uuid4()),
            "documentVersion": 1,
            "patientId": patient_id,
            "sourceDocType": doc_type,
            "classification": {"docType": doc_type, "category": "lab_result", "confidence": 0.95},
            "status": JobStatus.NEEDS_REVIEW.value,
            "fields": [],
            "overallConfidence": 0.92,
            "suggestedAccept": True,
            "attempts": 1,
            "reviewAttempts": 0,
            "review": None,
            "reviewLock": None,
            "createdAt": now,
            "updatedAt": now,
        }
    )
    return job_id


def test_bug5_expanded_lab_prescription_and_referral_specs() -> None:
    posted: list[dict[str, Any]] = []

    def clinical_handler(req: httpx.Request) -> httpx.Response:
        if req.method == "POST" and req.url.path == "/fhir/Observation":
            posted.append(json.loads(req.read().decode("utf-8")))
            return httpx.Response(201, json={"resourceType": "Observation", "id": f"obs-{len(posted)}"})
        return httpx.Response(404)

    tc, deps = _build_test_app(
        clinical_http=httpx.Client(transport=httpx.MockTransport(clinical_handler), base_url="http://clinical.test")
    )
    lab_job = _seed_unit_job(deps, doc_type=DOC_TYPE_LAB_RESULT)
    rx_job = _seed_unit_job(deps, doc_type=DOC_TYPE_PRESCRIPTION)
    ref_job = _seed_unit_job(deps, doc_type=DOC_TYPE_REFERRAL)

    lab_fields = [
        {"name": "triglyceride", "value": 1.8, "unit": "mmol/L"},
        {"name": "triglycerides", "value": 160, "unit": "mg/dL"},
        {"name": "hdl", "value": 1.3, "unit": "mmol/L"},
        {"name": "ldl", "value": 2.9, "unit": "mmol/L"},
        {"name": "egfr", "value": 88, "unit": "mL/min/1.73m2"},
        {"name": "urea", "value": 5.4, "unit": "mmol/L"},
        {"name": "bun", "value": 15, "unit": "mg/dL"},
        {"name": "uric_acid", "value": 360, "unit": "umol/L"},
        {"name": "ast", "value": 28, "unit": "U/L"},
        {"name": "alt", "value": 32, "unit": "U/L"},
        {"name": "platelet", "value": 240, "unit": "10^9/L"},
        {"name": "plt", "value": 245, "unit": "10^9/L"},
        {"name": "rbc", "value": 4.7, "unit": "10^12/L"},
        {"name": "hematocrit", "value": 42, "unit": "%"},
        {"name": "hct", "value": 42.5, "unit": "%"},
    ]
    expected_loincs = [
        "2571-8",
        "2571-8",
        "2085-9",
        "13457-7",
        "33914-3",
        "3094-0",
        "3094-0",
        "3084-1",
        "1920-8",
        "1742-6",
        "777-3",
        "777-3",
        "789-8",
        "4544-3",
        "4544-3",
    ]

    with tc:
        r_lab = tc.post(
            f"/api/v1/ai/extractions/{lab_job}/review",
            json={"decision": "accepted", "fields": lab_fields},
            headers={**bearer(**DOCTOR), "Idempotency-Key": "lab-expanded-1"},
        )
        assert r_lab.status_code == 200, r_lab.text
        assert len(posted) == len(expected_loincs)
        assert [obs["code"]["coding"][0]["code"] for obs in posted] == expected_loincs

        r_rx = tc.post(
            f"/api/v1/ai/extractions/{rx_job}/review",
            json={
                "decision": "accepted",
                "fields": [
                    {"name": "medication_name", "value": "Amlodipine", "unit": None},
                    {"name": "dosage", "value": 5, "unit": "mg"},
                    {"name": "frequency", "value": "1 lần/ngày", "unit": None},
                    {"name": "notes", "value": "Uống sau ăn sáng", "unit": None},
                ],
            },
            headers={**bearer(**NURSE), "Idempotency-Key": "rx-expanded-1"},
        )
        assert r_rx.status_code == 200, r_rx.text
        assert len(r_rx.json()["review"]["acceptedFields"]) == 4

        r_ref = tc.post(
            f"/api/v1/ai/extractions/{ref_job}/review",
            json={
                "decision": "accepted",
                "fields": [
                    {"name": "specialty", "value": "Tim mạch", "unit": None},
                    {"name": "department", "value": "Khoa Nội Tim mạch", "unit": None},
                    {"name": "facility", "value": "Bệnh viện Chợ Rẫy", "unit": None},
                    {"name": "reason", "value": "Tăng huyết áp kháng trị", "unit": None},
                    {"name": "notes", "value": "Kèm hồ sơ ECG", "unit": None},
                ],
            },
            headers={**bearer(**NURSE), "Idempotency-Key": "ref-expanded-1"},
        )
        assert r_ref.status_code == 200, r_ref.text
        assert len(r_ref.json()["review"]["acceptedFields"]) == 5


@pytest.mark.parametrize(
    ("clinical_status", "clinical_code", "expected_status", "expected_code"),
    [
        (409, "invalid-state-transition", 409, "invalid-state-transition"),
        (400, "validation-failed", 400, "validation-failed"),
        (422, "value-out-of-range", 422, "value-out-of-range"),
        (403, "forbidden", 403, "forbidden"),
    ],
)
def test_bug5_clinical_error_propagation_on_review(
    clinical_status: int,
    clinical_code: str,
    expected_status: int,
    expected_code: str,
) -> None:
    def clinical_handler(_req: httpx.Request) -> httpx.Response:
        return httpx.Response(
            clinical_status,
            json={"code": clinical_code, "detail": f"Simulated {clinical_code}"},
            headers={"content-type": "application/problem+json"},
        )

    tc, deps = _build_test_app(
        clinical_http=httpx.Client(transport=httpx.MockTransport(clinical_handler), base_url="http://clinical.test")
    )
    job_id = _seed_unit_job(deps)

    with tc:
        r = tc.post(
            f"/api/v1/ai/extractions/{job_id}/review",
            json={"decision": "accepted", "fields": [{"name": "glucose", "value": 6.8, "unit": "mmol/L"}]},
            headers={**bearer(**DOCTOR), "Idempotency-Key": f"err-{clinical_status}"},
        )
        assert r.status_code == expected_status, r.text
        assert r.json()["code"] == expected_code
        # Job must roll back to needs-review when clinical rejects the observation
        saved = deps.db[COLLECTION].find_one({"_id": job_id})
        assert saved is not None and saved["status"] == JobStatus.NEEDS_REVIEW.value


def test_bug5_break_glass_allows_get_but_rejects_post_review_with_403_forbidden() -> None:
    bg_patient = "88888888-8888-4888-8888-888888888888"
    directory = StaticDirectory(
        departments={"dr-cardio": ("cardiology",)},
        care=set(),
        break_glass={("dr-cardio", bg_patient)},
    )
    tc, deps = _build_test_app(directory=directory)
    job_id = _seed_unit_job(deps, patient_id=bg_patient)

    with tc:
        # Read-only GET list and GET detail succeed during break-glass session
        r_list = tc.get(f"/api/v1/ai/extractions?patient={bg_patient}", headers=bearer(**DOCTOR))
        assert r_list.status_code == 200
        assert [x["id"] for x in r_list.json()["items"]] == [job_id]

        r_detail = tc.get(f"/api/v1/ai/extractions/{job_id}", headers=bearer(**DOCTOR))
        assert r_detail.status_code == 200
        assert r_detail.json()["id"] == job_id

        # Write POST /review is rejected with 403 forbidden (even before Idempotency-Key check) and audited
        r_review = tc.post(
            f"/api/v1/ai/extractions/{job_id}/review",
            json={"decision": "rejected", "fields": []},
            headers={**bearer(**DOCTOR), "Idempotency-Key": "bg-write-1"},
        )
        assert r_review.status_code == 403, r_review.text
        assert r_review.json()["code"] == "forbidden"

    denied = [
        o["payload"]["data"]
        for o in deps.db.outbox.find({"eventType": "shp.audit.recorded.v1"})
        if o["payload"]["data"]["outcome"] == "denied"
    ]
    assert len(denied) == 1
    assert denied[0]["purposeOfUse"] == "ETREAT"
    assert denied[0]["reason"] == "break-glass-read-only"
