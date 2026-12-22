"""The visit day a patient wrote, read only when the message positively ties a date to the wanted visit.

The result overrides the model's search range, so every doubt returns None: a missed lock leaves the model's own range
in place, while a wrong lock searches a day the patient never asked for.
"""

import re
import unicodedata
from datetime import date, timedelta

from shp_ai.booking.cancel_guard import is_reschedule
from shp_ai.booking.tools import SPECIALTY_LABELS_VI


def _fold(text: str) -> str:
    """Strip Vietnamese diacritics one character for one, so positions match the accented text."""
    return "".join(unicodedata.normalize("NFD", c)[0] for c in text).replace("đ", "d")


# A dash needs a year ("8-10 giờ" is a time range) and "24/7" alone is not a date.
_DATE_RE = re.compile(
    r"(?<![\d/-])(?:(?P<iso>\d{4}-\d{2}-\d{2})"
    r"|(?!24/7(?![/\d]))(?P<dmy>\d{1,2}/\d{1,2}(?:/\d{4})?|\d{1,2}-\d{1,2}-\d{4})"
    r"|(?P<d>\d{1,2})\s+thang\s+(?P<m>\d{1,2})(?:\s+nam\s+(?P<y>\d{4}))?)(?![\d/-])"
)
_CLAUSE_BREAK_RE = re.compile(r"[,.;!?\n]|(?<!\w)nhung(?!\w)")
_QUESTION_END_RE = re.compile(r"\s*(?<!\w)(?:duoc\s+)?(?:khong|ko|hong|chua)(?:\s+a)?\s*$")

# Booking, visit and slot words that govern the date after them ("đặt lịch khám ... ngày D").
_TRIGGER = (
    r"(?:(?<!co )dat\s+(?:lich|kham|hen|cho)|(?:muon|can|dinh|xin|dang\s+ky)\s+(?:di\s+)?(?:tai\s+)?(?:kham|dat)"
    r"|tim\s+(?:lich|gio|khung\s+gio|slot)|khung\s+gio|gio\s+trong|lich\s+trong"
    r"|con\s+(?:lich|khung\s+gio|gio|cho|slot)|book|(?:is\s+there|any|free|available)(?:\s+an?)?\s+slots?)"
)
_SPECIALTY_WORDS = {w for label in SPECIALTY_LABELS_VI.values() for w in _fold(label.lower()).split()}
_FILLER_WORDS = (
    "kham benh lich hen tai gio khung slot cho trong khoa chuyen bac si vao buoi sang chieu toi hom ngay "
    "duoc giup minh em be con a an the for on visit appointment me my"
)
_WEEKDAY = r"thu\s+(?:hai|ba|tu|nam|sau|bay|[2-7])"
_FILLER = "|".join(
    [
        *sorted(set(_FILLER_WORDS.split()) | _SPECIALTY_WORDS | {re.escape(code) for code in SPECIALTY_LABELS_VI}),
        _WEEKDAY,
    ]
)
_BEFORE_DATE_RE = re.compile(rf"(?<!\w){_TRIGGER}(?:\s+(?:{_FILLER}))*\s*$")
# "Có lịch ... ngày D" only asks for a visit when it is a question.
_HAS_SLOT_RE = re.compile(rf"(?<!\w)co\s+(?:lich|khung\s+gio|slot|cho)(?:\s+(?:{_FILLER}))*\s*$")
# The other word order: "ngày D có lịch ...", "ngày D tôi muốn khám".
_LEAD_IN_TOKEN = rf"(?:cho(?:\s+toi)?\s+hoi|sang|chieu|toi|buoi|hom|vao|ngay|{_WEEKDAY}|on)"
_LEAD_IN_RE = re.compile(rf"^\s*(?:{_LEAD_IN_TOKEN}(?:\s+{_LEAD_IN_TOKEN})*\s*)?$")
_AFTER_DATE_RE = re.compile(
    r"^\s*(?:(?:thi\s+)?(?:co|con)\s+(?:lich|khung\s+gio|gio|cho|slot)"
    r"|(?:toi|minh|em)\s+(?:muon|can)\s+(?:dat|di\s+kham|kham))(?!\w)"
)

# Negation, bounds, alternatives, the past and births: any of these in the date's clause leaves the range alone.
_DOUBT_FOLDED_RE = re.compile(
    r"(?<!\w)(?:khong|ko|dung|chang|chua|cha|not|no|never|don't|dont|can't"
    r"|sau|truoc|hoac|or|tro\s+(?:di|ve|len|lai)|do\s+di|after|before|from|until|except"
    r"|(?:tu|den|tru|ngoai)\s+ngay(?=\s*$)|ket\s+qua|hom\s+qua|da\s+(?:kham|dat|di)|roi"
    r"|sinh|born|birth\w*|dob)(?!\w)"
)
# Matched before folding. A literal "toi ngay" is unaccented and may mean "until", except after "cho", "con" or "giup".
_DOUBT_ACCENTED_RE = re.compile(
    r"(?<!\w)(?:từ|đến|tới|trừ|ngoài|hay|đã|rồi|vừa|từng|(?<!cho )(?<!con )(?<!giup )(?<!giúp )toi(?=\s+ngay))(?!\w)"
)

_CANCEL_RE = re.compile(r"(?<!\w)(?:hủy|huỷ|cancel|huy\s+(?:lich|hen|cuoc|giup|ca|bo))(?!\w)")
_CHANGE_RE = re.compile(
    r"(?<!\w)(?:đổi|dời|chuyển(?!\s+khoa)|hoãn|reschedule|postpone|move|change"
    r"|(?:doi|chuyen|hoan)\s+(?:lich|hen|ngay|gio|cuoc|sang|qua))(?!\w)"
)
# When changing a booking, a date names the old one unless it follows "sang", "qua", "thành" or "to".
_NEW_DATE_RE = re.compile(r"(?<!\w)(?<!hom )(?P<marker>sang|qua|thanh|to)(?:\s+ngay)?\s*$")
_NEW_DATE_MARKERS = {"sang", "qua", "thành", "thanh", "to"}  # not "sáng" (morning)

# A date without a year that has passed means next year only this close to it; otherwise it is a past day.
_NEXT_YEAR_HORIZON = timedelta(days=90)
_MAX_AHEAD = timedelta(days=366)


def requested_date(message: str, today: date) -> date | None:
    """The one day the patient wants to visit, or None when the message does not clearly say so."""
    text = unicodedata.normalize("NFC", message).lower()
    folded = _fold(text)
    matches = list(_DATE_RE.finditer(folded))
    if len(matches) != 1 or _CANCEL_RE.search(text):
        return None
    found = matches[0]

    start = max((m.end() for m in _CLAUSE_BREAK_RE.finditer(folded, 0, found.start())), default=0)
    stop = _CLAUSE_BREAK_RE.search(folded, found.end())
    end = stop.start() if stop else len(folded)
    head = folded[start : found.start()]
    tail = folded[found.end() : end]
    asked = _QUESTION_END_RE.search(tail)
    if asked:
        tail = tail[: asked.start()]
    if _DOUBT_FOLDED_RE.search(head) or _DOUBT_FOLDED_RE.search(tail) or _DOUBT_ACCENTED_RE.search(text[start:end]):
        return None

    if _CHANGE_RE.search(text) or is_reschedule(message):
        marker = _NEW_DATE_RE.search(head)
        if not marker or text[start + marker.start("marker") : start + marker.end("marker")] not in _NEW_DATE_MARKERS:
            return None
    elif not (
        _BEFORE_DATE_RE.search(head)
        or (asked and _HAS_SLOT_RE.search(head))
        or (_LEAD_IN_RE.search(head) and _AFTER_DATE_RE.search(tail))
    ):
        return None
    return _to_date(found, today)


def _to_date(found: re.Match[str], today: date) -> date | None:
    try:
        if found["iso"]:
            day, year_written = date.fromisoformat(found["iso"]), True
        else:
            parts = re.split("[/-]", found["dmy"]) if found["dmy"] else [found["d"], found["m"], found["y"]]
            year = parts[2] if len(parts) > 2 else None
            day, year_written = date(int(year or today.year), int(parts[1]), int(parts[0])), bool(year)
            if not year_written and day < today:
                day = day.replace(year=today.year + 1)
                if day - today > _NEXT_YEAR_HORIZON:
                    return None
    except ValueError:
        return None
    return day if today <= day <= today + _MAX_AHEAD else None
