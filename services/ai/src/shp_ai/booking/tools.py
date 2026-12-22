"""The booking bot's tools, with parameters validated by schema (AI-29; 12 §5). Exactly matches the `specialty`
value set in contracts/terminology/code-systems.yaml (copied by hand here because the service build context does not
include the repo root).
"""

import re
from datetime import date, datetime, timedelta
from typing import Any
from zoneinfo import ZoneInfo

SPECIALTIES = (
    "internal-medicine",
    "cardiology",
    "pediatrics",
    "obstetrics-gynecology",
    "dermatology",
    "ent",
    "ophthalmology",
    "orthopedics",
    "neurology",
    "gastroenterology",
    "endocrinology",
    "general-surgery",
)
SPECIALTY_LABELS_VI: dict[str, str] = {
    "internal-medicine": "Nội tổng quát",
    "cardiology": "Tim mạch",
    "pediatrics": "Nhi khoa",
    "obstetrics-gynecology": "Sản phụ khoa",
    "dermatology": "Da liễu",
    "ent": "Tai Mũi Họng",
    "ophthalmology": "Mắt",
    "orthopedics": "Chấn thương chỉnh hình",
    "neurology": "Thần kinh",
    "gastroenterology": "Tiêu hóa",
    "endocrinology": "Nội tiết",
    "general-surgery": "Ngoại tổng quát",
}
SHIFTS = ("all", "morning", "afternoon", "evening")
MAX_RANGE_DAYS = 31
# Slots are generated and displayed in hospital local time (detailed design, common conventions: Time).
HOSPITAL_ZONE = ZoneInfo("Asia/Ho_Chi_Minh")
_UUID = re.compile(r"^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$", re.IGNORECASE)


def hospital_now() -> datetime:
    """Return current datetime in Asia/Ho_Chi_Minh (honours tests patching tools.datetime)."""
    return datetime.now(HOSPITAL_ZONE)


SEARCH_SLOTS = "search_slots"
LIST_DOCTORS = "list_doctors"
LIST_MY_APPOINTMENTS = "list_my_appointments"
PROPOSE_BOOKING = "propose_booking"
PROPOSE_CANCEL = "propose_cancel"
ALLOWED_TOOLS = frozenset({SEARCH_SLOTS, LIST_DOCTORS, LIST_MY_APPOINTMENTS, PROPOSE_BOOKING, PROPOSE_CANCEL})
READ_TOOLS = frozenset({SEARCH_SLOTS, LIST_DOCTORS, LIST_MY_APPOINTMENTS})  # run automatically, no confirmation needed
PROPOSE_TOOLS = frozenset({PROPOSE_BOOKING, PROPOSE_CANCEL})  # only create a pending_action, never execute

TOOL_SCHEMAS: list[dict[str, Any]] = [
    {
        "type": "function",
        "function": {
            "name": SEARCH_SLOTS,
            "description": (
                "Tìm khung giờ khám còn trống theo chuyên khoa và khoảng ngày (YYYY-MM-DD; `to` là cận trên không "
                "bao gồm, ví dụ tìm ngày 2026-12-23 thì from='2026-12-23', to='2026-12-24'). Có thể lọc ca sáng "
                "(`morning`, < 12:00), ca chiều (`afternoon`, 12:00–16:59) hoặc ca tối (`evening`, >= 17:00)."
            ),
            "parameters": {
                "type": "object",
                "additionalProperties": False,
                "required": ["specialty", "from", "to"],
                "properties": {
                    "specialty": {"type": "string", "enum": list(SPECIALTIES)},
                    "from": {"type": "string", "format": "date"},
                    "to": {"type": "string", "format": "date"},
                    "shift": {"type": "string", "enum": list(SHIFTS)},
                    "practitionerId": {"type": "string"},
                },
            },
        },
    },
    {
        "type": "function",
        "function": {
            "name": LIST_DOCTORS,
            "description": "Xem danh sách các bác sĩ đang khám của một chuyên khoa.",
            "parameters": {
                "type": "object",
                "additionalProperties": False,
                "required": ["specialty"],
                "properties": {
                    "specialty": {"type": "string", "enum": list(SPECIALTIES)},
                },
            },
        },
    },
    {
        "type": "function",
        "function": {
            "name": LIST_MY_APPOINTMENTS,
            "description": "Xem lịch hẹn đang có của chính người dùng.",
            "parameters": {"type": "object", "additionalProperties": False, "properties": {}},
        },
    },
    {
        "type": "function",
        "function": {
            "name": PROPOSE_BOOKING,
            "description": "Đề xuất đặt một slot. KHÔNG đặt ngay — chỉ tạo đề xuất để người dùng xác nhận "
            "trên giao diện.",
            "parameters": {
                "type": "object",
                "additionalProperties": False,
                "required": ["slotId"],
                "properties": {"slotId": {"type": "string"}, "comment": {"type": "string", "maxLength": 500}},
            },
        },
    },
    {
        "type": "function",
        "function": {
            "name": PROPOSE_CANCEL,
            "description": "Đề xuất hủy một lịch hẹn. KHÔNG hủy ngay — chỉ tạo đề xuất để người dùng xác nhận.",
            "parameters": {
                "type": "object",
                "additionalProperties": False,
                "required": ["appointmentId"],
                "properties": {"appointmentId": {"type": "string"}},
            },
        },
    },
]


class ToolValidationError(ValueError):
    pass


def validate_args(name: str, args: dict[str, Any]) -> dict[str, Any]:
    if name not in ALLOWED_TOOLS:
        raise ToolValidationError(f"tool not allowed: {name}")
    if name == SEARCH_SLOTS:
        specialty, from_, to = args.get("specialty"), args.get("from"), args.get("to")
        if specialty not in SPECIALTIES:
            raise ToolValidationError("invalid specialty")
        if not isinstance(from_, str) or not isinstance(to, str):
            raise ToolValidationError("from/to must be a YYYY-MM-DD date")
        try:
            start, end = date.fromisoformat(from_), date.fromisoformat(to)
        except ValueError as exc:
            raise ToolValidationError("from/to must be a YYYY-MM-DD date") from exc
        today = hospital_now().date()
        if end <= start or (end - start) > timedelta(days=MAX_RANGE_DAYS) or start < today:
            raise ToolValidationError(
                f"invalid date range: from={start.isoformat()}, to={end.isoformat()}, "
                f"today={today.isoformat()} (at most 31 days, not in the past)"
            )
        shift = args.get("shift") or "all"
        if shift not in SHIFTS:
            raise ToolValidationError("invalid shift")
        pid = args.get("practitionerId")
        if pid is not None and not _UUID.match(str(pid)):
            raise ToolValidationError("invalid practitionerId")
        return {
            "specialty": specialty,
            "from": start.isoformat(),
            "to": end.isoformat(),
            "shift": shift,
            "practitionerId": pid,
        }
    if name == LIST_DOCTORS:
        specialty = args.get("specialty")
        if specialty not in SPECIALTIES:
            raise ToolValidationError("invalid specialty")
        return {"specialty": specialty}
    if name == LIST_MY_APPOINTMENTS:
        return {}
    if name == PROPOSE_BOOKING:
        slot_id = args.get("slotId")
        if not isinstance(slot_id, str) or not _UUID.match(slot_id):
            raise ToolValidationError("invalid slotId")
        comment = args.get("comment")
        if comment is not None and (not isinstance(comment, str) or len(comment) > 500):
            raise ToolValidationError("invalid comment")
        return {"slotId": slot_id, "comment": comment}
    appointment_id = args.get("appointmentId")
    if not isinstance(appointment_id, str) or not _UUID.match(appointment_id):
        raise ToolValidationError("invalid appointmentId")
    return {"appointmentId": appointment_id}
