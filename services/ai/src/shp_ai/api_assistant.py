"""AI1 (ask the assistant, JSON or SSE), AI2 (feedback), AI3 (history), AI10 (usage) — 12 §2, §6."""

import json
import logging
import time
from collections.abc import Callable, Generator, Iterator
from datetime import date
from typing import Annotated, Any, Literal

import anyio
from fastapi import APIRouter, Depends, FastAPI, Query, Request, Response
from fastapi.concurrency import run_in_threadpool
from fastapi.responses import JSONResponse, StreamingResponse
from pydantic import BaseModel, Field
from starlette.types import Receive, Send
from starlette.types import Scope as Scope_

from shp_ai import main, name_lookup, usage
from shp_ai.assistant import conversations as conv
from shp_ai.assistant.service import (
    DISCLAIMER,
    NO_ANSWER,
    TASK,
    AskEvent,
    AskResult,
    FinalEvent,
    ResetEvent,
    TokenEvent,
    ask,
    ask_stream,
)
from shp_ai.deps import Deps, audit_miss, failures_audited, record_audit, refusal_hook, safe_audit
from shp_ai.kb.index import HOSPITAL_WIDE, Scope
from shp_ai.llm_config import cost_usd
from shp_ai.name_lookup import QUESTION_WITHHELD, NameLookup
from shp_platform import audit
from shp_platform.errors import ShpError, error_info, problem_response
from shp_platform.pii import redact
from shp_platform.security import Authenticator, Principal

LOG = logging.getLogger("shp.ai.assistant")


class AskBody(BaseModel):
    conversationId: str | None = Field(default=None, max_length=64)  # noqa: N815 - field name per the contract
    # 3-1,000 length check happens in the guardrail (returns answered=false)
    question: str = Field(min_length=1, max_length=2000)
    department: str | None = Field(default=None, pattern=r"^[a-z][a-z-]{1,40}$")


class FeedbackBody(BaseModel):
    rating: Literal["up", "down"]
    comment: str | None = Field(default=None, max_length=500)


def _payload(res: AskResult, conversation_id: str, message_id: str, cost: float) -> dict[str, Any]:
    r = res.router
    out: dict[str, Any] = {
        "conversationId": conversation_id,
        "messageId": message_id,
        "answer": res.answer if res.answered else (res.answer if res.mode != "retrieval-only" else ""),
        "citations": res.citations,
        "answered": res.answered,
        "disclaimer": DISCLAIMER,
    }
    if res.mode in ("retrieval-only", "no-context"):
        out["mode"] = res.mode
    if res.guardrail != "passed":
        out["guardrail"] = res.guardrail
    if r is not None and r.answered:
        out["model"] = {"provider": r.provider, "name": r.model, "fallbackLevel": r.fallback_level}
        out["usage"] = {"inputTokens": r.tokens_in, "outputTokens": r.tokens_out, "costUsd": cost}
    return out


def _ev(name: str, data: Any) -> bytes:
    return f"event: {name}\ndata: {json.dumps(data, ensure_ascii=False)}\n\n".encode()


def _tail(payload: dict[str, Any]) -> Iterator[bytes]:
    """The events that close a stream: the citations, then `done` with everything except answer and citations."""
    yield _ev("citations", payload["citations"])
    yield _ev("done", {k: v for k, v in payload.items() if k not in ("answer", "citations")})


class _Decision:
    """The one audit event of an assistant ask, shared by its paths (a flag held by the request, not nested try
    blocks). `settling` is set once `settle` starts; `audited` once `settle` reaches its own audit record, after which a
    failure adds no event: that record is written, or it is not and the caller gets the failure as before."""

    def __init__(self) -> None:
        self.settling = False
        self.audited = False


class _ClosingStreamingResponse(StreamingResponse):
    """Closes its generator when the response ends, also when the client left. The `finally` of the generator settles
    the ask with blocking calls, so it must not wait for the garbage collector or run on the event loop."""

    def __init__(
        self,
        content: Generator[bytes, None, None],
        media_type: str | None = None,
        headers: dict[str, str] | None = None,
    ) -> None:
        super().__init__(content, media_type=media_type, headers=headers)
        self._content = content

    async def __call__(self, scope: Scope_, receive: Receive, send: Send) -> None:
        try:
            await super().__call__(scope, receive, send)
        finally:
            with anyio.CancelScope(shield=True):
                try:
                    await run_in_threadpool(self._content.close)
                except Exception as exc:  # noqa: BLE001 - never replaces what ended the response
                    LOG.warning("could not close the assistant stream: %s", type(exc).__name__)


def _audit_failed_ask(d: Deps, p: Principal, request: Request, cid: str, reason: str) -> None:
    """The error event of an ask that is about to fail. It runs on a path that already raises, so a failure to write
    it is logged and never replaces the error the caller gets. The log names the exception type only: no question
    text and no ids."""
    try:
        record_audit(
            d,
            p,
            request,
            action="ai-query",
            resource=audit.path_resource("Conversation", cid),
            outcome="error",
            reason=reason,
        )
    except Exception as exc:  # noqa: BLE001 - the original error is the one the caller must see
        LOG.warning("could not audit a failed assistant request (%s): %s", reason, type(exc).__name__)


def register(app: FastAPI, deps: Callable[[], Deps], auth: Authenticator) -> None:
    r = APIRouter(prefix="/api/v1/ai")
    # Assistant and Chatbot are clinical (matrix.yaml header, line 30: admin/dpo never touch clinical data).
    # Refusing admin/dpo that also hold a clinical role is this service's reading of that rule (see api_extraction).
    staff = auth.require_roles("doctor", "nurse", clinical=True, on_deny=refusal_hook(deps, "ai-query", "Assistant"))
    owner_read = auth.require_roles(
        "doctor", "nurse", "patient", clinical=True, on_deny=refusal_hook(deps, "read", "Conversation")
    )
    owner_write = auth.require_roles(
        "doctor", "nurse", "patient", clinical=True, on_deny=refusal_hook(deps, "update", "Message")
    )

    def masked(question: str, names: NameLookup) -> str:
        """The question as it is stored: never with a name that could not be masked, and without waiting for the lookup
        (it has finished whenever a model was called)."""
        known = names.ready()
        return QUESTION_WITHHELD if known is None else redact(question, {"PERSON": known}).text

    def settle(
        d: Deps,
        p: Principal,
        request: Request,
        body: AskBody,
        cid: str,
        res: AskResult,
        role: str,
        names: NameLookup,
        decision: _Decision,
        outcome: str = "",
        frames: list[bytes] | None = None,
    ) -> dict[str, Any]:
        """Usage rows, stored messages and the audit record of one ask, whatever the transport. Returns the payload."""
        cfg = d.extras["llm_config"]
        cost = 0.0
        for attempt in res.attempts:
            c = cost_usd(cfg, attempt.provider, attempt.tokens_in, attempt.tokens_out)
            cost += c
            usage.record(d.db, TASK, attempt, c, role)
        r_ = res.router
        conv.add_message(d.db, cid, "user", masked(body.question, names))
        mid = conv.add_message(
            d.db,
            cid,
            "assistant",
            res.answer,
            citations=res.citations,
            guardrail=res.guardrail,
            promptVersion=res.prompt_version,
            model=r_.model if r_ else None,
            provider=r_.provider if r_ else None,
            fallbackLevel=r_.fallback_level if r_ else None,
            mode=res.mode,
            tokens={"in": r_.tokens_in, "out": r_.tokens_out} if r_ else None,
            costUsd=round(cost, 6),
            latencyMs=r_.latency_ms if r_ else None,
        )
        if res.budget_exceeded:  # refused by the daily budget: no model answered, so this ask is an error
            outcome, reason = "error", "budget-exceeded"
        else:
            outcome = outcome or ("denied" if res.guardrail.startswith("blocked") else "success")
            reason = (
                f"mode={res.mode} guardrail={res.guardrail} provider={r_.provider if r_ else '-'} "
                f"fallback={r_.fallback_level if r_ else '-'} tokens={(r_.tokens_in + r_.tokens_out) if r_ else 0}"
            )[:200]
        payload = _payload(res, cid, mid, round(cost, 6))
        if frames is not None:  # a stream: its last events are serialised before success is recorded
            frames.extend(_tail(payload))
        decision.audited = True  # from here a failure adds no event: this record is written, or the failure stands
        request.state.audited = True  # the same for `failures_audited`
        record_audit(
            d,
            p,
            request,
            action="ai-query",
            resource=audit.path_resource("Conversation", cid),
            outcome=outcome,
            reason=reason,
        )
        return payload

    def settle_or_fail(
        d: Deps,
        p: Principal,
        request: Request,
        body: AskBody,
        cid: str,
        res: AskResult,
        role: str,
        names: NameLookup,
        decision: _Decision,
        outcome: str = "",
        frames: list[bytes] | None = None,
    ) -> dict[str, Any]:
        """`settle`. A failure before its own audit record is recorded as the one error event of the ask."""
        decision.settling = True
        try:
            return settle(d, p, request, body, cid, res, role, names, decision, outcome, frames)
        except Exception:
            if not decision.audited:
                _audit_failed_ask(d, p, request, cid, "settle-failed")
            raise

    def budget_response(request: Request, res: AskResult) -> JSONResponse:
        resp = problem_response(request, error_info("ai-budget-exceeded"))
        body_ = json.loads(bytes(resp.body))
        body_.update({"mode": "retrieval-only", "citations": res.citations})
        keep = {k: v for k, v in resp.headers.items() if k.lower() in ("x-request-id", "retry-after")}
        return JSONResponse(body_, status_code=503, headers=keep, media_type="application/problem+json")

    def apply_retired_notice(d: Deps, body: AskBody, scope: Scope, res: AskResult) -> None:
        if res.answered or res.mode != "no-context":
            return
        retired = d.kb.find_retired_matches(body.question, scope.departments, scope.role)
        if retired:
            titles = ", ".join(f"«{x['title']}»" for x in retired)
            res.answer = (
                f"Cảnh báo: Tài liệu liên quan ({titles}) đã bị gỡ bỏ và không còn được áp dụng. "
                "Vui lòng không sử dụng phác đồ cũ này và liên hệ khoa hoặc quản trị viên để cập nhật bản mới nhất."
            )

    def sse_response(
        d: Deps, p: Principal, request: Request, body: AskBody, cid: str, scope: Scope, role: str, names: NameLookup
    ) -> Response:
        res = AskResult(False, NO_ANSWER, [])
        clock = d.extras.get("clock", time.monotonic)
        events = ask_stream(
            d.router,
            d.index,
            d.embedder,
            body.question,
            scope,
            res,
            clock,
            d.extras.get("on_first_token", usage.on_first_token),
            names,
        )
        decision = _Decision()
        try:
            first = next(events)  # blocks until the first token (or the end), so a 503 can still be a status code
        except BaseException as exc:
            events.close()
            names.cancel()
            if isinstance(exc, Exception):  # the stream never started: the one decision on this request is an error
                _audit_failed_ask(d, p, request, cid, "stream-failed-before-first-token")
            raise
        if isinstance(first, FinalEvent) and res.budget_exceeded:
            names.cancel()
            settle_or_fail(d, p, request, body, cid, res, role, names, decision)
            return budget_response(request, res)

        def body_iter() -> Generator[bytes, None, None]:
            shown = False
            try:
                yield b""  # primed below, so that closing an unread stream still runs the `finally`
                ev: AskEvent | None = first
                while ev is not None:
                    if isinstance(ev, TokenEvent):
                        shown = True
                        yield _ev("token", {"text": ev.text})
                    elif isinstance(ev, ResetEvent):
                        shown = False
                        usage.STREAM_RESETS.labels(reason=ev.reason, rule=ev.rule).inc()
                        yield _ev("reset", {})
                    else:
                        apply_retired_notice(d, body, scope, res)
                        if not shown and res.answer and res.mode in ("no-context", "guardrail"):
                            yield _ev("token", {"text": res.answer})  # no model ran: the fixed notice
                        frames: list[bytes] = []
                        settle_or_fail(d, p, request, body, cid, res, role, names, decision, frames=frames)
                        yield from frames
                        return
                    ev = next(events, None)
            except Exception as exc:  # noqa: BLE001 - the stream has started, the status code is already 200
                LOG.warning("assistant stream failed: %s", type(exc).__name__)
                yield _ev("error", {"code": "ai-unavailable"})
            finally:  # three independent steps: a failure in one never skips the next or replaces the first error
                try:
                    try:
                        events.close()
                    except Exception as exc:  # noqa: BLE001
                        LOG.warning("could not close the provider stream: %s", type(exc).__name__)
                finally:
                    try:
                        if not decision.settling:  # client left or stream broke before settling: tokens still count
                            try:
                                settle_or_fail(d, p, request, body, cid, res, role, names, decision, outcome="error")
                            except Exception as exc:  # noqa: BLE001
                                LOG.warning("could not settle aborted stream: %s", type(exc).__name__)
                    finally:
                        names.cancel()

        stream = body_iter()
        next(stream)
        return _ClosingStreamingResponse(
            stream,
            media_type="text/event-stream",
            headers={"Cache-Control": "no-cache", "X-Accel-Buffering": "no"},
        )

    @r.post("/assistant/ask", response_model=None)
    @failures_audited(deps, "ai-query", "Conversation")
    def ask_endpoint(
        request: Request, body: AskBody, p: Annotated[Principal, Depends(staff)]
    ) -> Response | dict[str, Any]:
        d = deps()
        own = d.directory.departments(p)
        if body.department and body.department != HOSPITAL_WIDE and body.department not in own:
            safe_audit(
                d,
                p,
                request,
                action="ai-query",
                resource="Assistant",
                outcome="denied",
                reason="department-not-permitted",
            )
            raise ShpError("forbidden")
        departments = (body.department,) if body.department else own
        role = "doctor" if "doctor" in p.roles else "nurse"
        cid = conv.open_conversation(d.db, p.subject, body.conversationId, "assistant")
        scope = Scope(role, departments)
        names = name_lookup.start(d.directory, p)  # after the checks that can refuse the request
        if "text/event-stream" in request.headers.get("accept", ""):
            return sse_response(d, p, request, body, cid, scope, role, names)
        decision = _Decision()
        try:
            res = ask(d.router, d.index, d.embedder, body.question, scope, names)
            apply_retired_notice(d, body, scope, res)
            payload = settle_or_fail(d, p, request, body, cid, res, role, names, decision)
        except Exception:
            # the conversation is already open: a failure before settling is recorded once, as an error
            if not decision.settling:
                _audit_failed_ask(d, p, request, cid, "ask-failed")
            raise
        finally:
            names.cancel()
        if res.budget_exceeded:
            return budget_response(request, res)
        return payload

    def _feedback(request: Request, message_id: str, body: FeedbackBody, p: Principal, replace: bool) -> Response:
        d = deps()
        try:
            conv.feedback(d.db, p.subject, message_id, body.rating, body.comment, replace)
        except ShpError as exc:
            audit_miss(d, p, request, exc, action="update", resource="Message")
            if exc.info.code != "not-found":
                safe_audit(d, p, request, action="update", resource="Message", outcome="error", reason=exc.info.code)
            raise
        record_audit(d, p, request, action="update", resource="Message")
        return Response(status_code=204)

    @r.post("/messages/{message_id}/feedback", status_code=204)
    @failures_audited(deps, "update", "Message")
    def feedback(
        request: Request, message_id: str, body: FeedbackBody, p: Annotated[Principal, Depends(owner_write)]
    ) -> Response:
        return _feedback(request, message_id, body, p, False)

    @r.put("/messages/{message_id}/feedback", status_code=204)
    @failures_audited(deps, "update", "Message")
    def feedback_update(
        request: Request, message_id: str, body: FeedbackBody, p: Annotated[Principal, Depends(owner_write)]
    ) -> Response:
        return _feedback(request, message_id, body, p, True)

    @r.get("/conversations")
    def conversations(
        request: Request,
        p: Annotated[Principal, Depends(owner_read)],
        kind: Literal["assistant", "booking-bot"] | None = None,
    ) -> dict[str, Any]:
        d = deps()
        try:
            items = conv.list_conversations(d.db, p.subject, kind)
        except Exception:
            # One decision, one event: a failed read is recorded as an error and not as a success.
            safe_audit(d, p, request, action="read", resource="Conversation", outcome="error", reason="query-failed")
            raise
        record_audit(d, p, request, action="read", resource="Conversation")
        return {"items": items}

    @r.get("/conversations/{conversation_id}")
    def conversation(
        request: Request, conversation_id: str, p: Annotated[Principal, Depends(owner_read)]
    ) -> dict[str, Any]:
        d = deps()
        try:
            found = conv.get_conversation(d.db, p.subject, conversation_id)
        except ShpError as exc:
            audit_miss(d, p, request, exc, action="read", resource="Conversation")
            raise
        except Exception:
            safe_audit(d, p, request, action="read", resource="Conversation", outcome="error", reason="query-failed")
            raise
        record_audit(d, p, request, action="read", resource="Conversation")
        return found

    @r.get("/usage")
    def usage_report(
        _: Annotated[Principal, Depends(auth.require_roles("admin", on_deny=refusal_hook(deps, "read", "AiUsage")))],
        from_: Annotated[date | None, Query(alias="from")] = None,
        to: date | None = None,
        groupBy: Literal["task", "model", "day"] = "task",  # noqa: N803
    ) -> dict[str, Any]:
        start, end = usage.default_range()
        return {"items": usage.summary(deps().db, from_ or start, to or end, groupBy)}

    app.include_router(r)


main.EXTRA_ROUTERS.append(register)
