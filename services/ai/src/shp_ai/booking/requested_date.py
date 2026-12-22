"""The visit day a patient wrote, read only when the message positively ties a date to the wanted visit.

The result overrides the model's search range, so every doubt returns None: a missed lock leaves the model's own range
in place, while a wrong lock searches a day the patient never asked for.
"""

import re
import unicodedata
from datetime import date, timedelta

from shp_ai.booking.cancel_guard import has_cancel_intent, is_reschedule
from shp_ai.booking.tools import SPECIALTY_LABELS_VI


def _fold(text: str) -> str:
    """Strip Vietnamese diacritics one character for one, so positions match the accented text."""
    return "".join(unicodedata.normalize("NFD", c)[0] for c in text).replace("đ", "d")


_HORIZ_SPACE_RE = re.compile(r"[^\S\n]+")
_NEWLINE_RE = re.compile(r"\n+")

# A dash needs a year ("8-10 giờ" is a time range) and "24/7" alone is not a date.
# All patterns below run after collapsing whitespace runs to a single space, keeping every match linear.
_DATE_RE = re.compile(
    r"(?<![\d/-])(?:(?P<iso>\d{4}-\d{2}-\d{2})"
    r"|(?!24/7(?![/\d]))(?P<dmy>\d{1,2}/\d{1,2}(?:/\d{4})?|\d{1,2}-\d{1,2}-\d{4})"
    r"|(?P<d>\d{1,2}) thang (?P<m>\d{1,2})(?: nam (?P<y>\d{4}))?)(?![\d/-])"
    r"|(?<!\w)(?P<rel>(?:hom|sang|chieu|toi|trua) nay|day after tomorrow|tomorrow|today"
    r"|(?<=ngay )(?:kia|mot)|mai)(?!\w)"
)
_PERSON_BEFORE_MAI_RE = re.compile(
    r"(?<!\w)(?:(?:bac si|bs\.?|dr\.?|ts\.?|pgs\.?|gs\.?|anh|chi|chu|co|ong|ba)(?: [a-z]+){0,3}"
    r"|be|em|chau|con|me|bo|vo|chong|cho|voi|cua|giup|gium|dum|ho) $"
)
_ALLOWED_NAY_HEADS = frozenset({"hôm", "hom", "sáng", "sang", "chiều", "chieu", "tối", "toi", "trưa", "trua"})
_CLAUSE_BREAK_RE = re.compile(r"[,.;!?\n？]|(?<!\w)nhung(?!\w)")
_QUESTION_END_RE = re.compile(r"(?:^| )(?:duoc )?(?:khong|ko|hong|chua)(?: a)? ?$")

# Booking, visit and slot words that govern the date after them ("đặt lịch khám ... ngày D").
_TRIGGER = (
    r"(?:(?<!co )dat (?:lich|kham|hen|cho)|(?:muon|can|dinh|xin|dang ky) (?:di )?(?:tai )?(?:kham|dat)"
    r"|tim (?:lich|gio|khung gio|slot)|khung gio|gio trong|lich trong"
    r"|con (?:lich|khung gio|gio|cho|slot)|book|(?:is there|any|free|available)(?: an?)? slots?)"
)
_SPECIALTY_WORDS = {w for label in SPECIALTY_LABELS_VI.values() for w in _fold(label.lower()).split()}
_FILLER_WORDS = (
    "kham benh lich hen tai gio khung slot cho trong khoa chuyen bac si vao buoi sang chieu toi hom ngay "
    "duoc giup minh em be con a an the for on visit appointment me my"
)
_WEEKDAY = r"thu (?:hai|ba|tu|nam|sau|bay|[2-7])"
_FILLER = "|".join(
    [
        *sorted(set(_FILLER_WORDS.split()) | _SPECIALTY_WORDS | {re.escape(code) for code in SPECIALTY_LABELS_VI}),
        _WEEKDAY,
    ]
)
_BEFORE_DATE_RE = re.compile(rf"(?<!\w){_TRIGGER}(?: (?:{_FILLER})){{0,20}} ?$")
# "Có lịch ... ngày D" only asks for a visit when it is a question.
_HAS_SLOT_RE = re.compile(rf"(?<!\w)co (?:lich|khung gio|slot|cho)(?: (?:{_FILLER})){{0,20}} ?$")
# The other word order: "ngày D có lịch ... không?", "ngày D tôi muốn khám".
_LEAD_IN_TOKEN = rf"(?:cho(?: toi)? hoi|sang|chieu|toi|buoi|hom|vao|ngay|{_WEEKDAY}|on)"
_LEAD_IN_RE = re.compile(rf"^ ?(?:{_LEAD_IN_TOKEN}(?: {_LEAD_IN_TOKEN}){{0,10}} ?)?$")
_AFTER_DATE_QUESTION_RE = re.compile(r"^ ?(?:(?:thi )?(?:co|con) (?:lich|khung gio|gio|cho|slot))(?!\w)")
_AFTER_DATE_INTENT_RE = re.compile(r"^ ?(?:(?:toi|minh|em|chau) (?:muon|can|dinh) (?:dat|di kham|tai kham|kham))(?!\w)")
_POSSESSIVE_RE = re.compile(r"(?<!\w)(?:cua (?:toi|minh|em|chau|anh|chi|ong|ba|me|bo)|my)(?!\w)")
_ALT_OR_CORRECTION_RE = re.compile(
    r"(?<!\w)(?:hoac|hay|or|nham|cung duoc|thi sao|khong thi|neu khong|khong duoc thi)(?!\w)"
)

# Negation, bounds, alternatives, the past and births: any of these in the date's clause leaves the range alone.
_DOUBT_FOLDED_RE = re.compile(
    r"(?<!\w)(?:khong|ko|dung|chang|chua|cha|not|no|never|don't|dont|can't"
    r"|sau|truoc|hoac|or|tro (?:di|ve|len|lai)|do di|after|before|from|until|except"
    r"|(?:(?<!thu )tu|den|tru|ngoai)(?: ngay)?(?= ?$)|ket qua|hom qua|da (?:kham|dat|di)|roi"
    r"|sinh|born|birth\w*|dob)(?!\w)"
)
# Matched before folding. A literal "toi ngay" is unaccented and may mean "until", except after "cho", "con" or "giup".
_DOUBT_ACCENTED_RE = re.compile(
    r"(?<!\w)(?:từ|đến|tới|trừ|ngoài|hay|đã|rồi|vừa|từng|(?<!cho )(?<!con )(?<!giup )(?<!giúp )toi(?= ngay))(?!\w)"
)

_CANCEL_EXACT_RE = re.compile(r"(?<!\w)(?:hủy|huỷ|cancel)(?!\w)")
_HUY_WORD_RE = re.compile(r"(?<!\w)huy(?!\w)")
_TITLE_BEFORE_HUY_RE = re.compile(r"(?<!\w)(?:bac si|bs\.?|dr\.?|ts\.?|pgs\.?|gs\.?|anh|chi|chu|co|ong|ba|be) $")
_CANCEL_AFTER_HUY_RE = re.compile(
    r"^ (?:lich|hen|cuoc|kham|giup|gium|dum|ho|cho|ca|bo|di|nhe|nha|voi|a|ban|oi|cai|so|muc|dong|ma|no"
    r"|vua|moi|sap|hien|da|dang|cua)(?!\w)"
)
_CANCEL_BEFORE_HUY_RE = re.compile(
    r"(?<!\w)(?:toi|minh|em|chau|muon|can|xin|nho|vui long|lam on|giup|gium|dum|ho|thoi) $"
)
_CLAUSE_BEFORE_RE = re.compile(r"(?:^|[,.;!?\n？:-]|(?<!\w)nhung) ?$")
_CLAUSE_AFTER_RE = re.compile(r"^ ?(?:$|[,.;!?\n？:-]|nhung(?!\w))")

_CHANGE_RE = re.compile(
    r"(?<!\w)(?:đổi|dời|chuyển(?! khoa)|hoãn|reschedule|postpone|move|change"
    r"|(?:doi|chuyen|hoan) (?:lich|hen|ngay|gio|cuoc|sang|qua))(?!\w)"
)
# When changing a booking, a date names the old one unless it follows "sang", "qua", "thành" or "to".
_NEW_DATE_RE = re.compile(r"(?<!\w)(?<!hom )(?P<marker>sang|qua|thanh|to)(?: ngay)? ?$")
_NEW_DATE_MARKERS = {"sang", "qua", "thành", "thanh", "to"}  # not "sáng" (morning)

# A date without a year that has passed means next year only this close to it; otherwise it is a past day.
_NEXT_YEAR_HORIZON = timedelta(days=90)
_MAX_AHEAD = timedelta(days=366)


def _has_cancel(collapsed: str, text: str, folded: str) -> bool:
    """True when the message expresses cancel intent, excluding a person named Huy."""
    if _CANCEL_EXACT_RE.search(text):
        return True
    huy_matches = list(_HUY_WORD_RE.finditer(folded))
    if not huy_matches:
        return False
    if has_cancel_intent(collapsed):
        return True
    for match in huy_matches:
        if text[match.start() : match.end()] != "huy":
            continue
        before = folded[max(0, match.start() - 16) : match.start()]
        if _TITLE_BEFORE_HUY_RE.search(before):
            continue
        after = folded[match.end() : match.end() + 16]
        if (
            _CANCEL_AFTER_HUY_RE.search(after)
            or _CANCEL_BEFORE_HUY_RE.search(before)
            or (_CLAUSE_BEFORE_RE.search(before) and _CLAUSE_AFTER_RE.search(after))
        ):
            return True
    return False


def _is_valid_date_match(found: re.Match[str], collapsed: str, text: str, folded: str) -> bool:
    """Exclude false-positive relative date hits (e.g. a person named Mai, 'mãi', 'này', 'một')."""
    rel = found["rel"]
    if rel is None:
        return True
    raw_low = text[found.start() : found.end()]
    if rel == "mai":
        if raw_low != "mai":
            return False
        before = folded[max(0, found.start() - 40) : found.start()]
        if _PERSON_BEFORE_MAI_RE.search(before):
            return False
        if collapsed[found.start()].isupper() and not before.endswith("ngay ") and not _CLAUSE_BEFORE_RE.search(before):
            return False
        return True
    if rel.endswith(" nay"):
        head_word, tail_word = raw_low.split(" ", 1)
        return tail_word == "nay" and head_word in _ALLOWED_NAY_HEADS
    if rel == "mot":
        return raw_low in {"mốt", "mot"}
    if rel == "kia":
        return raw_low == "kia"
    return True


def _clauses_with_dates(
    folded: str, dates: list[re.Match[str]]
) -> list[tuple[int, int, str, str, list[re.Match[str]]]]:
    """Group date matches by clause `(start, end, prev_delim, next_delim, dates)` in one linear pass."""
    clauses: list[tuple[int, int, str, str, list[re.Match[str]]]] = []
    pos = 0
    prev_delim = ""
    date_idx = 0
    total_dates = len(dates)
    for brk in _CLAUSE_BREAK_RE.finditer(folded):
        end = brk.start()
        next_delim = brk.group(0)
        in_clause: list[re.Match[str]] = []
        while date_idx < total_dates and dates[date_idx].start() < end:
            if dates[date_idx].start() >= pos:
                in_clause.append(dates[date_idx])
            date_idx += 1
        if in_clause:
            clauses.append((pos, end, prev_delim, next_delim, in_clause))
        pos = brk.end()
        prev_delim = next_delim
    tail_dates = [d for d in dates[date_idx:] if d.start() >= pos]
    if tail_dates:
        clauses.append((pos, len(folded), prev_delim, "", tail_dates))
    return clauses


def requested_date(message: str, today: date) -> date | None:
    """The one day the patient wants to visit, or None when the message does not clearly say so."""
    collapsed = _NEWLINE_RE.sub("\n", _HORIZ_SPACE_RE.sub(" ", unicodedata.normalize("NFC", message)))
    text = collapsed.lower()
    folded = _fold(text)
    matches = [m for m in _DATE_RE.finditer(folded) if _is_valid_date_match(m, collapsed, text, folded)]
    if not matches or _has_cancel(collapsed, text, folded):
        return None

    is_change = bool(_CHANGE_RE.search(text) or is_reschedule(collapsed))
    wanted: list[date] = []
    has_ambiguous_other_date = False

    for start, end, prev_delim, next_delim, clause_dates in _clauses_with_dates(folded, matches):
        if len(clause_dates) > 1:
            return None
        found = clause_dates[0]
        head = folded[start : found.start()]
        tail = folded[found.end() : end]
        asked = _QUESTION_END_RE.search(tail)
        if asked:
            tail = tail[: asked.start()]
        is_question = bool(asked) or next_delim in ("?", "？")

        if _DOUBT_FOLDED_RE.search(head) or _DOUBT_FOLDED_RE.search(tail) or _DOUBT_ACCENTED_RE.search(text[start:end]):
            if _ALT_OR_CORRECTION_RE.search(folded[start:end]) or prev_delim == "nhung":
                has_ambiguous_other_date = True
            continue

        if is_change:
            marker = _NEW_DATE_RE.search(head)
            tied = bool(
                marker and text[start + marker.start("marker") : start + marker.end("marker")] in _NEW_DATE_MARKERS
            )
        else:
            tied = bool(
                _BEFORE_DATE_RE.search(head)
                or (is_question and _HAS_SLOT_RE.search(head) and not _POSSESSIVE_RE.search(tail))
                or (_LEAD_IN_RE.search(head) and _AFTER_DATE_INTENT_RE.search(tail))
                or (
                    _LEAD_IN_RE.search(head)
                    and is_question
                    and _AFTER_DATE_QUESTION_RE.search(tail)
                    and not _POSSESSIVE_RE.search(tail)
                )
            )
        if tied:
            parsed = _to_date(found, today)
            if parsed is None:
                return None
            wanted.append(parsed)
        elif (
            (_LEAD_IN_RE.search(head) and not tail.strip())
            or _ALT_OR_CORRECTION_RE.search(folded[start:end])
            or prev_delim == "nhung"
        ):
            has_ambiguous_other_date = True

    if len(wanted) != 1 or has_ambiguous_other_date:
        return None
    return wanted[0]


def _to_date(found: re.Match[str], today: date) -> date | None:
    rel = found["rel"]
    if rel is not None:
        if rel == "today" or rel.endswith(" nay"):
            return today
        if rel in ("mai", "tomorrow"):
            return today + timedelta(days=1)
        return today + timedelta(days=2)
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
