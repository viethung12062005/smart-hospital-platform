"""AI7 `POST /api/v1/ai/booking/chat`, AI8 `POST /api/v1/ai/booking/actions/{actionId}/confirm` (12 §5, US-062)."""

import time
from collections.abc import Callable
from typing import Annotated, Any

from fastapi import APIRouter, Depends, FastAPI, Header, Request
from pydantic import BaseModel, Field

from shp_ai import main, name_lookup, usage
from shp_ai.assistant import conversations as conv
from shp_ai.booking import pending, service
from shp_ai.booking.scheduling import SchedulingClient, SlotConflictError
from shp_ai.booking.service import TASK, BookingUnavailableError, format_slot, run_turn
from shp_ai.deps import Deps, audit_failure, failures_audited, record_audit, refusal_hook, safe_audit
from shp_ai.llm_config import cost_usd
from shp_ai.name_lookup import NameLookup
from shp_platform import audit
from shp_platform.errors import ShpError
from shp_platform.llm import ChatMessage
from shp_platform.security import Authenticator, Principal

BOOKING_FORM_FALLBACK = {"type": "booking-form", "url": "/booking"}

KIND = "booking-bot"
UNAVAILABLE_FALLBACK = {"type": "booking-form", "url": "/booking"}


class ChatBody(BaseModel):
    conversationId: str | None = Field(default=None, max_length=64)  # noqa: N815 - per the API contract
    message: str = Field(min_length=1, max_length=1000)


def ensure_indexes(db: Any) -> None:
    pending.ensure_indexes(db)


def _resolve_patient_id(d: Deps, p: Principal) -> tuple[str, bool]:
    """Resolve FHIR Patient UUID from identity directory when available; fall back to token subject in unit tests.
    The flag is False when the identity lookup failed."""
    try:
        fu = d.directory.fhir_user(p)
        if isinstance(fu, str) and fu.startswith("Patient/"):
            return fu.split("/", 1)[1], True
    except ShpError:
        return p.subject, False
    return p.subject, True


def register(app: FastAPI, deps: Callable[[], Deps], auth: Authenticator) -> None:
    r = APIRouter(prefix="/api/v1/ai/booking")
    # Chatbot and Appointment are clinical (matrix.yaml header, line 30: admin/dpo never touch clinical data).
    # Refusing admin/dpo that also hold the patient role is this service's reading of that rule (see api_extraction).
    patient = auth.require_roles("patient", clinical=True, on_deny=refusal_hook(deps, "ai-query", "Chatbot"))
    patient_confirm = auth.require_roles(
        "patient", clinical=True, on_deny=refusal_hook(deps, "update", "PendingAction")
    )

    @r.post("/chat")
    @failures_audited(deps, "ai-query", "Conversation")
    def chat(request: Request, body: ChatBody, p: Annotated[Principal, Depends(patient)]) -> dict[str, Any]:
        d = deps()
        cid = conv.open_conversation(d.db, p.subject, body.conversationId, KIND)
        convo_doc = d.db.conversations.find_one({"_id": cid}) or {}
        raw_prior = convo_doc.get("lastOptions")
        prior_options: list[dict[str, str]] = (
            [x for x in raw_prior if isinstance(x, dict)] if isinstance(raw_prior, list) else []
        )
        raw_booked = convo_doc.get("lastBookedAppointmentId")
        last_booked_appointment_id = raw_booked.strip() if isinstance(raw_booked, str) and raw_booked.strip() else None
        raw_choices = convo_doc.get("cancelChoices")
        prior_cancel_choices: list[str] = (
            [x for x in raw_choices if isinstance(x, str) and x] if isinstance(raw_choices, list) else []
        )
        history = [
            ChatMessage(m["role"], m["content"])
            for m in d.db.messages.find({"conversationId": cid, "role": {"$in": ["user", "assistant"]}}).sort(
                "createdAt", 1
            )
        ]
        deadline = time.monotonic() + service.TOTAL_TIMEOUT_SECONDS
        patient_id, identity_known = _resolve_patient_id(d, p)

        def start_names() -> NameLookup:
            if not identity_known:  # the name lookup starts with the identity call that just failed
                raise ShpError("dependency-unavailable")
            return name_lookup.start(d.directory, p)

        scheduling = SchedulingClient(
            d.settings.scheduling_url,
            lambda: p.token,
            d.extras.get("scheduling_http"),
            clinical_url=d.settings.clinical_url,
            clinical_http=d.extras.get("clinical_http"),
        )
        try:
            turn = run_turn(
                d.router,
                scheduling,
                patient_id,
                history,
                body.message,
                prior_options=prior_options,
                last_booked_appointment_id=last_booked_appointment_id,
                prior_cancel_choices=prior_cancel_choices,
                names=start_names,
                deadline=deadline,
            )
        except BookingUnavailableError:
            safe_audit(
                d,
                p,
                request,
                action="ai-query",
                resource=audit.path_resource("Conversation", cid),
                outcome="error",
                reason="all models unavailable",
            )
            # AC-14.3: the web app opens the normal booking form when the bot cannot answer (12-api-ai, AI7).
            raise ShpError("ai-unavailable", extensions={"fallback": BOOKING_FORM_FALLBACK}) from None
        cfg = d.extras["llm_config"]
        for attempt in turn.attempts:
            usage.record(
                d.db, TASK, attempt, cost_usd(cfg, attempt.provider, attempt.tokens_in, attempt.tokens_out), "patient"
            )
        conv.add_message(d.db, cid, "user", body.message)
        conv.add_message(d.db, cid, "assistant", turn.reply)
        convo_set: dict[str, Any] = {}
        convo_unset: dict[str, str] = {}
        if turn.options:
            convo_set["lastOptions"] = [
                {"slotId": o.slot_id, "label": o.label, "summary": o.summary} for o in turn.options
            ]
        if turn.cancel_choices:
            convo_set["cancelChoices"] = turn.cancel_choices
        elif prior_cancel_choices:
            convo_unset["cancelChoices"] = ""
        if turn.proposal is not None and turn.proposal.tool == pending.BOOK:
            # A newer, still unconfirmed booking makes "the one just booked" ambiguous.
            convo_unset["lastBookedAppointmentId"] = ""
        if convo_set or convo_unset:
            update: dict[str, Any] = {}
            if convo_set:
                update["$set"] = convo_set
            if convo_unset:
                update["$unset"] = convo_unset
            d.db.conversations.update_one({"_id": cid}, update)
        action_payload = None
        if turn.proposal is not None:
            action = pending.create(d.db, cid, turn.proposal.tool, turn.proposal.arguments)
            action_payload = {
                "actionId": action["_id"],
                "summary": turn.proposal.summary,
                "expiresAt": action["expiresAt"].isoformat().replace("+00:00", "Z"),
            }
        record_audit(
            d,
            p,
            request,
            action="ai-query",
            resource=audit.path_resource("Conversation", cid),
            reason=f"rounds={turn.rounds_used}",
        )
        return {
            "conversationId": cid,
            "reply": turn.reply,
            "options": [{"slotId": o.slot_id, "label": o.label} for o in turn.options],
            "pendingAction": action_payload,
        }

    @r.post("/actions/{action_id}/confirm")
    @failures_audited(deps, "update", "PendingAction")
    def confirm(
        request: Request,
        action_id: str,
        p: Annotated[Principal, Depends(patient_confirm)],
        idempotency_key: Annotated[str | None, Header()] = None,
    ) -> dict[str, Any]:
        d = deps()
        # the conversation owner is identified by the conversationId stored in the action; find the patient's
        # existing conversation with the bot
        own_convo_ids = {c["_id"] for c in d.db.conversations.find({"userSubject": p.subject, "kind": KIND})}
        action = d.db.pending_actions.find_one({"_id": action_id})
        if action is None or action["conversationId"] not in own_convo_ids:
            # refused without touching the action: audited as denied (15 §6), the id is not put in the audit
            safe_audit(
                d,
                p,
                request,
                action="update",
                resource="PendingAction",
                outcome="denied",
                reason="not-owner" if action else "not-found",
            )
            raise ShpError("forbidden" if action else "not-found")
        if not idempotency_key:  # after ownership, so a refusal to a stranger never carries the id
            safe_audit(
                d,
                p,
                request,
                action="update",
                resource=audit.path_resource("PendingAction", action_id),
                outcome="error",
                reason="idempotency-key-required",
            )
            raise ShpError("idempotency-key-required")
        try:
            action = pending.get_for_confirm(d.db, action_id, action["conversationId"])
        except ShpError as exc:
            safe_audit(
                d,
                p,
                request,
                action="update",
                resource="PendingAction",
                outcome="denied",
                reason=exc.info.code,
            )
            raise
        patient_id, _ = _resolve_patient_id(d, p)
        scheduling = SchedulingClient(
            d.settings.scheduling_url,
            lambda: p.token,
            d.extras.get("scheduling_http"),
            clinical_url=d.settings.clinical_url,
            clinical_http=d.extras.get("clinical_http"),
        )
        try:
            if action["tool"] == pending.BOOK:
                target_patient = action["arguments"].get("patientId") or patient_id
                result = scheduling.book(
                    action["arguments"]["slotId"], target_patient, action["arguments"].get("comment"), idempotency_key
                )
            else:
                etag = request.headers.get("if-match")
                result = scheduling.cancel(action["arguments"]["appointmentId"], etag, idempotency_key)
        except SlotConflictError as exc:
            record_audit(
                d,
                p,
                request,
                action="update",
                resource=audit.path_resource("PendingAction", action_id),
                outcome="denied",
            )
            return {
                "status": "conflict",
                "options": [{"slotId": s.get("id"), "label": format_slot(s).label} for s in exc.suggestions[:3]],
            }
        except ShpError as exc:
            audit_failure(
                d,
                p,
                request,
                exc,
                fallback=exc.info.code,
                action="update",
                resource=audit.path_resource("PendingAction", action_id),
            )
            request.state.audited = True
            raise
        pending.mark_confirmed(d.db, action_id)
        if action["tool"] == pending.BOOK:
            booked_id = str(result.get("id") or "").strip() if isinstance(result, dict) else ""
            if booked_id:
                d.db.conversations.update_one(
                    {"_id": action["conversationId"]},
                    {"$set": {"lastBookedAppointmentId": booked_id}},
                )
        else:
            cancelled_id = str(action["arguments"].get("appointmentId") or "").strip()
            if cancelled_id:
                d.db.conversations.update_one(
                    {"_id": action["conversationId"], "lastBookedAppointmentId": cancelled_id},
                    {"$unset": {"lastBookedAppointmentId": ""}},
                )
        record_audit(d, p, request, action="update", resource=audit.path_resource("PendingAction", action_id))
        return {"status": "done", "result": result}

    app.include_router(r)


main.EXTRA_ROUTERS.append(register)
