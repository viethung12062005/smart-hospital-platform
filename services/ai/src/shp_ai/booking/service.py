"""The booking bot's tool loop (AI-29, AI-31; 12 §5, AC-14.1, AC-14.2).

- At most 6 tool calls per message, 10 seconds total (AC-14.2 loop limit).
- `search_slots`/`list_my_appointments` run immediately. `propose_booking`/`propose_cancel` do NOT execute: they
  only create
  `pending_actions` (TTL 5 minutes) and end the turn — the real action runs only at AI8 after user confirmation.
- Any model failure (the router cannot answer) → `BookingUnavailableError` so the API returns 503 with a fallback
  form (AC-14.3).
- The bot only sees the caller's own `patientId`; there is no tool to read clinical records (AC-14.2).
"""

import json
import re
import time
from dataclasses import dataclass, field
from datetime import date, datetime
from typing import Any
from zoneinfo import ZoneInfo

from shp_ai import prompts
from shp_ai.assistant.guardrails import check_input
from shp_ai.booking.scheduling import SchedulingClient
from shp_ai.booking.tools import (
    LIST_MY_APPOINTMENTS,
    PROPOSE_BOOKING,
    SEARCH_SLOTS,
    TOOL_SCHEMAS,
    ToolValidationError,
    validate_args,
)
from shp_platform.errors import ShpError
from shp_platform.llm import ChatMessage, Router
from shp_platform.llm.router import RouterResult

TASK = "booking-agent"
DISPLAY_TZ = ZoneInfo("Asia/Ho_Chi_Minh")  # slot times are always shown to the patient in local time
MAX_ROUNDS = 6
TOTAL_TIMEOUT_SECONDS = 10.0
DEFAULT_REPLY_NO_CONVERGENCE = (
    "Mình chưa chắc ý bạn, bạn có thể nói rõ chuyên khoa và thời gian muốn khám không? "
    "Hoặc vào trang đặt lịch để chọn trực tiếp."
)
# Patient-facing reply when no bookable slot remains (Vietnamese, kept as escapes: the repo is English-only).
NO_SLOTS_REPLY = (
    "M\u00ecnh ch\u01b0a t\u00ecm \u0111\u01b0\u1ee3c l\u1ecbch tr\u1ed1ng ph\u00f9 h\u1ee3p. "
    "B\u1ea1n th\u1eed \u0111\u1ed5i ng\u00e0y ho\u1eb7c chuy\u00ean khoa, ho\u1eb7c v\u00e0o trang \u0111\u1eb7t "
    "l\u1ecbch \u0111\u1ec3 ch\u1ecdn tr\u1ef1c ti\u1ebfp."
)


class BookingUnavailableError(Exception):
    """Every model in the chain failed (AC-14.3): the web falls back to the regular booking form."""


@dataclass
class Option:
    slot_id: str
    label: str


@dataclass
class PendingProposal:
    tool: str  # book_appointment | cancel_appointment
    arguments: dict[str, Any]
    summary: str


@dataclass
class TurnResult:
    reply: str
    options: list[Option] = field(default_factory=list)
    proposal: PendingProposal | None = None
    rounds_used: int = 0
    attempts: list[RouterResult] = field(default_factory=list)


_OFFSET = re.compile(r"[+-](\d{2})(?::?(\d{2}))?(?::?(\d{2}))?(?:[.,]\d+)?$")


def _offset_is_valid(start: str) -> bool:
    """fromisoformat accepts and normalises out-of-range offset parts (+00:99): reject them explicitly."""
    time_part = re.split(r"[T ]", start, maxsplit=1)[-1]
    match = _OFFSET.search(time_part)
    if match is None:
        return True  # "Z" or no offset: nothing to validate here (zone-less is rejected by the caller)
    hours, minutes, seconds = match.groups()
    return int(hours) <= 23 and int(minutes or 0) <= 59 and int(seconds or 0) <= 59


def _to_local(start: str) -> datetime | None:
    """The instant in the display timezone, or None when it cannot be converted (bad text, no zone, out of range)."""
    if not _offset_is_valid(start):
        return None
    try:
        dt = datetime.fromisoformat(start.replace("Z", "+00:00"))
        # A zone-less timestamp has an unknown zone: never guess one.
        return dt.astimezone(DISPLAY_TZ) if dt.tzinfo is not None else None
    except (ValueError, OverflowError, TypeError):
        return None


def local_iso(start: Any) -> str | None:
    """An ISO instant rendered in the display timezone, or None when it is unavailable.

    Never raises. Non-strings, unparseable or zone-less strings and out-of-range instants all give None, so a raw
    unusable value never reaches the model as a start time.
    """
    if not isinstance(start, str):
        return None
    dt = _to_local(start)
    return dt.isoformat() if dt is not None else None


def format_slot(slot: dict[str, Any]) -> Option | None:
    """The patient-facing option for a slot, or None when its display time cannot be determined (never raises)."""
    # A Slot (S8) does not include the doctor's name (only a schedule reference); looking up the Practitioner
    # needs an extra call to clinical (C9) — left for later work (the web can display more via slotId if needed).
    # The label currently has only date and time.
    slot_id = slot.get("id")
    start = slot.get("start")
    if not isinstance(slot_id, str) or not slot_id or not isinstance(start, str):
        return None
    dt = _to_local(start)
    if dt is None:
        return None
    return Option(slot_id=slot_id, label=dt.strftime("%d/%m l\u00fac %H:%M"))


def usable_options(slots: Any, limit: int) -> list[Option]:
    """Filter out slots without a usable display time BEFORE applying the limit, so numbering never diverges."""
    options: list[Option] = []
    for slot in slots:
        option = format_slot(slot) if isinstance(slot, dict) else None
        if option is not None:
            options.append(option)
            if len(options) >= limit:
                break
    return options


def _tool_result_message(call_id: str, payload: Any) -> ChatMessage:
    return ChatMessage("tool", json.dumps(payload, ensure_ascii=False), tool_call_id=call_id)


def _assistant_tool_call_message(text: str, tool_calls: Any) -> ChatMessage:
    return ChatMessage("assistant", text or "", tool_calls=tool_calls)


def run_turn(
    router: Router,
    scheduling: SchedulingClient,
    patient_id: str,
    history: list[ChatMessage],
    message: str,
) -> TurnResult:
    inp = check_input(message)
    if not inp.ok:
        return TurnResult("Mình chỉ hỗ trợ đặt lịch khám; bạn hỏi lại theo hướng đó giúp mình nhé.")
    _, system = prompts.load(TASK)
    messages = [ChatMessage("system", system), *history, ChatMessage("user", message)]
    deadline = time.monotonic() + TOTAL_TIMEOUT_SECONDS
    options: list[Option] = []
    attempts: list[RouterResult] = []
    searched_empty = False  # the last search left no usable option: never let the model ask to pick a time
    for round_no in range(1, MAX_ROUNDS + 1):
        if time.monotonic() >= deadline:
            return TurnResult(DEFAULT_REPLY_NO_CONVERGENCE, options, rounds_used=round_no - 1, attempts=attempts)
        result = router.complete(TASK, messages, tools=TOOL_SCHEMAS)
        attempts.append(result)
        if not result.answered:
            raise BookingUnavailableError
        if not result.tool_calls:
            reply = NO_SLOTS_REPLY if searched_empty and not options else result.text or DEFAULT_REPLY_NO_CONVERGENCE
            return TurnResult(reply, options, rounds_used=round_no, attempts=attempts)
        messages.append(_assistant_tool_call_message(result.text, result.tool_calls))
        for call in result.tool_calls:
            searched_empty = False  # only an empty search that is the LAST tool call of the turn counts
            try:
                raw = json.loads(call.arguments) if call.arguments else {}
                args = validate_args(call.name, raw if isinstance(raw, dict) else {})
            except (ToolValidationError, json.JSONDecodeError) as exc:
                messages.append(_tool_result_message(call.id, {"error": str(exc)}))
                continue
            if call.name == SEARCH_SLOTS:
                try:
                    slots = scheduling.search_slots(
                        args["specialty"],
                        date.fromisoformat(args["from"]),
                        date.fromisoformat(args["to"]),
                        args.get("practitionerId"),
                    )
                except ShpError as exc:
                    messages.append(_tool_result_message(call.id, {"error": exc.info.code}))
                    continue
                options = usable_options(slots, 5)
                searched_empty = not options
                messages.append(
                    _tool_result_message(call.id, {"slots": [{"slotId": o.slot_id, "when": o.label} for o in options]})
                )
            elif call.name == LIST_MY_APPOINTMENTS:
                try:
                    appts = scheduling.my_appointments(patient_id)
                except ShpError as exc:
                    messages.append(_tool_result_message(call.id, {"error": exc.info.code}))
                    continue
                messages.append(
                    _tool_result_message(
                        call.id,
                        {
                            "appointments": [
                                {"appointmentId": a["id"], "start": local_iso(a.get("start"))} for a in appts
                            ]
                        },
                    )
                )
            elif call.name == PROPOSE_BOOKING:
                summary = "Đặt lịch khám lúc đã chọn"
                if args.get("comment"):
                    summary += f" — {args['comment']}"
                proposal = PendingProposal("book_appointment", {**args, "patientId": patient_id}, summary)
                return TurnResult(
                    "Mình đã chuẩn bị đề xuất đặt lịch, bạn bấm xác nhận trên giao diện để hoàn tất giúp mình nhé.",
                    options,
                    proposal,
                    round_no,
                    attempts,
                )
            else:  # PROPOSE_CANCEL
                proposal = PendingProposal("cancel_appointment", args, "Hủy lịch hẹn đã chọn")
                return TurnResult(
                    "Mình đã chuẩn bị đề xuất hủy lịch, bạn bấm xác nhận trên giao diện để hoàn tất giúp mình nhé.",
                    options,
                    proposal,
                    round_no,
                    attempts,
                )
    return TurnResult(DEFAULT_REPLY_NO_CONVERGENCE, options, rounds_used=MAX_ROUNDS, attempts=attempts)
