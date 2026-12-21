"""Does a cancel request name something that is not true of the appointment about to be offered? (AC-14.1, AC-14.2)

The cancel card is built by a model or by a rule, so what the patient named (appointment id, date, time, doctor,
specialty) is checked here against the target. When in doubt the answer is "mismatch": no card is better than a card
for the wrong appointment.
"""

import re
import unicodedata
from datetime import datetime, timedelta

from shp_ai.booking.tools import SPECIALTY_LABELS_VI

_UUID_RE = re.compile(r"[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}", re.IGNORECASE)
_CODE_RE = re.compile(r"\bmã(?:\s+(?:số|lịch|hẹn|là))*\s*[:#]?\s*([a-z0-9-]*\d[a-z0-9-]*)", re.IGNORECASE)
_ISO_DATE_RE = re.compile(r"(?<!\d)\d{4}-(\d{1,2})-(\d{1,2})(?!\d)")
_DAY_MONTH_RE = re.compile(r"(?<![\d/])(\d{1,2})(?:/|\s+tháng\s+)(\d{1,2})(?![\d])", re.IGNORECASE)
_TIME_RE = re.compile(
    r"(?<![\d/:])(\d{1,2})\s*(?:h|g|giờ|:)\s*(\d{2})?(?!\w)(?!\s*(?:nữa|trước|đồng))"
    r"(?:\s*(rưỡi))?(?:\s*(sáng|trưa|chiều|tối|am|pm))?",
    re.IGNORECASE,
)
_WEEKDAY_RE = re.compile(r"\b(?:thứ\s+(hai|ba|tư|năm|sáu|bảy|[2-7])|(chủ\s+nhật))\b", re.IGNORECASE)
_WEEKDAYS = {"hai": 0, "2": 0, "ba": 1, "3": 1, "tư": 2, "4": 2, "năm": 3, "5": 3, "sáu": 4, "6": 4, "bảy": 5, "7": 5}
_RELATIVE_DAYS = (
    (re.compile(r"\bhôm\s+nay\b", re.IGNORECASE), 0),
    (re.compile(r"\b(?:ngày|sáng|trưa|chiều|tối|hôm|lịch)\s+mai\b", re.IGNORECASE), 1),
    (re.compile(r"\bngày\s+(?:kia|mốt)\b", re.IGNORECASE), 2),
)
_DOCTOR_RE = re.compile(r"(?:\bbác\s+s[ĩỹ]|\bbs\b\.?|\bdr\b\.?)\s*((?:[^\W\d_]+[ \t]*){1,5})", re.IGNORECASE)


def named_ids(message: str) -> set[str]:
    """Appointment ids and codes written in the message, lower case."""
    text = unicodedata.normalize("NFC", message)
    codes = {m.lower() for m in _CODE_RE.findall(_UUID_RE.sub(" ", text))}
    return {m.lower() for m in _UUID_RE.findall(text)} | codes


def _named_doctor(text: str) -> set[str]:
    words: set[str] = set()
    for match in _DOCTOR_RE.finditer(text):
        for word in match.group(1).split():
            if not word[0].isupper():
                break
            words.add(word.casefold())
    return words


def _time_matches(found: tuple[str, str, str, str], start: datetime) -> bool:
    hour_text, minute_text, half, period = found
    hour = int(hour_text)
    if period.casefold() in ("chiều", "tối", "pm") and hour < 12:
        hour += 12
    minute = 30 if half else int(minute_text) if minute_text else None
    return hour == start.hour and (minute is None or minute == start.minute)


def contradicts(
    message: str,
    appointment_id: str,
    start: datetime,
    specialty_code: str | None,
    doctor: str | None,
    now: datetime,
) -> bool:
    """True when the message names an id, date, time, doctor or specialty the appointment does not have.

    `start` and `now` are in hospital local time.
    """
    text = unicodedata.normalize("NFC", message)
    if any(named != appointment_id.lower() for named in named_ids(text)):
        return True
    text = _UUID_RE.sub(" ", text)

    days_months = {(int(d), int(m)) for d, m in _DAY_MONTH_RE.findall(text)}
    days_months |= {(int(d), int(m)) for m, d in _ISO_DATE_RE.findall(text)}
    days_months |= {
        ((now + timedelta(days=n)).day, (now + timedelta(days=n)).month) for r, n in _RELATIVE_DAYS if r.search(text)
    }
    if days_months and (start.day, start.month) not in days_months:
        return True

    weekdays = {6 if sunday else _WEEKDAYS[name.casefold()] for name, sunday in _WEEKDAY_RE.findall(text)}
    if weekdays and start.weekday() not in weekdays:
        return True

    times = _TIME_RE.findall(text)
    if times and not any(_time_matches(found, start) for found in times):
        return True

    named = _named_doctor(text)
    if named and not named <= set(unicodedata.normalize("NFC", doctor or "").casefold().split()):
        return True

    specialties = {
        code
        for code, label in SPECIALTY_LABELS_VI.items()
        if re.search(rf"\b{re.escape(label)}\b", text, re.IGNORECASE)
    }
    return bool(specialties) and specialty_code is not None and specialty_code not in specialties
