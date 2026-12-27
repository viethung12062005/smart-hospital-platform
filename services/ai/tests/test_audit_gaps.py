"""NFR-SEC5: refusals and failed accesses that left no audit record. Each decision writes exactly one."""

import asyncio
import json
import threading
import uuid
from collections.abc import Callable, MutableMapping
from datetime import UTC, datetime
from typing import Any

import pytest
from fastapi.testclient import TestClient
from starlette.requests import ClientDisconnect

from shp_ai import api_assistant, api_booking, api_extraction, api_kb
from shp_ai.assistant.service import ask_stream
from shp_ai.booking import pending
from shp_ai.booking.scheduling import SchedulingClient
from shp_ai.booking.service import BookingUnavailableError
from shp_ai.deps import Deps
from shp_ai.directory import StaticDirectory
from shp_ai.extraction import jobs
from shp_ai.kb.service import KnowledgeBase
from shp_platform import idempotency, mongo
from shp_platform.errors import ShpError
from shp_platform.idempotency import Idempotency
from shp_platform.llm import FakeProvider

from .conftest import ADMIN, AUTH, DOCTOR, PATIENT, bearer, fake_providers
from .test_api_extraction import PID_CARE, _seed_job, _setup
from .test_assistant import ASK, grounded, indexed
from .test_assistant_stream import QUESTION, SSE, _capture_stream
from .test_summary import URL as SUMMARY_URL
from .test_summary import _api as summary_api

PID = "11111111-1111-4111-8111-111111111111"
SUMMARY = f"/api/v1/ai/patients/{PID}/summary"
JOB = str(uuid.UUID(int=7))
Api = Callable[..., tuple[TestClient, Deps]]


class BrokenCare(StaticDirectory):
    error: Exception = RuntimeError("care check down")

    def care_via(self, principal: Any, patient_id: str) -> str | None:
        raise self.error


def _boom(*_a: Any, **_k: Any) -> Any:
    raise RuntimeError("boom")


def _records(deps: Deps) -> list[dict[str, Any]]:
    return [o["payload"]["data"] for o in deps.db.outbox.find({"eventType": "shp.audit.recorded.v1"})]


def _one(deps: Deps, outcome: str, action: str, reason: str) -> dict[str, Any]:
    records = _records(deps)
    assert len(records) == 1, records
    r = records[0]
    assert (r["outcome"], r["action"], r.get("reason")) == (outcome, action, reason), r
    return r


def _quiet(api: Api, **kw: Any) -> tuple[TestClient, Deps]:
    _, deps = api(**kw)
    from shp_ai.main import build_app

    return TestClient(build_app(lambda: deps, AUTH), raise_server_exceptions=False), deps


@pytest.mark.parametrize(
    ("method", "path", "action"),
    [
        ("get", "/api/v1/ai/kb/documents", "search"),
        ("get", "/api/v1/ai/kb/documents/x/content", "read"),
        ("post", "/api/v1/ai/kb/documents", "create"),
        ("put", "/api/v1/ai/kb/documents/x", "update"),
        ("post", "/api/v1/ai/kb/documents/x/approve", "update"),
        ("post", "/api/v1/ai/kb/documents/x/retire", "delete"),
        ("get", "/api/v1/ai/usage", "read"),
    ],
)
def test_role_refusal_is_audited(api: Api, method: str, path: str, action: str) -> None:
    tc, deps = api()
    with tc:
        files = {"file": ("a.txt", b"x", "text/plain")}
        form = {"title": "abc", "source": "abc", "department": "cardiology", "allowedRoles": "doctor"}
        kw: dict[str, Any] = {"files": files, "data": form} if method == "put" or path.endswith("documents") else {}
        if method == "get":
            kw = {}
        assert tc.request(method, path, headers=bearer(**PATIENT), **kw).status_code == 403
    _one(deps, "denied", action, "forbidden-role")


@pytest.mark.parametrize(
    ("method", "path", "who", "status", "action"),
    [
        ("post", "/api/v1/ai/kb/documents/other/approve", DOCTOR, 403, "update"),
        ("get", "/api/v1/ai/kb/documents/other/content", DOCTOR, 403, "read"),
        ("post", "/api/v1/ai/kb/documents/missing/approve", ADMIN, 404, "update"),
        ("get", "/api/v1/ai/kb/documents/missing/content", DOCTOR, 404, "read"),
        ("post", "/api/v1/ai/kb/documents/missing/retire", ADMIN, 404, "delete"),
        ("put", "/api/v1/ai/kb/documents/missing", ADMIN, 404, "update"),
    ],
)
def test_kb_object_refusal_is_audited(
    api: Api, method: str, path: str, who: dict[str, Any], status: int, action: str
) -> None:
    tc, deps = api()
    deps.db.kb_documents.insert_one(
        {"_id": "other", "department": "neurology", "allowedRoles": ["doctor"], "status": "draft", "version": 1}
    )
    with tc:
        kw: dict[str, Any] = {"files": {"file": ("a.txt", b"some text", "text/plain")}} if method == "put" else {}
        assert tc.request(method, path, headers=bearer(**who), **kw).status_code == status
    _one(deps, "denied", action, "forbidden" if status == 403 else "not-found")


def test_summary_care_check_failure_is_audited(api: Api) -> None:
    tc, deps = _quiet(api, directory=BrokenCare({}, set()))
    with tc:
        assert tc.post(SUMMARY, headers={**bearer(**DOCTOR), "Idempotency-Key": "k"}).status_code == 500
    r = _one(deps, "error", "ai-summary", "request-failed")
    assert r["resource"] == f"Patient/{PID}" and r["patientId"] == PID


def test_summary_bad_scope_is_audited(api: Api) -> None:
    tc, deps = api()
    with tc:
        r = tc.post(SUMMARY, headers={**bearer(**DOCTOR), "Idempotency-Key": "k"}, json={"scope": {"from": "no"}})
        assert r.status_code == 400, r.text
    assert _one(deps, "error", "ai-summary", "validation-failed")["purposeOfUse"] == "TREAT"


@pytest.mark.parametrize(
    ("path", "body", "action"),
    [
        ("/api/v1/ai/assistant/ask", {"question": "liều paracetamol?", "conversationId": "nope"}, "ai-query"),
        ("/api/v1/ai/booking/chat", {"message": "đặt lịch", "conversationId": "nope"}, "ai-query"),
    ],
)
def test_foreign_conversation_is_audited(api: Api, path: str, body: dict[str, str], action: str) -> None:
    tc, deps = api()
    who = PATIENT if "booking" in path else DOCTOR
    with tc:
        assert tc.post(path, headers=bearer(**who), json=body).status_code == 404
    assert _one(deps, "denied", action, "not-found")["resource"] == "Conversation"


def test_failed_chat_and_confirm_and_feedback_are_audited(api: Api, monkeypatch: pytest.MonkeyPatch) -> None:
    tc, deps = _quiet(api)
    monkeypatch.setattr(api_booking, "run_turn", _boom)
    monkeypatch.setattr(pending, "get_for_confirm", _boom)
    monkeypatch.setattr("shp_ai.assistant.conversations.feedback", _boom)
    deps.db.conversations.insert_one({"_id": "c1", "userSubject": "patient-1", "kind": "booking-bot"})
    deps.db.pending_actions.insert_one({"_id": "a1", "conversationId": "c1"})
    cases = [
        ("/api/v1/ai/booking/chat", {"message": "đặt lịch"}, "ai-query"),
        ("/api/v1/ai/booking/actions/a1/confirm", None, "update"),
        ("/api/v1/ai/messages/m1/feedback", {"rating": "up"}, "update"),
    ]
    with tc:
        for path, body, action in cases:
            deps.db.outbox.delete_many({})
            r = tc.post(path, headers={**bearer(**PATIENT), "Idempotency-Key": "k"}, json=body)
            assert r.status_code == 500, r.text
            _one(deps, "error", action, "request-failed")


def _job(deps: Deps) -> None:
    deps.db[jobs.COLLECTION].insert_one({"_id": JOB, "patientId": PID, "status": "needs-review"})


@pytest.mark.parametrize(
    ("method", "path", "action"),
    [
        ("get", f"/api/v1/ai/extractions?patient={PID}", "search"),
        ("get", "/api/v1/ai/extractions", "search"),
        ("get", f"/api/v1/ai/extractions/{JOB}", "read"),
        ("post", f"/api/v1/ai/extractions/{JOB}/review", "update"),
    ],
)
def test_extraction_care_check_failure_is_audited(api: Api, method: str, path: str, action: str) -> None:
    tc, deps = _quiet(api, directory=BrokenCare({}, set()))
    _job(deps)
    body = {"json": {"decision": "rejected", "fields": []}} if method == "post" else {}
    with tc:
        assert tc.request(method, path, headers=bearer(**DOCTOR), **body).status_code == 500
    _one(deps, "error", action, "request-failed")


def test_unlinked_account_refusal_is_denied(api: Api) -> None:
    directory = BrokenCare({}, set())
    directory.error = ShpError("forbidden")
    tc, deps = api(directory=directory)
    _job(deps)
    with tc:
        assert tc.get(f"/api/v1/ai/extractions/{JOB}", headers=bearer(**DOCTOR)).status_code == 403
    _one(deps, "denied", "read", "forbidden")


def test_retry_lookup_failure_is_audited(api: Api, monkeypatch: pytest.MonkeyPatch) -> None:
    tc, deps = _quiet(api)
    monkeypatch.setattr(api_extraction, "get_job", _boom)
    with tc:
        assert tc.post(f"/api/v1/ai/extractions/{JOB}/retry", headers=bearer(**ADMIN)).status_code == 500
    _one(deps, "error", "update", "request-failed")


def test_review_idempotency_conflict_is_audited(api: Api, monkeypatch: pytest.MonkeyPatch) -> None:
    def conflict(*_a: Any, **_k: Any) -> Any:
        raise ShpError("idempotency-key-reused")

    tc, deps = api()
    _job(deps)
    monkeypatch.setattr(Idempotency, "begin", conflict)
    with tc:
        r = tc.post(
            f"/api/v1/ai/extractions/{JOB}/review",
            headers={**bearer(**DOCTOR), "Idempotency-Key": "k"},
            json={"decision": "rejected", "fields": []},
        )
        assert (r.status_code, r.json()["code"]) == (422, "idempotency-key-reused"), r.text
    record = _one(deps, "error", "update", "idempotency-key-reused")
    assert record["patientId"] == PID and record["purposeOfUse"] == "TREAT"


REVIEW = {"decision": "accepted", "fields": [{"name": "glucose", "value": 6.1, "unit": "mmol/L"}]}


def _audit_down(monkeypatch: pytest.MonkeyPatch) -> None:
    def down(*_a: Any, **_k: Any) -> Any:
        raise RuntimeError("audit store down")

    monkeypatch.setattr(mongo, "add_to_outbox", down)


def test_bad_cursor_is_a_pure_input_error_before_the_care_check(api: Api) -> None:
    tc, deps = _quiet(api, directory=BrokenCare({}, set()))
    with tc:
        r = tc.get(f"/api/v1/ai/extractions?patient={PID}&cursor=%21%21", headers=bearer(**DOCTOR))
    assert (r.status_code, r.json()["code"]) == (400, "validation-failed"), r.text
    assert _records(deps) == []


@pytest.mark.parametrize(
    ("method", "path", "headers"),
    [
        ("get", "/api/v1/ai/usage", PATIENT),
        ("get", f"/api/v1/ai/extractions/{JOB}", PATIENT),
    ],
)
def test_refusal_keeps_its_status_when_the_audit_cannot_be_written(
    api: Api, monkeypatch: pytest.MonkeyPatch, caplog: pytest.LogCaptureFixture, method: str, path: str, headers: Any
) -> None:
    tc, deps = _quiet(api)
    _audit_down(monkeypatch)
    with tc:
        r = tc.request(method, path, headers=bearer(**headers))
    assert (r.status_code, r.json()["code"]) == (403, "forbidden"), r.text
    assert any(x.levelname == "ERROR" and "audit" in x.getMessage() for x in caplog.records)


def test_not_found_keeps_its_status_when_the_audit_cannot_be_written(api: Api, monkeypatch: pytest.MonkeyPatch) -> None:
    tc, deps = _quiet(api)
    _audit_down(monkeypatch)
    with tc:
        r = tc.get("/api/v1/ai/conversations/nope", headers=bearer(**DOCTOR))
    assert (r.status_code, r.json()["code"]) == (404, "not-found"), r.text


def test_summary_refused_by_clinical_is_denied(api: Api) -> None:
    tc, deps, _, _ = summary_api(api, deny=True)
    with tc:
        r = tc.post(SUMMARY_URL, json={}, headers={**bearer(**DOCTOR), "Idempotency-Key": "k"})
    assert r.status_code == 403, r.text
    _one(deps, "denied", "ai-summary", "no-care-relationship")


def test_review_refused_by_clinical_is_denied(api: Api, monkeypatch: pytest.MonkeyPatch) -> None:
    tc, deps, *_ = _setup(api)
    job_id = _seed_job(deps, patient_id=PID_CARE)

    def refuse(*_a: Any, **_k: Any) -> Any:
        raise ShpError("forbidden")

    monkeypatch.setattr(api_extraction, "_create_clinical_observations", refuse)
    with tc:
        r = tc.post(
            f"/api/v1/ai/extractions/{job_id}/review",
            json=REVIEW,
            headers={**bearer(**DOCTOR), "Idempotency-Key": "k"},
        )
    assert r.status_code == 403, r.text
    _one(deps, "denied", "update", "forbidden")


@pytest.mark.parametrize("code", ["Nguyen Van A " * 30, "Nguyen-Van-A"])
def test_unknown_upstream_code_is_not_the_audit_reason(api: Api, code: str) -> None:
    tc, deps, *_ = _setup(api, reject_422_code=code)
    job_id = _seed_job(deps, patient_id=PID_CARE)
    with tc:
        r = tc.post(
            f"/api/v1/ai/extractions/{job_id}/review",
            json=REVIEW,
            headers={**bearer(**DOCTOR), "Idempotency-Key": "k"},
        )
    assert r.status_code == 422, r.text
    _one(deps, "error", "update", "upstream-error")


def test_confirm_refused_by_scheduling_is_denied(api: Api, monkeypatch: pytest.MonkeyPatch) -> None:
    tc, deps = api()
    deps.db.conversations.insert_one({"_id": "c1", "userSubject": PATIENT["sub"], "kind": api_booking.KIND})
    action = {"_id": "a1", "conversationId": "c1", "tool": pending.CANCEL, "arguments": {}}
    action["arguments"] = {"appointmentId": "x"}
    deps.db.pending_actions.insert_one(action)

    def refuse(*_a: Any, **_k: Any) -> Any:
        raise ShpError("forbidden")

    monkeypatch.setattr(pending, "get_for_confirm", lambda *_a: action)
    monkeypatch.setattr(api_booking, "_resolve_patient_id", lambda *_a: (PID, None))
    monkeypatch.setattr(SchedulingClient, "cancel", refuse)
    with tc:
        r = tc.post("/api/v1/ai/booking/actions/a1/confirm", headers={**bearer(**PATIENT), "Idempotency-Key": "k"})
    assert r.status_code == 403, r.text
    _one(deps, "denied", "update", "forbidden")


@pytest.mark.parametrize(("value", "kept"), [("Nguyen Van A", False), ("4bf92f3577b34da6a3ce929d0e0e4736", True)])
def test_only_a_trace_id_is_taken_from_the_request_id_header(api: Api, value: str, kept: bool) -> None:
    tc, deps = api()
    with tc:
        tc.get("/api/v1/ai/usage", headers={**bearer(**PATIENT), "X-Request-Id": value})
    record = _one(deps, "denied", "read", "forbidden-role")
    assert record.get("traceId") == (value if kept else None)


def test_get_job_that_cannot_be_shown_is_one_error_not_a_success(api: Api) -> None:
    tc, deps = _quiet(api)
    _job(deps)  # no documentId: the answer cannot be built
    with tc:
        assert tc.get(f"/api/v1/ai/extractions/{JOB}", headers=bearer(**DOCTOR)).status_code == 500
    _one(deps, "error", "read", "request-failed")


def test_list_that_cannot_be_shown_is_one_error_not_a_success(api: Api) -> None:
    tc, deps = _quiet(api)
    _job(deps)
    deps.db[jobs.COLLECTION].update_one({"_id": JOB}, {"$set": {"createdAt": datetime.now(UTC)}})
    with tc:
        assert tc.get(f"/api/v1/ai/extractions?patient={PID}", headers=bearer(**DOCTOR)).status_code == 500
    _one(deps, "error", "search", "request-failed")


def test_each_idempotent_replay_is_its_own_access(api: Api, monkeypatch: pytest.MonkeyPatch) -> None:
    tc, deps = api()
    _job(deps)
    monkeypatch.setattr(Idempotency, "begin", lambda *_a, **_k: {"body": {"id": JOB}})
    with tc:
        for _ in range(2):
            r = tc.post(
                f"/api/v1/ai/extractions/{JOB}/review",
                headers={**bearer(**DOCTOR), "Idempotency-Key": "k"},
                json={"decision": "rejected", "fields": []},
            )
            assert r.status_code == 200, r.text
    assert [(a["outcome"], a["reason"]) for a in _records(deps)] == [("success", "idempotent-replay")] * 2


def test_stream_abandoned_before_the_client_reads_is_still_audited(api: Api, monkeypatch: pytest.MonkeyPatch) -> None:
    captured = _capture_stream(monkeypatch)
    tc, deps = api()
    with tc:
        indexed(deps)
        assert tc.post(ASK, json={"question": QUESTION}, headers={**bearer(**DOCTOR), **SSE}).status_code == 200
        captured[0].close()  # the client went away before the first chunk was read
    assert [(a["action"], a["outcome"]) for a in _records(deps)] == [("ai-query", "error")]


def test_kb_replace_miss_writes_the_audit_off_the_event_loop(api: Api, monkeypatch: pytest.MonkeyPatch) -> None:
    on_loop: list[bool] = []
    real = mongo.add_to_outbox

    def spy(*a: Any, **k: Any) -> Any:
        try:
            asyncio.get_running_loop()
            on_loop.append(True)
        except RuntimeError:
            on_loop.append(False)
        return real(*a, **k)

    monkeypatch.setattr(mongo, "add_to_outbox", spy)
    tc, deps = api()
    files = {"file": ("a.txt", b"x", "text/plain")}
    with tc:
        r = tc.put("/api/v1/ai/kb/documents/x", files=files, headers=bearer(**ADMIN))
    assert r.status_code == 404, r.text
    assert on_loop == [False]


def _fail(*_a: Any, **_k: Any) -> Any:
    raise TypeError("cannot be shown")


def _leave_stream(tc: TestClient, spec: str, last: bytes | None = None) -> tuple[int, int]:
    """One SSE ask through ASGI by a client that leaves after the headers, or after the message holding `last`.
    Returns the status and the thread of the event loop."""
    body = json.dumps({"question": QUESTION}).encode()
    headers = {**bearer(**DOCTOR), **SSE, "Content-Type": "application/json", "Content-Length": str(len(body))}
    scope = {
        "type": "http",
        "asgi": {"version": "3.0", "spec_version": spec},
        "http_version": "1.1",
        "method": "POST",
        "scheme": "http",
        "path": ASK,
        "raw_path": ASK.encode(),
        "root_path": "",
        "query_string": b"",
        "headers": [(k.lower().encode(), v.encode()) for k, v in headers.items()],
        "client": ("127.0.0.1", 1),
        "server": ("testserver", 80),
    }

    async def drop_after_headers() -> tuple[int, int]:
        gone = asyncio.Event()
        sent = False
        status = 0

        async def receive() -> dict[str, Any]:
            nonlocal sent
            if not sent:
                sent = True
                return {"type": "http.request", "body": body, "more_body": False}
            await gone.wait()
            return {"type": "http.disconnect"}

        async def send(message: MutableMapping[str, Any]) -> None:
            nonlocal status
            if message["type"] == "http.response.start":
                status = message["status"]
                if last is not None:
                    return
            elif last is not None and last not in message.get("body", b""):
                return
            gone.set()
            if spec == "2.4":
                raise OSError("client gone")
            await asyncio.Event().wait()  # the client never reads: only the disconnect ends the request

        try:
            await asyncio.wait_for(tc.app(scope, receive, send), 10)
        except ClientDisconnect:
            pass
        return status, threading.get_ident()

    assert tc.portal is not None
    return tc.portal.call(drop_after_headers)


@pytest.mark.parametrize("spec", ["2.3", "2.4"])
def test_stream_client_gone_after_the_headers_is_settled_off_the_loop(
    api: Api, monkeypatch: pytest.MonkeyPatch, spec: str
) -> None:
    tc, deps = api()
    threads: list[int] = []
    real = mongo.add_to_outbox

    def spy(*a: Any, **k: Any) -> Any:
        threads.append(threading.get_ident())
        return real(*a, **k)

    monkeypatch.setattr(mongo, "add_to_outbox", spy)
    with tc:
        indexed(deps)
        status, loop_thread = _leave_stream(tc, spec)
        # the record is there when the request ends, without waiting for the garbage collector
        records = _records(deps)
    assert status == 200
    assert [(a["action"], a["outcome"]) for a in records] == [("ai-query", "error")]
    assert threads and loop_thread not in threads


@pytest.mark.parametrize("spec", ["2.3", "2.4"])
def test_stream_left_after_a_token_is_settled_when_closing_the_provider_fails(
    api: Api, monkeypatch: pytest.MonkeyPatch, caplog: pytest.LogCaptureFixture, spec: str
) -> None:
    real = ask_stream

    def close_fails(*a: Any, **k: Any) -> Any:
        try:
            yield from real(*a, **k)
        finally:
            raise RuntimeError("provider stream did not close")

    monkeypatch.setattr("shp_ai.api_assistant.ask_stream", close_fails)
    tc, deps = api(providers=fake_providers(deepseek=FakeProvider("deepseek", reply=grounded, chunk_size=5)))
    with tc:
        indexed(deps)
        status, _ = _leave_stream(tc, spec, last=b"event: token")  # a RuntimeError here would replace the disconnect
        records = _records(deps)
    assert status == 200
    assert [(a["action"], a["outcome"]) for a in records] == [("ai-query", "error")]
    assert "could not close the provider stream: RuntimeError" in caplog.text


def test_stream_that_cannot_send_its_last_events_is_one_error(api: Api, monkeypatch: pytest.MonkeyPatch) -> None:
    real = api_assistant._payload

    def unserialisable(*a: Any) -> dict[str, Any]:
        return {**real(*a), "citations": [{"at": datetime.now(UTC)}]}

    monkeypatch.setattr(api_assistant, "_payload", unserialisable)
    tc, deps = api()
    with tc:
        indexed(deps)
        r = tc.post(ASK, json={"question": QUESTION}, headers={**bearer(**DOCTOR), **SSE})
    assert r.text.rstrip().endswith('event: error\ndata: {"code": "ai-unavailable"}'), r.text
    assert [(a["action"], a["outcome"]) for a in _records(deps)] == [("ai-query", "error")]


def test_summary_replay_that_cannot_be_built_is_one_error(api: Api) -> None:
    tc, deps, _, _ = summary_api(api)
    headers = {**bearer(**DOCTOR), "Idempotency-Key": "k"}
    with tc:
        assert tc.post(SUMMARY_URL, json={}, headers=headers).status_code == 200
        deps.db[idempotency.COLLECTION].update_many({}, {"$set": {"response.body": None}})
        deps.db.outbox.delete_many({})
        with pytest.raises(TypeError):
            tc.post(SUMMARY_URL, json={}, headers=headers)
    _one(deps, "error", "ai-summary", "request-failed")


def test_review_replay_that_cannot_be_built_is_one_error(api: Api) -> None:
    tc, deps, *_ = _setup(api)
    job_id = _seed_job(deps, patient_id=PID_CARE)
    url = f"/api/v1/ai/extractions/{job_id}/review"
    headers = {**bearer(**DOCTOR), "Idempotency-Key": "k"}
    rejected = {"decision": "rejected", "fields": []}
    with tc:
        assert tc.post(url, json=rejected, headers=headers).status_code == 200
        deps.db[idempotency.COLLECTION].update_many({}, {"$set": {"response.body": None}})
        deps.db.outbox.delete_many({})
        with pytest.raises(TypeError):
            tc.post(url, json=rejected, headers=headers)
    _one(deps, "error", "update", "request-failed")


@pytest.mark.parametrize(
    ("method", "path", "call", "action"),
    [
        ("post", "/api/v1/ai/kb/documents", "upload", "create"),
        ("put", "/api/v1/ai/kb/documents/x", "replace", "update"),
        ("post", "/api/v1/ai/kb/documents/x/approve", "approve", "update"),
        ("post", "/api/v1/ai/kb/documents/x/retire", "retire", "delete"),
    ],
)
def test_kb_answer_that_cannot_be_built_is_one_error(
    api: Api, monkeypatch: pytest.MonkeyPatch, method: str, path: str, call: str, action: str
) -> None:
    monkeypatch.setattr(KnowledgeBase, call, lambda *_a, **_k: {"_id": "x"})
    monkeypatch.setattr(KnowledgeBase, "index_document", lambda *_a, **_k: None)
    monkeypatch.setattr(api_kb, "public", _fail)
    tc, deps = _quiet(api)
    kw: dict[str, Any] = {}
    if call in ("upload", "replace"):
        kw["files"] = {"file": ("a.txt", b"x", "text/plain")}
    if call == "upload":
        kw["data"] = {"title": "abc", "source": "abc", "department": "cardiology", "allowedRoles": "doctor"}
    with tc:
        assert tc.request(method, path, headers=bearer(**ADMIN), **kw).status_code == 500
    _one(deps, "error", action, "request-failed")


def test_booking_fallback_survives_an_audit_that_cannot_be_written(api: Api, monkeypatch: pytest.MonkeyPatch) -> None:
    def down(*_a: Any, **_k: Any) -> Any:
        raise BookingUnavailableError()

    monkeypatch.setattr(api_booking, "run_turn", down)
    monkeypatch.setattr(api_booking, "_resolve_patient_id", lambda *_a: (PID, None))
    tc, deps = _quiet(api)
    _audit_down(monkeypatch)
    with tc:
        r = tc.post("/api/v1/ai/booking/chat", json={"message": "hi"}, headers=bearer(**PATIENT))
    assert (r.status_code, r.json()["code"]) == (503, "ai-unavailable"), r.text
    assert "fallback" in r.json()
