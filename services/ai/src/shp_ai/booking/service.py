"""The booking bot's tool loop (AI-29, AI-31; 12 §5, AC-14.1, AC-14.2).

- At most 6 tool calls per message, 10 seconds total (AC-14.2 loop limit).
- `search_slots`/`list_doctors`/`list_my_appointments` run immediately. `propose_booking`/`propose_cancel` do NOT
  execute: they only create `pending_actions` (TTL 5 minutes) and end the turn — the real action runs only at AI8
  after user confirmation.
- Any model failure (the router cannot answer) → `BookingUnavailableError` so the API returns 503 with a fallback
  form (AC-14.3). The same when the patient's name, which must be masked for the model, cannot be looked up.
- The bot only sees the caller's own `patientId`; there is no tool to read clinical records (AC-14.2).
"""

import json
import logging
import re
import time
from collections.abc import Callable, Sequence
from dataclasses import dataclass, field, replace
from datetime import date, datetime, timedelta
from typing import Any

from shp_ai import prompts
from shp_ai.assistant.guardrails import booking_reply_leaks, check_input
from shp_ai.booking.cancel_guard import (
    claims_card,
    has_cancel_intent,
    identify_cancel_target,
    is_question_or_negation,
    is_reschedule,
    names_foreign_appointment,
    normalize_text,
    parse_list_pick,
)
from shp_ai.booking.honesty import (
    asks_for_past,
    asks_to_change,
    emergency_reply,
    noted_reply,
    usable_reply,
    with_claim_note,
)
from shp_ai.booking.requested_date import (
    carried_date,
    conflicting_dates,
    mentions_cancel,
    named_day,
    requested_date,
    unusable_date,
    weekday_clash,
)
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
from shp_ai.name_lookup import NameLookup
from shp_platform.errors import ShpError
from shp_platform.llm import ChatMessage, Router
from shp_platform.llm.router import RouterResult

LOG = logging.getLogger("shp.ai.booking")
TASK = "booking-agent"
MAX_ROUNDS = 6
TOTAL_TIMEOUT_SECONDS = 10.0
NAME_TIMEOUT_SECONDS = 3.0  # part of the total
DEFAULT_REPLY_NO_CONVERGENCE = (
    "Mình chưa chắc ý bạn, bạn có thể nói rõ chuyên khoa và thời gian muốn khám không? "
    "Hoặc vào trang đặt lịch để chọn trực tiếp."
)

_VN_WEEKDAYS = ("Thứ Hai", "Thứ Ba", "Thứ Tư", "Thứ Năm", "Thứ Sáu", "Thứ Bảy", "Chủ Nhật")
_DMY_RE = re.compile(r"^(\d{1,2})[/-](\d{1,2})(?:[/-](\d{4}))?$")
_OPTION_SUMMARY_DATE_RE = re.compile(r"ngày (\d{2})/(\d{2})/(\d{4})")
_OPTION_LABEL_DATE_RE = re.compile(r"(?<!\d)(\d{2})/(\d{2})(?!/\d)")
# How each searched shift is named in a reply ("... buổi sáng và buổi chiều").
_SHIFT_LABELS_VI = {"morning": " buổi sáng", "afternoon": " buổi chiều", "evening": " buổi tối"}
_SHIFT_ORDER = ("morning", "afternoon", "evening")
_ALL_SHIFTS = frozenset(_SHIFT_ORDER)
_BOOKING_INTENT_RE = re.compile(
    r"(đặt\s+lịch|đặt\s+khám|đặt\s+hẹn|muốn\s+đặt|book\s+appointment)",
    re.IGNORECASE,
)
# A question about the patient's own appointments. Matched on normalize_text output, so accented, unaccented, NFC and
# NFD messages behave the same. "bên em", "phòng khám mình" and "bệnh viện mình" are the clinic, not the patient.
# "con" is not a pronoun here: it is also "còn" ("còn lịch khám" asks for slots).
_OWN_APPOINTMENTS_RE = re.compile(
    r"\b(?:lich(?: hen| kham)?|cuoc hen)(?: \w+){0,2}? cua (?:toi|minh|em|chau)\b"
    r"|\b(?<!\bben )(?<!\bkham )(?<!\bvien )(?:toi|minh|em|chau)(?: dang| da| con| van)? co(?: cac| nhung)?"
    r" (?:lich hen|lich kham|lich nao|cuoc hen)\b"
    r"|\b(?:toi|minh|em|chau) da dat (?:lich|hen)\b"
    r"|\b(?:lich(?: hen| kham)?|cuoc hen) da dat\b"
    r"|\b(?:xem|kiem tra|danh sach)(?: lai)?(?: cac)? (?:lich hen|cuoc hen)\b"
    r"|\bmy (?:upcoming )?(?:appointments?|bookings?)\b"
    r"|\bdo i have (?:an |any )?(?:upcoming )?(?:appointments?|bookings?)\b"
)
# A request for free slots also when it names "lịch hẹn" ("xem lịch hẹn còn trống"). Without diacritics "trống" (free)
# reads like "trong" (in), so "lich nao trong tuan nay" is not taken as one.
_FREE_SLOTS_RE = re.compile(
    r"\bcon (?:trong|cho|slot|ranh)\b|\b(?:nao|gio|cho|lich) trong\b(?! (?:tuan|thang|ngay|nam|vong|khoang|hom)\b)"
    r"|\b(?:khung gio|slot|ranh|available)\b|\bfree (?:slots?|times?)\b"
)
OFF_TOPIC_REPLY = "Mình chỉ hỗ trợ đặt lịch khám; bạn hỏi lại theo hướng đó giúp mình nhé."
# Replaces a reply the output check dropped (AI-31): neutral, it does not say what was refused.
RETRY_REPLY = "Mình chưa trả lời được nội dung này. Bạn thử diễn đạt lại yêu cầu về lịch khám nhé."
NO_CARD_REPLY = (
    "Mình chưa tạo được thẻ xác nhận cho yêu cầu này. Bạn cho mình biết rõ lịch hẹn nào "
    "(ngày, giờ hoặc chuyên khoa) nhé."
)
NO_UPCOMING_APPOINTMENTS_REPLY = "Hiện bạn không có lịch hẹn sắp tới nào để hủy."
NOTHING_UPCOMING_REPLY = "Hiện bạn không có lịch hẹn sắp tới nào."
CANCEL_CARD_READY_REPLY = (
    "Mình đã chuẩn bị thẻ xác nhận hủy lịch bên dưới, bạn kiểm tra và bấm Xác nhận để hoàn tất nhé (hiệu lực 5 phút)."
)
WAITING_NOTE = "Lịch chỉ được đặt sau khi bạn bấm Xác nhận."


def _appointments_reply(lines: Sequence[str]) -> str:
    """Fixed text that lists the patient's appointments in place of a reply that claimed a card."""
    return (
        "Bạn đang có các lịch hẹn sau:\n"
        + "\n".join(lines)
        + "\nHiện chưa có thẻ xác nhận nào. Nếu muốn hủy hoặc đổi lịch, bạn cho mình biết lịch nào nhé."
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
    cancel_choices: list[str] = field(default_factory=list)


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


def _extract_appointment_details(
    appt: dict[str, Any],
    scheduling: SchedulingClient | None = None,
) -> tuple[str | None, str | None, str | None]:
    specialty_code: str | None = None
    specialty_display: str | None = None
    raw_spec = appt.get("specialty")
    if isinstance(raw_spec, str) and raw_spec.strip():
        s = raw_spec.strip()
        if s in SPECIALTY_LABELS_VI:
            specialty_code = s
            specialty_display = SPECIALTY_LABELS_VI[s]
        else:
            specialty_display = s
    elif isinstance(raw_spec, list):
        for sp in raw_spec:
            if not isinstance(sp, dict):
                continue
            for coding in sp.get("coding") or []:
                if not isinstance(coding, dict):
                    continue
                code = str(coding.get("code") or "").strip()
                disp = str(coding.get("display") or "").strip()
                if code and specialty_code is None:
                    specialty_code = code
                if disp and specialty_display is None:
                    specialty_display = disp
            txt = str(sp.get("text") or "").strip()
            if txt and specialty_display is None:
                specialty_display = txt
        if specialty_code and specialty_code in SPECIALTY_LABELS_VI:
            specialty_display = SPECIALTY_LABELS_VI[specialty_code]

    doctor_display: str | None = None
    practitioner_id: str | None = None
    for part in appt.get("participant") or []:
        if not isinstance(part, dict):
            continue
        actor = part.get("actor")
        if not isinstance(actor, dict):
            continue
        ref = str(actor.get("reference") or "").strip()
        disp = str(actor.get("display") or "").strip()
        if ref.startswith("Practitioner/"):
            practitioner_id = ref.split("/", 1)[1]
            if disp:
                doctor_display = disp
            break
    if not doctor_display and isinstance(appt.get("doctor"), str) and appt["doctor"].strip():
        doctor_display = appt["doctor"].strip()
    if not doctor_display and practitioner_id and specialty_code and scheduling is not None:
        lookup = getattr(scheduling, "list_doctors", None)
        if callable(lookup):
            for doc in lookup(specialty_code):
                if doc.get("practitionerId") == practitioner_id and doc.get("name"):
                    doctor_display = str(doc["name"])
                    break
    return specialty_code, specialty_display, doctor_display


def _format_cancel_summary(appt: dict[str, Any], scheduling: SchedulingClient | None = None) -> str:
    dt_vn = _slot_vn_datetime(appt)
    if dt_vn is None:
        return "Hủy lịch hẹn đã chọn"
    _, spec_disp, doc_disp = _extract_appointment_details(appt, scheduling)
    spec_part = f" {spec_disp}" if spec_disp else ""
    summary = f"Hủy lịch khám{spec_part} · {dt_vn.strftime('%H:%M')} ngày {dt_vn.strftime('%d/%m/%Y')}"
    return f"{summary} · {doc_disp or 'Bác sĩ: chưa xác định'}"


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


@dataclass(frozen=True)
class _EmptySearch:
    specialty: str
    shift: str
    practitioner_id: str | None = None
    practitioner_name: str | None = None


def _shift_clause(shifts: set[str]) -> str:
    if "all" in shifts or shifts >= _ALL_SHIFTS:
        return ""
    ordered = [_SHIFT_LABELS_VI[s].strip() for s in _SHIFT_ORDER if s in shifts]
    return f" {' và '.join(ordered)}" if ordered else ""


def _no_slot_reply(day: date, searches: Sequence[_EmptySearch]) -> str:
    grouped: dict[tuple[str, str | None], set[str]] = {}
    doc_names: dict[tuple[str, str | None], str | None] = {}
    for item in searches:
        key = (item.specialty, item.practitioner_id)
        grouped.setdefault(key, set()).add(item.shift)
        if item.practitioner_name and not doc_names.get(key):
            doc_names[key] = item.practitioner_name

    # Drop a practitioner-scoped search only if a specialty-wide search covered all its shifts.
    effective: list[tuple[str, str | None, set[str]]] = []
    for (spec, pid), shifts in grouped.items():
        if pid is not None and (spec, None) in grouped:
            wide = grouped[(spec, None)]
            if "all" in wide or wide >= _ALL_SHIFTS or shifts <= wide:
                continue
        effective.append((spec, pid, shifts))

    scopes: list[str] = []
    has_practitioner = False
    for spec, pid, shifts in effective:
        spec_label = SPECIALTY_LABELS_VI[spec]
        shift_part = _shift_clause(shifts)
        if pid is not None:
            has_practitioner = True
            doc_name = doc_names.get((spec, pid))
            doc_part = f" với {doc_name}" if doc_name else " với bác sĩ bạn chọn"
        else:
            doc_part = ""
        scopes.append(f"{spec_label}{doc_part}{shift_part}")

    joined = " và ".join(scopes) if len(scopes) <= 2 else ", ".join(scopes)
    suggestion = "bác sĩ, ngày hoặc buổi khác" if has_practitioner else "ngày hoặc buổi khác"
    return (
        f"Ngày {day.strftime('%d/%m/%Y')} không còn khung giờ khám {joined} nào còn trống. "
        f"Bạn chọn {suggestion} giúp mình nhé."
    )


def _slots_reply(day: date | None, options: Sequence[Option] = ()) -> str:
    when = f" ngày {day.strftime('%d/%m/%Y')}" if day else ""
    if options:
        labels = "; ".join(opt.label for opt in options[:3])
        suffix = "..." if len(options) > 3 else ""
        return f"Hiện vẫn còn khung giờ trống{when}: {labels}{suffix}. Bạn chọn một khung giờ bên dưới để đặt lịch nhé."
    return f"Đây là các khung giờ còn trống{when}. Bạn chọn một khung giờ bên dưới để đặt lịch nhé."


def _unusable_date_reply(typed: str) -> str:
    return (
        f"Ngày {typed} không hợp lệ, đã qua, hoặc cách hôm nay quá xa, nên mình không tìm lịch được. "
        "Nếu bạn không ghi năm, mình chỉ tính các ngày trong 90 ngày tới; "
        "bạn có thể ghi rõ năm hoặc cho mình một ngày khác nhé."
    )


def _weekday_clash_reply(day: date) -> str:
    return (
        f"Ngày {day.strftime('%d/%m/%Y')} là {_VN_WEEKDAYS[day.weekday()]}, không khớp với thứ bạn ghi. "
        "Bạn muốn khám ngày nào để mình tìm đúng lịch nhé?"
    )


def _asked_for_date(history: Sequence[ChatMessage]) -> bool:
    """True when the last assistant turn asked which day the patient wants."""
    last = next((m for m in reversed(history) if m.role == "assistant"), None)
    return last is not None and "?" in last.content and "ngày" in last.content.lower()


def _which_day_reply(days: Sequence[date]) -> str:
    named = ", ".join(day.strftime("%d/%m/%Y") for day in days)
    return f"Bạn nhắc đến nhiều ngày khác nhau: {named}. Bạn muốn khám ngày nào để mình tìm đúng lịch nhé?"


def _prior_option_date(summary: str, label: str, today: date) -> date | None:
    m = _OPTION_SUMMARY_DATE_RE.search(summary)
    if m:
        try:
            return date(int(m.group(3)), int(m.group(2)), int(m.group(1)))
        except ValueError:
            return None
    m2 = _OPTION_LABEL_DATE_RE.search(label)
    if m2:
        try:
            candidate = date(today.year, int(m2.group(2)), int(m2.group(1)))
            if candidate < today:
                candidate = _replace_year_safe(candidate, today.year + 1)
            return candidate
        except ValueError:
            return None
    return None


def _normalize_llm_tool_args(
    name: str,
    raw: dict[str, Any],
    user_message: str = "",
    *,
    requested: date | None = None,
    today: date | None = None,
) -> dict[str, Any]:
    if name != SEARCH_SLOTS:
        return raw
    if today is None:
        today = hospital_now().date()
    out = dict(raw)
    # The patient's own date wins over whatever range the model chose. The caller passes the day it resolved for
    # this turn (which may come from an earlier message); without one, the day is read from this message.
    if requested is None:
        requested = requested_date(user_message, today)
    if requested is not None:
        out["from"] = requested.isoformat()
        out["to"] = (requested + timedelta(days=1)).isoformat()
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
    except (ValueError, OverflowError):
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


def _upcoming_appointments(appts: Sequence[dict[str, Any]], now: datetime) -> list[dict[str, Any]]:
    """Upcoming booked appointments in deterministic chronological order."""
    dated = [(start, a) for a in appts if a.get("id") and (start := _slot_vn_datetime(a)) is not None and start > now]
    dated.sort(key=lambda pair: (pair[0], str(pair[1]["id"])))
    return [a for _, a in dated]


def _format_cancel_list_reply(
    upcoming: Sequence[dict[str, Any]],
    scheduling: SchedulingClient | None = None,
) -> str:
    """Deterministic numbered list (date, time, doctor) asking which appointment to cancel; never claims a card."""
    if not upcoming:
        return NO_UPCOMING_APPOINTMENTS_REPLY
    lines = ["Bạn muốn hủy lịch hẹn nào trong danh sách sau? Vui lòng trả lời số thứ tự (ví dụ: 1):"]
    for idx, appt in enumerate(upcoming, start=1):
        dt_vn = _slot_vn_datetime(appt)
        when = (
            f"{dt_vn.strftime('%H:%M')} ngày {dt_vn.strftime('%d/%m/%Y')} ({_VN_WEEKDAYS[dt_vn.weekday()]})"
            if dt_vn is not None
            else str(appt.get("start") or "chưa rõ thời gian")
        )
        _, spec_disp, doc_disp = _extract_appointment_details(appt, scheduling)
        parts = [when]
        if spec_disp:
            parts.append(spec_disp)
        parts.append(doc_disp or "Bác sĩ: chưa xác định")
        lines.append(f"{idx}. {' · '.join(parts)}")
    return "\n".join(lines)


def _cancel_proposal_for(appt: dict[str, Any], scheduling: SchedulingClient | None = None) -> PendingProposal:
    return PendingProposal(
        "cancel_appointment",
        {"appointmentId": str(appt["id"])},
        _format_cancel_summary(appt, scheduling),
    )


def _resolve_cancel_outcome(
    scheduling: SchedulingClient,
    patient_id: str,
    message: str,
    *,
    last_booked_appointment_id: str | None = None,
    prior_cancel_choices: Sequence[str] = (),
    proposed_id: str | None = None,
    now: datetime | None = None,
) -> tuple[PendingProposal | None, str, list[str]]:
    """Fail-closed cancel resolution: return a proposal only when the target is positively identified.

    In every other case, return no proposal and a deterministic numbered list asking which appointment to cancel.
    `now` is the turn's instant; it is read from the hospital clock only when a caller does not pass one.
    """
    if is_question_or_negation(message) or is_reschedule(message):
        return None, NO_CARD_REPLY, []
    try:
        appts = scheduling.my_appointments(patient_id)
    except ShpError:
        return None, NO_CARD_REPLY, []
    if now is None:
        now = hospital_now()
    upcoming = _upcoming_appointments(appts, now)
    own_ids = [str(a["id"]) for a in appts if a.get("id")]
    if names_foreign_appointment(message, own_ids):
        reply = "Mình không tìm thấy lịch hẹn được yêu cầu trong danh sách của bạn. "
        return None, reply + _format_cancel_list_reply(upcoming, scheduling), [str(a["id"]) for a in upcoming]
    note = ""
    day = named_day(message, now.date())
    if day is not None and upcoming:
        on_day = [a for a in upcoming if (dt := _slot_vn_datetime(a)) is not None and dt.date() == day]
        if on_day:
            upcoming = on_day
        else:
            note = f"Bạn không có lịch hẹn nào vào ngày {day.strftime('%d/%m/%Y')}. "
    target = identify_cancel_target(
        message,
        upcoming,
        last_booked_appointment_id=last_booked_appointment_id,
        prior_cancel_choices=prior_cancel_choices,
    )
    if target is not None and (proposed_id is None or str(target["id"]) == proposed_id):
        return _cancel_proposal_for(target, scheduling), CANCEL_CARD_READY_REPLY, []
    return None, note + _format_cancel_list_reply(upcoming, scheduling), [str(a["id"]) for a in upcoming]


def run_turn(
    router: Router,
    scheduling: SchedulingClient,
    patient_id: str,
    history: list[ChatMessage],
    message: str,
    prior_options: list[dict[str, str]] | None = None,
    *,
    last_booked_appointment_id: str | None = None,
    prior_cancel_choices: Sequence[str] | None = None,
    names: Callable[[], NameLookup] | None = None,
    deadline: float | None = None,
) -> TurnResult:
    """One turn, with the output check of AI-31: a reply or card text that spells letters out, holds a code-like token,
    or repeats a line of the system prompt is dropped (the reply becomes RETRY_REPLY and no card is proposed). The
    check reads the scheduling text of this turn and the patient's messages of this conversation. Options are kept:
    they come from the scheduling service, not from the model."""
    turn = _run_turn(
        router,
        scheduling,
        patient_id,
        history,
        message,
        prior_options,
        last_booked_appointment_id=last_booked_appointment_id,
        prior_cancel_choices=prior_cancel_choices,
        names=names,
        deadline=deadline,
    )
    system = prompts.load(TASK)[1]
    trusted = _trusted_text(scheduling.responses)
    patient_messages = [m.content for m in history if m.role == "user"] + [message]
    leak = booking_reply_leaks(turn.reply, system, trusted, patient_messages)
    if leak is None and turn.proposal is not None:
        leak = booking_reply_leaks(turn.proposal.summary, system, trusted, patient_messages)
    if leak is None:
        return turn
    LOG.warning("booking reply dropped by the output check: %s", leak)
    return replace(turn, reply=RETRY_REPLY, proposal=None)


# AI-31: the scheduling text a reply may repeat, without the patient's own free text. Appointment.comment is typed by
# the patient (BookRequest.comment, written at AppointmentFhir.java:140). description and note are patient-facing free
# text if a later change sets them. Slot.comment stays trusted: staff write it (SlotBlockService.java:173).
# CancelRequest.reason is a fixed code (CancelRequest.REASONS), so it is not free text. The other fields are kept.
_PATIENT_TEXT_KEYS = frozenset({"comment", "description", "note", "patientInstruction"})


def _without_patient_text(node: Any) -> Any:
    if isinstance(node, dict):
        staff_slot = node.get("resourceType") == "Slot"
        return {
            k: _without_patient_text(v)
            for k, v in node.items()
            if not (k in _PATIENT_TEXT_KEYS and not (k == "comment" and staff_slot))
        }
    if isinstance(node, list):
        return [_without_patient_text(v) for v in node]
    return node


def _trusted_text(bodies: Sequence[str]) -> tuple[str, ...]:
    """Each JSON response body without patient free text, at any depth (contained and Bundle entries included).
    A body that is not JSON contributes nothing."""
    out: list[str] = []
    for body in bodies:
        try:
            data = json.loads(body)
        except (ValueError, RecursionError):
            continue
        out.append(json.dumps(_without_patient_text(data), ensure_ascii=False))
    return tuple(out)


def _run_turn(
    router: Router,
    scheduling: SchedulingClient,
    patient_id: str,
    history: list[ChatMessage],
    message: str,
    prior_options: list[dict[str, str]] | None = None,
    *,
    last_booked_appointment_id: str | None = None,
    prior_cancel_choices: Sequence[str] | None = None,
    names: Callable[[], NameLookup] | None = None,
    deadline: float | None = None,
) -> TurnResult:
    """`names` starts the lookup of the names to mask; it is called only when a model is about to be called.
    `deadline` (`time.monotonic()`): set by a caller that already spent part of the total time."""
    if deadline is None:
        deadline = time.monotonic() + TOTAL_TIMEOUT_SECONDS
    active_cancel_choices = list(prior_cancel_choices or ())
    is_short_list_pick = (
        bool(active_cancel_choices)
        and 1 <= len(message.strip()) < 3
        and parse_list_pick(message, active_cancel_choices) is not None
    )
    inp = check_input(message)
    if not inp.ok and not (inp.reason == "length" and is_short_list_pick):
        return TurnResult(OFF_TOPIC_REPLY)

    # One reading of the clock per turn: every date and cancel decision of this turn uses the same instant.
    turn_now = hospital_now()
    today = turn_now.date()
    prior_slot_ids: set[str] = set()
    option_summaries: dict[str, str] = {}
    option_dates: dict[str, date] = {}
    for po in prior_options or []:
        sid = po.get("slotId", "")
        lbl = po.get("label", "")
        summ = po.get("summary", "") or (f"Đặt lịch khám · {lbl}" if lbl else "")
        if sid:
            prior_slot_ids.add(sid)
            option_summaries[sid] = summ
            opt_day = _prior_option_date(summ, lbl, today)
            if opt_day is not None:
                option_dates[sid] = opt_day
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

    if active_cancel_choices and parse_list_pick(message, active_cancel_choices) is not None:
        proposal, reply_text, next_choices = _resolve_cancel_outcome(
            scheduling,
            patient_id,
            message,
            last_booked_appointment_id=last_booked_appointment_id,
            prior_cancel_choices=active_cancel_choices,
            now=turn_now,
        )
        return TurnResult(
            reply_text,
            [],
            proposal=proposal,
            rounds_used=0,
            attempts=[],
            cancel_choices=next_choices,
        )

    answering = _asked_for_date(history)
    conflict = conflicting_dates(message, today, answering=answering)
    if conflict:
        return TurnResult(_which_day_reply(conflict), cancel_choices=active_cancel_choices)
    unusable = unusable_date(message, today, answering=answering)
    if unusable is not None:  # answered here: no other day is searched in its place, and no model is called
        return TurnResult(_unusable_date_reply(unusable), cancel_choices=active_cancel_choices)
    clash = weekday_clash(message, today)
    if clash is not None:  # a named weekday that is another day: asked, never guessed
        return TurnResult(_weekday_clash_reply(clash), cancel_choices=active_cancel_choices)

    _, base_system = prompts.load(TASK)
    system = base_system + _build_calendar_context(prior_options)
    messages = [ChatMessage("system", system), *history, ChatMessage("user", message)]
    previous_user = next((m.content for m in reversed(history) if m.role == "user"), "")
    requested = requested_date(message, today, answering=answering) or carried_date(message, previous_user, today)
    if names is not None and router.budget_exhausted():  # no model will be called: do not wait for the names
        raise BookingUnavailableError
    known_pii: dict[str, Sequence[str]] = {}
    try:
        if names is not None:
            known_pii["PERSON"] = names()(max(0.0, min(NAME_TIMEOUT_SECONDS, deadline - time.monotonic())))
    except ShpError as exc:
        LOG.warning("name lookup failed, no model called: %s", exc.info.code)
        raise BookingUnavailableError from None
    options: list[Option] = []
    attempts: list[RouterResult] = []
    options_scope: tuple[str, str | None] | None = None  # specialty and doctor of the slots in `options`
    scope_slot_ids: set[str] = set()
    discarded_slot_ids: set[str] = set()
    turn_slot_practitioners: dict[str, str] = {}
    turn_doctor: str | None = None  # first doctor searched in the turn; a card may only be for this doctor
    empty_searches: list[_EmptySearch] = []
    search_failed = False
    listed_appointments: list[str] = []  # lines of the last successful list call, with a parsed time
    nothing_upcoming = False  # the last list call succeeded and returned no coming appointment

    changing = is_reschedule(message) or asks_to_change(message)

    def discard_options() -> None:
        nonlocal options, options_scope
        for sid in scope_slot_ids:
            if sid not in prior_slot_ids:
                discarded_slot_ids.add(sid)
                option_summaries.pop(sid, None)
                option_dates.pop(sid, None)
        scope_slot_ids.clear()
        options, options_scope = [], None

    def is_other_doctor_slot(slot_id: str) -> bool:
        return turn_doctor is not None and turn_slot_practitioners.get(slot_id) != turn_doctor

    def closing_reply(fallback: str) -> str:
        """Keep the reply consistent with what the searches of the turn actually found."""
        if has_cancel_intent(message):
            return fallback
        if options:
            # On a reschedule, inviting the patient to book a slot would undo NO_CARD_REPLY.
            if (empty_searches or search_failed) and not changing:
                return _slots_reply(requested, options)
            return fallback
        if requested is None or search_failed or not empty_searches:
            return fallback
        return _no_slot_reply(requested, empty_searches)

    for round_no in range(1, MAX_ROUNDS + 1):
        if time.monotonic() >= deadline:
            return TurnResult(
                closing_reply(DEFAULT_REPLY_NO_CONVERGENCE),
                options,
                rounds_used=round_no - 1,
                attempts=attempts,
                cancel_choices=active_cancel_choices,
            )
        result = router.complete(TASK, messages, known_pii, tools=TOOL_SCHEMAS)
        attempts.append(result)
        if not result.answered:
            raise BookingUnavailableError
        # Before anything can replace the text or propose a card, also in a round that calls tools.
        urgent = emergency_reply(result.text, message)
        if urgent:
            return TurnResult(
                with_claim_note(urgent, message),
                options,
                rounds_used=round_no,
                attempts=attempts,
                cancel_choices=active_cancel_choices,
            )
        if not result.tool_calls:
            auto_proposal: PendingProposal | None = None
            next_cancel_choices: list[str] = []
            if (
                options
                and not changing
                and not mentions_cancel(message)
                and _BOOKING_INTENT_RE.search(message)
                and (requested is None or option_dates.get(options[0].slot_id) == requested)
                and not is_other_doctor_slot(options[0].slot_id)
            ):
                top = options[0]
                auto_proposal = PendingProposal(
                    "book_appointment",
                    {"slotId": top.slot_id, "patientId": patient_id},
                    top.summary or f"Đặt lịch khám · {top.label}",
                )
            reply_text = usable_reply(result.text, message, cut_off=result.finish_reason == "length")
            model_text = reply_text
            if changing and model_text:
                # A change request gets no card of the server's own: the model's explanation is sent with the note,
                # and no later branch may replace it.
                return TurnResult(
                    with_claim_note(model_text, message, no_card=True),
                    options,
                    rounds_used=round_no,
                    attempts=attempts,
                )
            if not reply_text and options:
                # A change request is not invited to book: that would leave the old appointment as it is.
                reply_text = NO_CARD_REPLY if changing else _slots_reply(requested, options)
            elif not reply_text:
                reply_text = DEFAULT_REPLY_NO_CONVERGENCE
            if auto_proposal is None and not changing and has_cancel_intent(message):
                auto_proposal, reply_text, next_cancel_choices = _resolve_cancel_outcome(
                    scheduling,
                    patient_id,
                    message,
                    last_booked_appointment_id=last_booked_appointment_id,
                    prior_cancel_choices=active_cancel_choices,
                    now=turn_now,
                )
            own_list_reply = False
            if auto_proposal is None and claims_card(reply_text):
                # Never claim a card that is not shown; slots that were found still answer the message, unless it
                # asks about the patient's own appointments and they were listed in this turn (from tool data).
                text = normalize_text(message)
                own_list_reply = (
                    bool(listed_appointments)
                    and _OWN_APPOINTMENTS_RE.search(text) is not None
                    and _FREE_SLOTS_RE.search(text) is None
                )
                if options and not own_list_reply:
                    reply_text = _slots_reply(requested, options)
                elif listed_appointments:
                    reply_text = _appointments_reply(listed_appointments)
                else:
                    reply_text = NO_CARD_REPLY
                    if nothing_upcoming:
                        cancelling = has_cancel_intent(message)
                        reply_text = NO_UPCOMING_APPOINTMENTS_REPLY if cancelling else NOTHING_UPCOMING_REPLY
            if (
                auto_proposal is not None
                and auto_proposal.tool == "book_appointment"
                and "xac nhan" not in normalize_text(reply_text)
            ):
                reply_text = f"{reply_text}\n{WAITING_NOTE}"
            if (
                auto_proposal is not None
                and options
                and (empty_searches or search_failed)
                and not has_cancel_intent(message)
            ):
                reply_text = (
                    "Đã tìm thấy khung giờ khám phù hợp. "
                    "Vui lòng kiểm tra thông tin và bấm Xác nhận bên dưới (hiệu lực 5 phút):"
                )
            if (
                auto_proposal is None
                and not own_list_reply
                and not next_cancel_choices
                and not has_cancel_intent(message)
            ):
                reply_text = closing_reply(reply_text)
            # The server's own texts are true as they are; only what the model wrote gets the note.
            reply_text = noted_reply(model_text, reply_text, message, replaced=WAITING_NOTE)
            return TurnResult(
                reply_text,
                options,
                proposal=auto_proposal,
                rounds_used=round_no,
                attempts=attempts,
                cancel_choices=next_cancel_choices,
            )
        # The model writes placeholders; the booking needs the real values, and the router masks them again next round.
        tool_calls = tuple(
            replace(c, arguments=result.restore(c.arguments, json_text=True) if c.arguments else c.arguments)
            for c in result.tool_calls
        )
        messages.append(_assistant_tool_call_message(result.text, tool_calls))
        for call in tool_calls:
            try:
                raw = json.loads(call.arguments) if call.arguments else {}
                normalized = _normalize_llm_tool_args(
                    call.name,
                    raw if isinstance(raw, dict) else {},
                    user_message=message,
                    requested=requested,
                    today=today,
                )
                args = validate_args(call.name, normalized)
            except (ToolValidationError, json.JSONDecodeError) as exc:
                messages.append(_tool_result_message(call.id, {"error": str(exc)}))
                continue
            if call.name == SEARCH_SLOTS:
                doctors = scheduling.list_doctors(args["specialty"])
                doctor_names = {d["practitionerId"]: d["name"] for d in doctors}
                pid = args.get("practitionerId")
                scope = (args["specialty"], pid)
                turn_doctor = turn_doctor or pid
                try:
                    slots = scheduling.search_slots(
                        args["specialty"],
                        date.fromisoformat(args["from"]),
                        date.fromisoformat(args["to"]),
                        pid,
                    )
                except ShpError as exc:
                    search_failed = True
                    if scope != options_scope:
                        discard_options()
                    messages.append(_tool_result_message(call.id, {"error": exc.info.code}))
                    continue
                for s in slots:
                    if slot_pid := _extract_slot_practitioner_id(s) or pid:
                        turn_slot_practitioners[str(s.get("id") or "")] = slot_pid
                if requested is not None:
                    slots = [s for s in slots if (dt := _slot_vn_datetime(s)) is not None and dt.date() == requested]
                picked = _filter_and_pick_slots(slots, args.get("shift", "all"), max_options=6)
                found = [format_slot(s, doctor_names, args["specialty"]) for s in picked]
                if found:
                    if options_scope is not None and scope != options_scope:
                        discard_options()
                    options, options_scope = found, scope
                    for s, o in zip(picked, found, strict=True):
                        scope_slot_ids.add(o.slot_id)
                        discarded_slot_ids.discard(o.slot_id)
                        option_summaries[o.slot_id] = o.summary
                        if (dt := _slot_vn_datetime(s)) is not None:
                            option_dates[o.slot_id] = dt.date()
                else:
                    # An empty shift keeps the slots of another shift, but not those of another doctor or specialty.
                    if scope != options_scope:
                        discard_options()
                    empty_searches.append(
                        _EmptySearch(args["specialty"], args["shift"], pid, doctor_names.get(pid) if pid else None)
                    )
                messages.append(
                    _tool_result_message(
                        call.id,
                        {
                            "totalMatchingFreeSlots": len(slots),
                            "doctorsInSpecialty": doctors[:12],
                            "slots": [{"slotId": o.slot_id, "when": o.label} for o in found],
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
                    listed_appointments = []  # a failed list call leaves no list to fall back on
                    nothing_upcoming = False
                    messages.append(_tool_result_message(call.id, {"error": exc.info.code}))
                    continue
                formatted_appts: list[dict[str, Any]] = []
                past_appts: list[dict[str, Any]] = []
                unreadable = 0
                listed_appointments = []  # this call replaces the list of an earlier call in the turn
                for a in appts:
                    appt_id = str(a["id"])
                    dt_vn = _slot_vn_datetime(a)
                    when_str = (
                        f"{_VN_WEEKDAYS[dt_vn.weekday()]}, {dt_vn.strftime('%d/%m/%Y lúc %H:%M')}"
                        if dt_vn
                        else a.get("start")
                    )
                    spec_code, spec_disp, doc_disp = _extract_appointment_details(a, scheduling)
                    ends = _slot_vn_datetime({"start": a.get("end")}) or dt_vn
                    past = dt_vn is not None and ends is not None and ends <= turn_now
                    if dt_vn is not None and not past:
                        line = f"- {when_str}"
                        if spec_disp:
                            line += f" – {spec_disp}"
                        if doc_disp:
                            line += f" – {doc_disp}"
                        listed_appointments.append(line)
                    item: dict[str, Any] = {"appointmentId": appt_id, "start": a.get("start"), "when": when_str}
                    if spec_code:
                        item["specialty"] = spec_code
                    if spec_disp:
                        item["specialtyDisplay"] = spec_disp
                    if doc_disp:
                        item["doctor"] = doc_disp
                    if dt_vn is None:
                        unreadable += 1
                    else:
                        (past_appts if past else formatted_appts).append(item)
                nothing_upcoming = not formatted_appts and not unreadable
                payload: dict[str, Any] = {
                    "appointments": formatted_appts,
                    "note": "Only appointments still booked are read here. Completed and cancelled visits are not "
                    "included, so their absence does not mean there are none.",
                }
                if asks_for_past(message):
                    payload["pastAppointments"] = past_appts
                elif past_appts:
                    payload["omittedPastCount"] = len(past_appts)
                if unreadable:
                    payload["unreadableDateCount"] = unreadable
                messages.append(_tool_result_message(call.id, payload))
            elif call.name == PROPOSE_BOOKING:
                slot_id = args["slotId"]
                if slot_id in discarded_slot_ids:
                    messages.append(
                        _tool_result_message(
                            call.id,
                            {
                                "error": (
                                    f"Slot {slot_id} is no longer valid after the search scope changed. "
                                    "Offer a valid slot from the current search."
                                )
                            },
                        )
                    )
                    continue
                if is_other_doctor_slot(slot_id):
                    messages.append(
                        _tool_result_message(
                            call.id,
                            {
                                "error": (
                                    f"Slot {slot_id} belongs to another doctor than the one searched. "
                                    "List alternatives with the doctor's name and let the patient choose "
                                    "before proposing a booking."
                                )
                            },
                        )
                    )
                    continue
                if requested is not None and option_dates.get(slot_id) != requested:
                    messages.append(
                        _tool_result_message(
                            call.id,
                            {
                                "error": (
                                    f"Slot {slot_id} is not on the requested date {requested.isoformat()}. "
                                    f"Search slots on {requested.isoformat()} first."
                                )
                            },
                        )
                    )
                    continue
                chosen_summary = option_summaries.get(slot_id)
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
                cancel, reply_text, next_cancel_choices = _resolve_cancel_outcome(
                    scheduling,
                    patient_id,
                    message,
                    last_booked_appointment_id=last_booked_appointment_id,
                    prior_cancel_choices=active_cancel_choices,
                    proposed_id=args["appointmentId"],
                    now=turn_now,
                )
                return TurnResult(
                    reply_text,
                    options,
                    cancel,
                    round_no,
                    attempts,
                    cancel_choices=next_cancel_choices,
                )
    return TurnResult(
        closing_reply(DEFAULT_REPLY_NO_CONVERGENCE),
        options,
        rounds_used=MAX_ROUNDS,
        attempts=attempts,
        cancel_choices=active_cancel_choices,
    )
