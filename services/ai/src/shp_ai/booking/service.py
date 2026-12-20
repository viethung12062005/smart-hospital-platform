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
from shp_ai.booking.scheduling import SchedulingClient
from shp_ai.booking.tools import (
    HOSPITAL_ZONE,
    LIST_DOCTORS,
    LIST_MY_APPOINTMENTS,
    PROPOSE_BOOKING,
    SEARCH_SLOTS,
    SPECIALTY_LABELS_VI,
    TOOL_SCHEMAS,
    ToolValidationError,
    hospital_now,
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
_BOOKING_INTENT_RE = re.compile(
    r"(đặt\s+lịch|đặt\s+khám|đặt\s+hẹn|muốn\s+đặt|book\s+appointment)",
    re.IGNORECASE,
)


class BookingUnavailableError(Exception):
    """Every model in the chain failed (AC-14.3): the web falls back to the regular booking form."""


@dataclass
class Option:
    slot_id: str
    label: str
    summary: str = ""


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
        ref = str(direct["reference"])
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


def format_slot(
    slot: dict[str, Any],
    doctor_names: dict[str, str] | None = None,
    specialty: str | None = None,
) -> Option:
    dt_vn = _slot_vn_datetime(slot)
    if dt_vn is not None:
        wday = _VN_WEEKDAYS[dt_vn.weekday()]
        label_time = f"{wday}, {dt_vn.strftime('%d/%m')}, {dt_vn.strftime('%H:%M')}"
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

    spec_vi = SPECIALTY_LABELS_VI.get(specialty or "", "").strip()
    spec_part = f" {spec_vi}" if spec_vi else ""
    if dt_vn is not None:
        summary = f"Đặt lịch khám{spec_part} · {dt_vn.strftime('%H:%M')} ngày {dt_vn.strftime('%d/%m/%Y')}"
        if doc_name:
            summary = f"{summary} · {doc_name}"
    else:
        summary = f"Đặt lịch khám{spec_part}: {label_time}"
    return Option(slot_id=str(slot.get("id") or ""), label=label_time, summary=summary)


def _build_calendar_context(prior_options: list[dict[str, str]] | None = None) -> str:
    now_vn = hospital_now()
    today = now_vn.date()
    lines = [
        "\n<current_calendar>",
        f"Thời điểm hiện tại (múi giờ bệnh viện Asia/Ho_Chi_Minh): {_VN_WEEKDAYS[today.weekday()]}, "
        f"ngày {today.strftime('%d/%m/%Y')} ({today.isoformat()}), lúc {now_vn.strftime('%H:%M')}.",
        f"LƯU Ý QUAN TRỌNG: Năm hiện tại là {today.year} (KHÔNG PHẢI 2025). Mọi ngày dạng DD/MM không ghi năm "
        f"phải hiểu theo năm {today.year} (hoặc {today.year + 1} nếu ngày/tháng đó trong năm {today.year} đã qua).",
        "Bảng tra cứu nhanh 21 ngày tới (dùng để đổi 'ngày mai', 'thứ sáu tuần sau', 'DD/MM' sang YYYY-MM-DD):",
    ]
    for offset in range(0, 22):
        d = today + timedelta(days=offset)
        tag = " (hôm nay)" if offset == 0 else " (ngày mai)" if offset == 1 else ""
        lines.append(f"- {d.isoformat()} = {_VN_WEEKDAYS[d.weekday()]}, {d.strftime('%d/%m/%Y')}{tag}")
    lines.append("</current_calendar>")
    if prior_options:
        lines.append("<recent_slot_options>")
        lines.append(
            "Các khung giờ vừa hiển thị cho bệnh nhân ở lượt trước (dùng đúng slotId khi gọi propose_booking):"
        )
        for opt in prior_options[:8]:
            sid = opt.get("slotId", "")
            lbl = opt.get("label", "")
            if sid and lbl:
                lines.append(f"- slotId={sid} | {lbl}")
        lines.append("</recent_slot_options>")
    return "\n".join(lines)


def _replace_year_safe(d: date, new_year: int) -> date:
    try:
        return d.replace(year=new_year)
    except ValueError:
        # 29/02 on a leap year mapped to a non-leap year -> 28/02
        return d.replace(year=new_year, day=28)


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
                d = _replace_year_safe(d, year + 1)
            return d.isoformat()
        except ValueError:
            return s
    return s


def _normalize_llm_tool_args(name: str, raw: dict[str, Any], user_message: str = "") -> dict[str, Any]:
    if name != SEARCH_SLOTS:
        return raw
    today = hospital_now().date()
    out = dict(raw)
    if "from" in out:
        out["from"] = _coerce_date_str(out["from"], today)
    if "to" in out:
        out["to"] = _coerce_date_str(out["to"], today)
    try:
        if isinstance(out.get("from"), str) and isinstance(out.get("to"), str):
            start = date.fromisoformat(out["from"])
            end = date.fromisoformat(out["to"])
            delta_days = max((end - start).days, 1)
            # Guard against LLM pretraining-cutoff year hallucination (e.g. emitting 2025-12-23 when today is 2026
            # and the user never wrote "2025").
            if start.year < today.year and str(start.year) not in user_message:
                upgraded = _replace_year_safe(start, today.year)
                if upgraded < today and str(today.year) not in user_message:
                    upgraded = _replace_year_safe(start, today.year + 1)
                start = upgraded
                end = start + timedelta(days=delta_days)
                out["from"] = start.isoformat()
                out["to"] = end.isoformat()
            elif end <= start:
                out["to"] = (start + timedelta(days=1)).isoformat()
    except ValueError:
        pass
    return out


def _filter_and_pick_slots(slots: list[dict[str, Any]], shift: str, max_options: int = 6) -> list[dict[str, Any]]:
    matched: list[dict[str, Any]] = []
    for s in slots:
        dt_vn = _slot_vn_datetime(s)
        if dt_vn is not None:
            if shift == "morning" and dt_vn.hour >= 12:
                continue
            if shift == "afternoon" and (dt_vn.hour < 12 or dt_vn.hour >= 17):
                continue
            if shift == "evening" and dt_vn.hour < 17:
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
    prior_options: list[dict[str, str]] | None = None,
) -> TurnResult:
    inp = check_input(message)
    if not inp.ok:
        return TurnResult("Mình chỉ hỗ trợ đặt lịch khám; bạn hỏi lại theo hướng đó giúp mình nhé.")

    option_summaries: dict[str, str] = {}
    for po in prior_options or []:
        sid = po.get("slotId", "")
        lbl = po.get("label", "")
        summ = po.get("summary", "") or (f"Đặt lịch khám · {lbl}" if lbl else "")
        if sid:
            option_summaries[sid] = summ
        # Instant deterministic proposal when the patient clicks one of the offered slot buttons directly.
        if sid and lbl and message.strip() == lbl.strip():
            return TurnResult(
                "Đã chuẩn bị thẻ xác nhận đặt lịch cho khung giờ bạn chọn. "
                "Vui lòng kiểm tra thông tin và bấm Xác nhận bên dưới (hiệu lực 5 phút):",
                [],
                PendingProposal("book_appointment", {"slotId": sid, "patientId": patient_id}, summ),
                rounds_used=0,
                attempts=[],
            )

    _, base_system = prompts.load(TASK)
    system = base_system + _build_calendar_context(prior_options)
    messages = [ChatMessage("system", system), *history, ChatMessage("user", message)]
    deadline = time.monotonic() + TOTAL_TIMEOUT_SECONDS
    options: list[Option] = []
    attempts: list[RouterResult] = []
    for round_no in range(1, MAX_ROUNDS + 1):
        if time.monotonic() >= deadline:
            return TurnResult(DEFAULT_REPLY_NO_CONVERGENCE, options, rounds_used=round_no - 1, attempts=attempts)
        result = router.complete(TASK, messages, tools=TOOL_SCHEMAS)
        attempts.append(result)
        if not result.answered:
            raise BookingUnavailableError
        if not result.tool_calls:
            auto_proposal: PendingProposal | None = None
            if options and _BOOKING_INTENT_RE.search(message):
                top = options[0]
                auto_proposal = PendingProposal(
                    "book_appointment",
                    {"slotId": top.slot_id, "patientId": patient_id},
                    top.summary or f"Đặt lịch khám · {top.label}",
                )
            return TurnResult(
                result.text or DEFAULT_REPLY_NO_CONVERGENCE,
                options,
                proposal=auto_proposal,
                rounds_used=round_no,
                attempts=attempts,
            )
        messages.append(_assistant_tool_call_message(result.text, result.tool_calls))
        for call in result.tool_calls:
            try:
                raw = json.loads(call.arguments) if call.arguments else {}
                normalized = _normalize_llm_tool_args(
                    call.name,
                    raw if isinstance(raw, dict) else {},
                    user_message=message,
                )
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
                options = [format_slot(s, doctor_names, args["specialty"]) for s in picked]
                for o in options:
                    option_summaries[o.slot_id] = o.summary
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
                chosen_summary = option_summaries.get(args["slotId"])
                summary = chosen_summary if chosen_summary else "Đặt lịch khám vào khung giờ đã chọn"
                if args.get("comment"):
                    summary += f" — Ghi chú: {args['comment']}"
                proposal = PendingProposal("book_appointment", {**args, "patientId": patient_id}, summary)
                reply_text = (
                    "Đã tìm thấy khung giờ khám phù hợp. "
                    "Vui lòng kiểm tra thông tin và bấm Xác nhận bên dưới (hiệu lực 5 phút):"
                    if options
                    else "Mình đã chuẩn bị thẻ đề xuất đặt lịch ngay bên dưới, "
                    "bạn kiểm tra lại thông tin và bấm Xác nhận để hoàn tất nhé."
                )
                return TurnResult(
                    reply_text,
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
