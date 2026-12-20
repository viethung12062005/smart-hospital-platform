"""The booking bot's tool loop (AI-29, AI-31; 12 §5, AC-14.1, AC-14.2).

- At most 6 tool calls per message, 10 seconds total (AC-14.2 loop limit).
- `search_slots`/`list_doctors`/`list_my_appointments` run immediately. `propose_booking`/`propose_cancel` do NOT
  execute: they only create `pending_actions` (TTL 5 minutes) and end the turn — the real action runs only at AI8
  after user confirmation.
- Any model failure (the router cannot answer) → `BookingUnavailableError` so the API returns 503 with a fallback
  form (AC-14.3).
- The bot only sees the caller's own `patientId`; there is no tool to read clinical records (AC-14.2).
"""

import json
import re
import time
from dataclasses import dataclass, field
from datetime import date, datetime, timedelta
from typing import Any

from shp_ai import prompts
from shp_ai.assistant.guardrails import check_input
from shp_ai.booking import tools as booking_tools
from shp_ai.booking.scheduling import SchedulingClient
from shp_ai.booking.tools import (
    HOSPITAL_ZONE,
    LIST_DOCTORS,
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
MAX_ROUNDS = 6
TOTAL_TIMEOUT_SECONDS = 10.0
DEFAULT_REPLY_NO_CONVERGENCE = (
    "Mình chưa chắc ý bạn, bạn có thể nói rõ chuyên khoa và thời gian muốn khám không? "
    "Hoặc vào trang đặt lịch để chọn trực tiếp."
)

_VN_WEEKDAYS = ("Thứ Hai", "Thứ Ba", "Thứ Tư", "Thứ Năm", "Thứ Sáu", "Thứ Bảy", "Chủ Nhật")
_DMY_RE = re.compile(r"^(\d{1,2})[/-](\d{1,2})(?:[/-](\d{4}))?$")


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


def _extract_slot_practitioner_id(slot: dict[str, Any]) -> str | None:
    direct = slot.get("practitioner")
    if isinstance(direct, str) and direct:
        return direct.split("/", 1)[1] if "/" in direct else direct
    if isinstance(direct, dict) and isinstance(direct.get("reference"), str):
        ref = direct["reference"]
        return ref.split("/", 1)[1] if "/" in ref else ref
    for ext in slot.get("extension") or []:
        if not isinstance(ext, dict):
            continue
        url = str(ext.get("url") or "")
        if url.endswith("/practitioner") or url == "practitioner":
            ref = str((ext.get("valueReference") or {}).get("reference") or "")
            if ref:
                return ref.split("/", 1)[1] if "/" in ref else ref
    return None


def _slot_vn_datetime(slot: dict[str, Any]) -> datetime | None:
    start = str(slot.get("start") or "")
    if not start:
        return None
    try:
        dt = datetime.fromisoformat(start.replace("Z", "+00:00"))
        if dt.tzinfo is None:
            return dt.replace(tzinfo=HOSPITAL_ZONE)
        return dt.astimezone(HOSPITAL_ZONE)
    except ValueError:
        return None


def format_slot(slot: dict[str, Any], doctor_names: dict[str, str] | None = None) -> Option:
    dt_vn = _slot_vn_datetime(slot)
    if dt_vn is not None:
        wday = _VN_WEEKDAYS[dt_vn.weekday()]
        label_time = f"{wday}, {dt_vn.strftime('%d/%m')} lúc {dt_vn.strftime('%H:%M')}"
    else:
        label_time = str(slot.get("start") or "")
    pid = _extract_slot_practitioner_id(slot)
    doc_name = (doctor_names or {}).get(pid or "")
    if not doc_name:
        sched_disp = str((slot.get("schedule") or {}).get("display") or "").strip()
        if sched_disp:
            doc_name = sched_disp
    if doc_name:
        label_time = f"{label_time} — {doc_name}"
    return Option(slot_id=str(slot.get("id") or ""), label=label_time)


def _build_calendar_context() -> str:
    now_vn = booking_tools.datetime.now(HOSPITAL_ZONE)
    today = now_vn.date()
    lines = [
        "\n<current_calendar>",
        f"Thời điểm hiện tại (múi giờ bệnh viện Asia/Ho_Chi_Minh): {_VN_WEEKDAYS[today.weekday()]}, "
        f"ngày {today.strftime('%d/%m/%Y')} ({today.isoformat()}), lúc {now_vn.strftime('%H:%M')}.",
        "Bảng tra cứu nhanh 21 ngày tới (dùng để đổi 'ngày mai', 'thứ sáu tuần sau', 'DD/MM' sang YYYY-MM-DD):",
    ]
    for offset in range(0, 22):
        d = today + timedelta(days=offset)
        tag = " (hôm nay)" if offset == 0 else " (ngày mai)" if offset == 1 else ""
        lines.append(f"- {d.isoformat()} = {_VN_WEEKDAYS[d.weekday()]}, {d.strftime('%d/%m/%Y')}{tag}")
    lines.append("</current_calendar>")
    return "\n".join(lines)


def _coerce_date_str(val: Any, today: date) -> Any:
    if not isinstance(val, str):
        return val
    s = val.strip()
    m = _DMY_RE.match(s)
    if m:
        day_s, month_s, year_s = m.group(1), m.group(2), m.group(3)
        year = int(year_s) if year_s else today.year
        try:
            d = date(year, int(month_s), int(day_s))
            if not year_s and d < today:
                d = date(year + 1, int(month_s), int(day_s))
            return d.isoformat()
        except ValueError:
            return s
    return s


def _normalize_llm_tool_args(name: str, raw: dict[str, Any]) -> dict[str, Any]:
    if name != SEARCH_SLOTS:
        return raw
    today = booking_tools.datetime.now(HOSPITAL_ZONE).date()
    out = dict(raw)
    if "from" in out:
        out["from"] = _coerce_date_str(out["from"], today)
    if "to" in out:
        out["to"] = _coerce_date_str(out["to"], today)
    try:
        if isinstance(out.get("from"), str) and isinstance(out.get("to"), str):
            start = date.fromisoformat(out["from"])
            end = date.fromisoformat(out["to"])
            # When the LLM passes the same calendar day for `from` and `to`, expand `to` to next day (exclusive).
            if end == start:
                out["to"] = (start + timedelta(days=1)).isoformat()
    except ValueError:
        pass
    return out


def _filter_and_pick_slots(slots: list[dict[str, Any]], shift: str, max_options: int = 6) -> list[dict[str, Any]]:
    matched: list[dict[str, Any]] = []
    for s in slots:
        dt_vn = _slot_vn_datetime(s)
        if shift == "morning" and dt_vn is not None and dt_vn.hour >= 12:
            continue
        if shift == "afternoon" and dt_vn is not None and dt_vn.hour < 12:
            continue
        matched.append(s)
    # Diversify across doctors and time slots so 6 doctors at 07:00 don't hide 08:30 / 09:30 options.
    picked: list[dict[str, Any]] = []
    seen_time_doc: set[tuple[str, str]] = set()
    seen_times: dict[str, int] = {}
    for s in matched:
        dt_vn = _slot_vn_datetime(s)
        time_key = dt_vn.strftime("%Y-%m-%d %H:%M") if dt_vn else str(s.get("start") or "")
        pid = _extract_slot_practitioner_id(s) or ""
        if (time_key, pid) in seen_time_doc:
            continue
        if seen_times.get(time_key, 0) >= 2:
            continue
        seen_time_doc.add((time_key, pid))
        seen_times[time_key] = seen_times.get(time_key, 0) + 1
        picked.append(s)
        if len(picked) >= max_options:
            break
    return picked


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
    _, base_system = prompts.load(TASK)
    system = base_system + _build_calendar_context()
    messages = [ChatMessage("system", system), *history, ChatMessage("user", message)]
    deadline = time.monotonic() + TOTAL_TIMEOUT_SECONDS
    options: list[Option] = []
    option_labels: dict[str, str] = {}
    attempts: list[RouterResult] = []
    for round_no in range(1, MAX_ROUNDS + 1):
        if time.monotonic() >= deadline:
            return TurnResult(DEFAULT_REPLY_NO_CONVERGENCE, options, rounds_used=round_no - 1, attempts=attempts)
        result = router.complete(TASK, messages, tools=TOOL_SCHEMAS)
        attempts.append(result)
        if not result.answered:
            raise BookingUnavailableError
        if not result.tool_calls:
            return TurnResult(
                result.text or DEFAULT_REPLY_NO_CONVERGENCE, options, rounds_used=round_no, attempts=attempts
            )
        messages.append(_assistant_tool_call_message(result.text, result.tool_calls))
        for call in result.tool_calls:
            try:
                raw = json.loads(call.arguments) if call.arguments else {}
                normalized = _normalize_llm_tool_args(call.name, raw if isinstance(raw, dict) else {})
                args = validate_args(call.name, normalized)
            except (ToolValidationError, json.JSONDecodeError) as exc:
                messages.append(_tool_result_message(call.id, {"error": str(exc)}))
                continue
            if call.name == SEARCH_SLOTS:
                doctors = scheduling.list_doctors(args["specialty"])
                doctor_names = {d["practitionerId"]: d["name"] for d in doctors}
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
                picked = _filter_and_pick_slots(slots, args.get("shift", "all"), max_options=6)
                options = [format_slot(s, doctor_names) for s in picked]
                for o in options:
                    option_labels[o.slot_id] = o.label
                messages.append(
                    _tool_result_message(
                        call.id,
                        {
                            "totalMatchingFreeSlots": len(slots),
                            "doctorsInSpecialty": doctors[:12],
                            "slots": [{"slotId": o.slot_id, "when": o.label} for o in options],
                        },
                    )
                )
            elif call.name == LIST_DOCTORS:
                doctors = scheduling.list_doctors(args["specialty"])
                messages.append(_tool_result_message(call.id, {"doctors": doctors}))
            elif call.name == LIST_MY_APPOINTMENTS:
                try:
                    appts = scheduling.my_appointments(patient_id)
                except ShpError as exc:
                    messages.append(_tool_result_message(call.id, {"error": exc.info.code}))
                    continue
                formatted_appts = []
                for a in appts:
                    dt_vn = _slot_vn_datetime(a)
                    when_str = (
                        f"{_VN_WEEKDAYS[dt_vn.weekday()]}, {dt_vn.strftime('%d/%m/%Y lúc %H:%M')}"
                        if dt_vn
                        else a.get("start")
                    )
                    formatted_appts.append({"appointmentId": a["id"], "start": a.get("start"), "when": when_str})
                messages.append(_tool_result_message(call.id, {"appointments": formatted_appts}))
            elif call.name == PROPOSE_BOOKING:
                chosen_label = option_labels.get(args["slotId"])
                summary = f"Đặt lịch khám: {chosen_label}" if chosen_label else "Đặt lịch khám vào khung giờ đã chọn"
                if args.get("comment"):
                    summary += f" — Ghi chú: {args['comment']}"
                proposal = PendingProposal("book_appointment", {**args, "patientId": patient_id}, summary)
                return TurnResult(
                    "Mình đã chuẩn bị thẻ đề xuất đặt lịch ngay bên dưới, "
                    "bạn kiểm tra lại thông tin và bấm Xác nhận để hoàn tất nhé.",
                    options,
                    proposal,
                    round_no,
                    attempts,
                )
            else:  # PROPOSE_CANCEL
                proposal = PendingProposal("cancel_appointment", args, "Hủy lịch hẹn đã chọn")
                return TurnResult(
                    "Mình đã chuẩn bị đề xuất hủy lịch bên dưới, bạn bấm Xác nhận trên giao diện để hoàn tất nhé.",
                    options,
                    proposal,
                    round_no,
                    attempts,
                )
    return TurnResult(DEFAULT_REPLY_NO_CONVERGENCE, options, rounds_used=MAX_ROUNDS, attempts=attempts)
