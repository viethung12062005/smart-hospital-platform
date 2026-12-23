"""The visit day a patient wrote, read only when the message positively ties a date to the wanted visit.

The result overrides the model's search range, so every doubt returns None: a missed lock leaves the model's own range
in place, while a wrong lock searches a day the patient never asked for.
"""

import re
import unicodedata
from datetime import date, timedelta

from shp_ai.booking.cancel_guard import has_cancel_intent, is_reschedule
from shp_ai.booking.tools import SPECIALTY_LABELS_VI


def _lower(text: str) -> str:
    """Lower-case one character for one ("İ" lower-cases to two), so positions match the original text."""
    return "".join(c.lower()[0] for c in text)


def _fold(text: str) -> str:
    """Strip Vietnamese diacritics one character for one, so positions match the accented text."""
    return "".join(unicodedata.normalize("NFD", c)[0] for c in text).replace("đ", "d")


_HORIZ_SPACE_RE = re.compile(r"[^\S\n]+")
_NEWLINE_RE = re.compile(r"\n+")

_UNIT_SEP = r"(?: ?\n ?| )"

# Explicit calendar dates in a patient message: 25/12[/2026], 25-12-2026, 2026-12-25, "25 tháng 12 [năm 2026]".
# "3 tháng 1 tuần tuổi" is a baby's age, not 3 January.
# A dash needs a year ("8-10 giờ" is a time range) and "24/7" alone is not a date.
# All patterns below run after collapsing whitespace runs to a single space, keeping every match linear.
_DATE_RE = re.compile(
    r"(?<![\d/-])(?:(?P<iso>\d{4}-\d{2}-\d{2})"
    r"|(?!24/7(?![/\d]))(?P<dmy>\d{1,2}/\d{1,2}(?:/\d{4})?|\d{1,2}-\d{1,2}-\d{4})"
    r"|(?P<d>\d{1,2}) thang (?P<m>\d{1,2})(?: nam (?P<y>\d{4}))?"
    rf"(?!{_UNIT_SEP}(?:tuan(?!{_UNIT_SEP}nay(?!\w))|ngay|tuoi)(?!\w)))(?![\d/-])"
    r"|(?<!\w)(?P<rel>(?:hom|sang|chieu|toi|trua) nay|hom qua|yesterday|day after tomorrow|tomorrow|today"
    r"|(?<=ngay )(?:kia|mot)|mai)(?!\w)"
)
_PERSON_BEFORE_MAI_RE = re.compile(
    r"(?<!\w)(?:(?:bac si|bs\.?|dr\.?|ts\.?|pgs\.?|gs\.?|anh|chi|chu|co|ong|ba)(?: [a-z]+){0,3}"
    r"|be|em|chau|con|me|bo|vo|chong|cho|voi|cua|giup|gium|dum|ho) $"
)
_ALLOWED_NAY_HEADS = frozenset({"hôm", "hom", "sáng", "sang", "chiều", "chieu", "tối", "toi", "trưa", "trua"})
# "3 tháng 1 tuần nay" is a duration ("for a week now"), whereas "tuần này" means "this week".
# Unaccented "tuan nay" is ambiguous, so require the grave accent on "này" to avoid locking a wrong date.
_TUAN_NAY_AFTER_RE = re.compile(rf"{_UNIT_SEP}tuan{_UNIT_SEP}nay(?!\w)")
_TUAN_THIS_WEEK_AFTER_RE = re.compile(rf"{_UNIT_SEP}(?:tuần|tuan){_UNIT_SEP}này(?!\w)")
# A title or "cho" and the capitalised name after it are masked: "bác sĩ Tú" is not "từ", "chị Mai" is not tomorrow.
_MASK = "¤"
_NAME_TITLE_RE = re.compile(r"(?<!\w)(?:bác s[ĩỹ]|bac si|bs\.?|dr\.?|anh|chị|chi|chú|cô|ông|bà|bé|cho)(?= )")
_NAME_WORD_RE = re.compile(r" (\w+)")
_MAX_NAME_WORDS = 4
_NOT_NAME_WORDS = frozenset(
    "ngay thu hom sang toi em con chau me bac anh chi hoi dat kham lich muon khoa cancel".split()
)
_CLAUSE_BREAK_RE = re.compile(r"[,.;!?\n？]|(?<!\w)nhung(?!\w)")
# A bare day before a comma: "25, 26/12" names two days, but "thứ 6, 25/12" and "8h 30, 25/12" name one.
_BARE_DAY_BEFORE_RE = re.compile(r"(?<![\w/:.-])(?<!thang )(?<!thu )(?<!gio )\d{1,2} ?$")
_HOUR_MIN_BEFORE_RE = re.compile(r"(?<!\w)\d{1,2} ?(?:h|gio) \d{1,2} ?$")
# A comma that starts a new item, optionally followed by "ngày": "ngày 23, ngày 24/12" lists two days.
_LIST_COMMA_RE = re.compile(r",(?: ?ngay)? ?$")
_QUESTION_END_RE = re.compile(r"(?:^| )(?:duoc )?(?:khong|ko|hong|chua)(?: a)? ?$")

# A weekday word. "thứ 2" to "thứ 7" and "Chủ nhật" are the same day as "CN".
_WEEKDAY = r"(?:thu (?:hai|ba|tu|nam|sau|bay|[2-7])|chu nhat|cn)"
_WEEKDAY_BEFORE_RE = re.compile(rf"(?<!\w)(?P<wd>{_WEEKDAY})(?: ngay)? ?$")
_WEEKDAY_AFTER_RE = re.compile(rf" ?,? ?(?P<wd>{_WEEKDAY})(?!\w)")
_WEEKDAY_INDEX = {
    "hai": 0, "ba": 1, "tu": 2, "nam": 3, "sau": 4, "bay": 5, "nhat": 6, "cn": 6,
    "2": 0, "3": 1, "4": 2, "5": 3, "6": 4, "7": 5,
}  # fmt: skip

# Booking, visit and slot words that govern the date after them ("đặt lịch khám ... ngày D").
_TRIGGER = (
    r"(?:(?<!co )dat (?:lich|kham|hen|cho)|(?:muon|can|dinh|xin|dang ky) (?:di )?(?:tai )?(?:kham|dat)"
    r"|tim (?:lich|gio|khung gio|slot)|khung gio|gio trong|lich trong"
    r"|con (?:lich|khung gio|gio|cho|slot)|book|(?:is there|any|free|available)(?: an?)? slots?)"
)
_SPECIALTY_WORDS = {w for label in SPECIALTY_LABELS_VI.values() for w in _fold(label.lower()).split()}
_FILLER_WORDS = (
    "kham benh lich hen tai gio khung slot cho trong khoa chuyen bac si vao buoi sang chieu toi hom ngay "
    "duoc giup minh em be con voi a an the for on visit appointment me my"
)
_FILLER_PHRASES = [
    _WEEKDAY,
    r"tuan nay",
    r"cho (?:cha|bo|vo|chong|anh|chi|ong|ba)",
    r"(?:noi|ngoai) tru",
    r"(?:luc )?\d{1,2} ?(?:h|gio)(?:\d{2})?",
    r"(?:be|con|chau) \d{1,2} thang(?: \d{1,2} (?:tuan|ngay))?(?: tuoi)?",
    f"{_MASK}+",
]
_FILLER = "|".join(
    [
        *sorted(set(_FILLER_WORDS.split()) | _SPECIALTY_WORDS | {re.escape(code) for code in SPECIALTY_LABELS_VI}),
        *_FILLER_PHRASES,
    ]
)
_BEFORE_DATE_RE = re.compile(rf"(?<!\w){_TRIGGER}(?: (?:{_FILLER})){{0,20}} ?$")
_TRIGGER_RE = re.compile(rf"(?<!\w){_TRIGGER}(?!\w)")
# "Có lịch ... ngày D" only asks for a visit when it is a question.
_HAS_SLOT_RE = re.compile(rf"(?<!\w)co (?:lich|khung gio|slot|cho)(?: (?:{_FILLER})){{0,20}} ?$")
# The other word order: "ngày D có lịch ... không?", "ngày D tôi muốn khám".
_LEAD_IN_TOKEN = rf"(?:cho(?: toi)? hoi|sang|chieu|toi|buoi|hom|vao|ngay|{_WEEKDAY}|on|{_MASK}+)"
_LEAD_IN_RE = re.compile(rf"^ ?(?:{_LEAD_IN_TOKEN}(?: {_LEAD_IN_TOKEN}){{0,10}} ?)?$")
_AFTER_DATE_QUESTION_RE = re.compile(
    rf"^ ?(?:{_MASK}+ ){{0,6}}(?:(?:thi )?(?:co|con) (?:lich|khung gio|gio|cho|slot))(?!\w)"
)
_AFTER_DATE_INTENT_RE = re.compile(r"^ ?(?:(?:toi|minh|em|chau) (?:muon|can|dinh) (?:dat|di kham|tai kham|kham))(?!\w)")
_POSSESSIVE_RE = re.compile(r"(?<!\w)(?:cua (?:toi|minh|em|chau|anh|chi|ong|ba|me|bo)|my)(?!\w)")
_ALT_OR_CORRECTION_RE = re.compile(
    r"(?<!\w)(?:hoac|hay|or|nham|cung duoc|thi sao|khong thi|neu khong|khong duoc thi)(?!\w)"
)
# A child's birth date is written right after "con", "bé" or "cháu" ("cho con 12/03/2020"), and "và" joins two days.
_BIRTH_BEFORE_RE = re.compile(r"(?<!\w)(?:con|be|chau) $")
_JOINED_DAYS_RE = re.compile(r"(?<!\w)(?:va|and)(?!\w)")

# Negation, bounds, alternatives, the past and births: any of these in the date's clause leaves the range alone.
_DOUBT_FOLDED_RE = re.compile(
    r"(?<!\w)(?:khong|ko|dung|chang|chua|cha|not|no|never|don't|dont|can't"
    r"|(?<!thu )sau|truoc|hoac|or|tro (?:di|ve|len|lai)|do di|after|before|from|until|except"
    r"|ket qua|da (?:kham|dat|di)|roi"
    r"|sinh|born|birth\w*|dob)(?!\w)"
)
# Matched before folding. A literal "toi ngay" is unaccented and may mean "until", except after "cho", "con" or "giup".
_DOUBT_ACCENTED_RE = re.compile(
    r"(?<!\w)(?:từ|đến|tới|trừ|ngoài|hay|đã|rồi|vừa|từng|(?<!cho )(?<!con )(?<!giup )(?<!giúp )"
    r"(?<!bo )(?<!me )(?<!vo )(?<!chong )toi(?= ngay))(?!\w)"
)
# Negation alone, for a clause that asks for a visit: "không phải ngày D" must not be booked.
_NEGATION_RE = re.compile(r"(?<!\w)(?:khong|ko|chua|chang|not|never|don't|dont|can't|cant)(?!\w)")

# Accented words that fold to a doubt word but mean something else ("father", "correct", "use").
_NOT_DOUBT_WORDS = frozenset({"cha", "đúng", "dùng"})
# Unaccented bounds just before the date (accented ones are in _DOUBT_ACCENTED_RE), or opening the text after it.
_BOUND_BEFORE_RE = re.compile(r"(?<!\w)(?:(?<!thu )tu|den|(?<!noi )(?<!ngoai )tru|(?<!khoa )ngoai)(?= (?:ngay )?$|$)")
_BOUND_AFTER_RE = re.compile(r"^ ?den(?!\w)")
# Two days joined by one of these are a range, a held or past visit, or a birth: not a choice to ask about.
_NOT_A_CHOICE_RE = re.compile(
    r"(?<!\w)(?:from|until|before|after|truoc|(?<!thu )sau|tro (?:di|ve|len|lai)|do di|ket qua|roi"
    r"|sinh|born|birth\w*|dob|(?<!thu )tu|den|da (?:kham|dat|di))(?!\w)"
)
_NOT_A_CHOICE_ACCENTED_RE = re.compile(r"(?<!\w)(?:từ|đến|tới|đã|rồi|vừa|từng)(?!\w)")

# Cancelling names the existing visit: "đã đặt", "sắp tới", "vừa đặt" and "rồi" describe that visit, not a bound.
_NAMED_DOUBT_FOLDED_RE = re.compile(
    r"(?<!\w)(?:khong|ko|dung|chang|chua|cha|not|no|never|don't|dont|can't"
    r"|(?<!thu )sau|truoc|hoac|or|hay|tro (?:di|ve|len|lai)|do di|after|before|from|until|except"
    r"|ket qua|sinh|born|birth\w*|dob)(?!\w)"
)
_NAMED_DOUBT_ACCENTED_RE = re.compile(r"(?<!\w)(?:từ|đến|trừ|ngoài|(?<!sắp )tới)(?!\w)")

_CANCEL_EXACT_RE = re.compile(r"(?<!\w)(?:hủy|huỷ|cancel)(?!\w)")
_HUY_WORD_RE = re.compile(r"(?<!\w)huy(?!\w)")
_TITLE_BEFORE_HUY_RE = re.compile(r"(?<!\w)(?:bac si|bs\.?|dr\.?|ts\.?|pgs\.?|gs\.?|anh|chi|chu|co|ong|ba|be) $")
_CANCEL_AFTER_HUY_RE = re.compile(
    r"^ (?:lich|hen|cuoc|kham|giup|gium|dum|ho|cho|ca|bo|di|nhe|nha|voi|a|ban|oi|cai|so|muc|dong|ma|no"
    r"|vua|moi|sap|hien|da|dang|cua)(?!\w)"
)
_CANCEL_ADVERB_AFTER_HUY_RE = re.compile(r"^ (?:ngay|luon|thoi|het|tat ca)(?!\w)")
_CANCEL_LINK_BEFORE_HUY_RE = re.compile(r"(?<!\w)(?:thi|va|roi) $")
_CANCEL_BEFORE_HUY_RE = re.compile(
    r"(?<!\w)(?:toi|minh|em|chau|muon|can|xin|nho|vui long|lam on|giup|gium|dum|ho|thoi) $"
)
_CLAUSE_BEFORE_RE = re.compile(r"(?:^|[,.;!?\n？:()–—-]|(?<!\w)nhung) ?$")
_CLAUSE_AFTER_RE = re.compile(r"^ ?(?:$|[,.;!?\n？:()–—-]|nhung(?!\w))")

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
            or (
                _CANCEL_ADVERB_AFTER_HUY_RE.search(after)
                and (_CLAUSE_BEFORE_RE.search(before) or _CANCEL_LINK_BEFORE_HUY_RE.search(before))
            )
        ):
            return True
    return False


def _is_valid_date_match(found: re.Match[str], collapsed: str, text: str, folded: str) -> bool:
    """Exclude false-positive date hits (e.g. 'tuần nay' duration, a person named Mai, 'mãi', 'này', 'một')."""
    rel = found["rel"]
    if rel is None:
        if found["d"] is not None and _TUAN_NAY_AFTER_RE.match(folded, found.end()):
            return bool(_TUAN_THIS_WEEK_AFTER_RE.match(text, found.end()))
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


def _normalize(message: str) -> tuple[str, str, str]:
    """The message with collapsed spaces, its lower-cased text and the folded text, all aligned by position."""
    collapsed = _NEWLINE_RE.sub("\n", _HORIZ_SPACE_RE.sub(" ", unicodedata.normalize("NFC", message)))
    text = _mask_names(collapsed, _lower(collapsed))
    return collapsed, text, _fold(text)


def _mask_names(collapsed: str, text: str) -> str:
    """Replace each title and the name after it with mask characters, keeping spaces and length."""
    out: list[str] = []
    pos = 0
    for title in _NAME_TITLE_RE.finditer(text):
        if title.start() < pos:
            continue
        end = title.end()
        for _ in range(_MAX_NAME_WORDS):
            word = _NAME_WORD_RE.match(text, end)
            if word is None or _fold(word[1]) in _NOT_NAME_WORDS or _CANCEL_EXACT_RE.fullmatch(word[1]):
                break
            raw = collapsed[word.start(1) : word.end(1)]
            if not (raw[0].isupper() and raw[1:].islower()) and word[1] not in {"tú", "tư"}:
                break
            end = word.end()
        if end > title.end():
            out.append(text[pos : title.start()])
            out.append(re.sub(r"[^ ]", _MASK, text[title.start() : end]))
            pos = end
    return "".join(out) + text[pos:]


def mentions_cancel(message: str) -> bool:
    """True when the message mentions cancelling, even next to a booking request; a person named Huy does not count."""
    return _has_cancel(*_normalize(message))


def requested_date(message: str, today: date, *, answering: bool = False) -> date | None:
    """The one day the patient wants to visit, or None when the message does not clearly say so.

    `answering` is True when the previous assistant turn asked which day the patient wants.
    """
    if weekday_clash(message, today) is not None:
        return None  # the named weekday and the date disagree: the patient is asked, never guessed
    return _resolve(message, today, answering)[0]


def conflicting_dates(message: str, today: date, *, answering: bool = False) -> tuple[date, ...]:
    """The different days a booking message names without saying which is wanted, or an empty tuple."""
    return _resolve(message, today, answering)[1]


def unusable_date(message: str, today: date, *, answering: bool = False) -> str | None:
    """The date as typed when the patient asks for a visit on a day that cannot be booked, else None.

    Such a day is impossible (31/02), in the past, or beyond the horizon. It is answered, never replaced by another day.
    """
    return _resolve(message, today, answering)[2]


def carried_date(message: str, previous_message: str, today: date) -> date | None:
    """The day the patient asked for in the previous message, when this message names no date and no cancel.

    A follow-up such as "Tim mạch" keeps the day already asked for; any date or cancel in this message decides alone.
    """
    collapsed, text, folded = _normalize(message)
    if _has_cancel(collapsed, text, folded) or any(_DATE_RE.finditer(folded)):
        return None
    return requested_date(previous_message, today)


def weekday_clash(message: str, today: date) -> date | None:
    """The first date whose weekday is named next to it but is another day, or None.

    "thứ Hai ngày 25/12/2026" clashes, since 25/12/2026 is a Friday. A weekday with no date is left to the model.
    """
    collapsed, text, folded = _normalize(message)
    for m in _DATE_RE.finditer(folded):
        if not _is_valid_date_match(m, collapsed, text, folded):
            continue
        day = _to_date(m, today)
        if day is not None and _weekday_clash(folded, m, day):
            return day
    return None


def named_day(message: str, today: date) -> date | None:
    """The one day a message names, cancel requests included, or None when it names none, several, or a negated one."""
    collapsed, text, folded = _normalize(message)
    days: set[date] = set()
    framing: set[date] = set()  # "hôm nay" in a cancel message frames the request; it names a day only alone
    for m in _DATE_RE.finditer(folded):
        if not _is_valid_date_match(m, collapsed, text, folded):
            continue
        if _named_doubt(folded, text, max(0, m.start() - 24), m.start(), m.end(), min(len(folded), m.end() + 24)):
            return None
        if _comma_list_before(folded, m.start()):
            return None
        day = _to_date(m, today)
        if day is None or _weekday_clash(folded, m, day):
            return None
        (framing if m["rel"] == "hom nay" else days).add(day)
    named = days or framing
    return named.pop() if len(named) == 1 else None


def _named_doubt(folded: str, text: str, start: int, found_start: int, found_end: int, end: int) -> bool:
    """True when the text around a cancelled date bounds, negates or lists it."""
    head, tail = folded[start:found_start], folded[found_end:end]
    if _BOUND_BEFORE_RE.search(head) or _BOUND_AFTER_RE.search(tail):
        return True
    if _NAMED_DOUBT_ACCENTED_RE.search(text[start:end]):
        return True
    return any(
        text[offset + m.start() : offset + m.end()] not in _NOT_DOUBT_WORDS
        for part, offset in ((head, start), (tail, found_end))
        for m in _NAMED_DOUBT_FOLDED_RE.finditer(part)
    )


def _comma_list_before(folded: str, pos: int) -> bool:
    """True when a day item sits right before a comma that precedes `pos`: "ngày 23, ngày 24/12" names two days."""
    comma = _LIST_COMMA_RE.search(folded[:pos])
    if comma is None:
        return False
    before = folded[max(0, comma.start() - 16) : comma.start()]
    return bool(_BARE_DAY_BEFORE_RE.search(before) and not _HOUR_MIN_BEFORE_RE.search(before))


def _weekday_clash(folded: str, m: re.Match[str], day: date) -> bool:
    """True when a weekday word right before or after the date names another day of the week."""
    before = _WEEKDAY_BEFORE_RE.search(folded[max(0, m.start() - 16) : m.start()])
    after = _WEEKDAY_AFTER_RE.match(folded, m.end())
    return any(_WEEKDAY_INDEX[w.group("wd").split()[-1]] != day.weekday() for w in (before, after) if w)


def _has_doubt(folded: str, text: str, start: int, found_start: int, found_end: int, end: int) -> bool:
    """True when the clause text around the date negates, bounds or questions it."""
    head, tail = folded[start:found_start], folded[found_end:end]
    if _BOUND_BEFORE_RE.search(head) or _BOUND_AFTER_RE.search(tail):
        return True
    if _DOUBT_ACCENTED_RE.search(text[start:end]):
        return True
    return any(
        text[offset + m.start() : offset + m.end()] not in _NOT_DOUBT_WORDS
        for part, offset in ((head, start), (tail, found_end))
        for m in _DOUBT_FOLDED_RE.finditer(part)
    )


def _follows_request(head: str, tail: str, is_question: bool) -> bool:
    """True when booking words, or a question about free slots, lead up to the date."""
    return bool(
        _BEFORE_DATE_RE.search(head) or (is_question and _HAS_SLOT_RE.search(head) and not _POSSESSIVE_RE.search(tail))
    )


def _asks_visit(folded: str, text: str, start: int, end: int, answering: bool) -> bool:
    """True when a clause asks for a visit: booking words in it, or an answer to the question about the day."""
    clause = folded[start:end]
    if (
        _NEGATION_RE.search(clause)
        or _NOT_A_CHOICE_RE.search(clause)
        or _NOT_A_CHOICE_ACCENTED_RE.search(text[start:end])
    ):
        return False
    return answering or bool(_TRIGGER_RE.search(clause))


def _without_birth_dates(
    folded: str, start: int, end: int, dates: list[re.Match[str]], today: date
) -> list[re.Match[str]]:
    """Set aside an unusable date written as a child's birth date beside a usable day of the same clause.

    "Đặt lịch khám tim mạch 25/12/2026 cho con 12/03/2020" asks for 25/12 only. The birth date is not a day to book
    and is not refused. It is set aside only when the clause joins no other day with "và", "hoặc" or "hay".
    """
    if len(dates) < 2 or not any(_to_date(m, today) is not None for m in dates):
        return dates
    if _JOINED_DAYS_RE.search(folded[start:end]) or _ALT_OR_CORRECTION_RE.search(folded[start:end]):
        return dates
    return [
        m
        for m in dates
        if not (
            m["rel"] is None
            and _to_date(m, today) is None
            and _BIRTH_BEFORE_RE.search(folded[max(start, m.start() - 12) : m.start()])
        )
    ]


def _new_date_marked(text: str, folded: str, start: int, pos: int) -> bool:
    """True when a change marker ("sang", "qua", "thành", "to") directly precedes `pos`."""
    marker = _NEW_DATE_RE.search(folded[start:pos])
    return bool(marker and text[start + marker.start("marker") : start + marker.end("marker")] in _NEW_DATE_MARKERS)


def _typed(collapsed: str, found: re.Match[str]) -> str:
    return collapsed[found.start() : found.end()]


def _resolve(message: str, today: date, answering: bool = False) -> tuple[date | None, tuple[date, ...], str | None]:
    """Return `(wanted day, (), None)`, `(None, conflicting days, None)`, `(None, (), typed)` for an unusable day
    the patient asked for, or `(None, (), None)` when nothing is clearly asked.

    `answering` is True when the previous assistant turn asked for the day: a bare date then answers it.
    """
    nothing: tuple[None, tuple[date, ...], str | None] = (None, (), None)
    collapsed, text, folded = _normalize(message)
    matches = [m for m in _DATE_RE.finditer(folded) if _is_valid_date_match(m, collapsed, text, folded)]
    if not matches or _has_cancel(collapsed, text, folded):
        return nothing

    is_change = bool(_CHANGE_RE.search(text) or is_reschedule(collapsed))
    wanted: list[date] = []
    bare: list[tuple[int, date]] = []  # a clause holding only a date, with the number of wanted days before it
    unclear: list[date] = []
    # A bare date that cannot be booked, with the delimiter before it. It is refused only when nothing else is asked.
    bare_refusals: list[tuple[str, str]] = []

    for start, end, prev_delim, next_delim, clause_dates in _clauses_with_dates(folded, matches):
        clause_dates = _without_birth_dates(folded, start, end, clause_dates, today)
        if not clause_dates:
            continue
        found_start, found_end = clause_dates[0].start(), clause_dates[-1].end()
        parsed = _to_date(clause_dates[0], today)
        asked = _QUESTION_END_RE.search(folded[found_end:end])
        tail_end = found_end + asked.start() if asked else end
        is_question = bool(asked) or next_delim in ("?", "？")

        if len(clause_dates) > 1:
            # An explicit date that cannot be booked, asked for: refused, never replaced by another day.
            # A relative day ("hôm qua") may only frame the request, so it is left to the rules below.
            explicit_bad = [m for m in clause_dates if m["rel"] is None and _to_date(m, today) is None]
            if explicit_bad:
                if is_change:
                    target = next((m for m in explicit_bad if _new_date_marked(text, folded, start, m.start())), None)
                    return (None, (), _typed(collapsed, target)) if target is not None else nothing
                if _asks_visit(folded, text, start, end, answering):
                    return None, (), _typed(collapsed, explicit_bad[0])
                return nothing
            days = [day for m in clause_dates if (day := _to_date(m, today)) is not None]
            if not days:
                return nothing
            last = clause_dates[-1]
            seg_start = clause_dates[-2].end()
            others = [m for m in clause_dates if _to_date(m, today) not in (None, days[-1])]
            if others or len(days) < len(clause_dates):
                if is_change:
                    return nothing
                # "Hôm nay tôi muốn đặt lịch ngày D": today or a past day only frames the request for the last date.
                framed = all(_to_date(m, today) == today for m in others) and not _follows_request(
                    folded[start:found_start], "", is_question
                )
                if (
                    framed
                    and _to_date(last, today) is not None
                    and _follows_request(folded[seg_start : last.start()], folded[found_end:tail_end], is_question)
                    and not _has_doubt(folded, text, seg_start, last.start(), found_end, tail_end)
                ):
                    wanted.append(days[-1])
                    continue
                if _NOT_A_CHOICE_RE.search(folded[start:end]) or _NOT_A_CHOICE_ACCENTED_RE.search(text[start:end]):
                    return nothing
                if len(set(days)) < 2:
                    return nothing
                unclear.extend(days)
                continue
            # The same day written twice ("ngày mai 23/12") is one date.
            parsed = days[-1]

        head = folded[start:found_start]
        tail = folded[found_end:tail_end]
        if _has_doubt(folded, text, start, found_start, found_end, tail_end) or _DOUBT_ACCENTED_RE.search(
            text[start:end]
        ):
            if _ALT_OR_CORRECTION_RE.search(folded[start:end]) or prev_delim == "nhung":
                if parsed is None:
                    return nothing
                unclear.append(parsed)
            continue

        lead_in = bool(_LEAD_IN_RE.search(head))
        if is_change:
            marker = _NEW_DATE_RE.search(head)
            tied = bool(
                marker and text[start + marker.start("marker") : start + marker.end("marker")] in _NEW_DATE_MARKERS
            )
        else:
            tied = _follows_request(head, tail, is_question) or bool(
                lead_in
                and (
                    _AFTER_DATE_INTENT_RE.search(tail)
                    or (is_question and _AFTER_DATE_QUESTION_RE.search(tail) and not _POSSESSIVE_RE.search(tail))
                )
            )
        is_bare = lead_in and not tail.strip()
        if not tied and not is_bare and not _ALT_OR_CORRECTION_RE.search(folded[start:end]) and prev_delim != "nhung":
            continue
        if parsed is None:
            if tied:  # the patient asked for this day, and it cannot be booked
                return None, (), _typed(collapsed, clause_dates[0])
            bare_refusals.append((prev_delim, _typed(collapsed, clause_dates[0])))
            continue
        before_comma = folded[max(0, start - 16) : start - 1] if prev_delim == "," else ""
        if (
            not (is_change and tied)
            and lead_in
            and prev_delim == ","
            and _BARE_DAY_BEFORE_RE.search(before_comma)
            and not _HOUR_MIN_BEFORE_RE.search(before_comma)
        ):
            return nothing
        if tied:
            wanted.append(parsed)
        elif is_bare and prev_delim != "nhung":
            bare.append((len(wanted), parsed))
        else:
            unclear.append(parsed)

    doubtful = _has_doubt(folded, text, 0, len(folded), len(folded), len(folded))
    if bare_refusals and any(delim == "," for delim, _ in bare_refusals) and (wanted or unclear or bare):
        return nothing  # a refused date in a list next to other days: the patient's choice is not clear
    if (
        bare_refusals
        and not wanted
        and not unclear
        and not is_change
        and not doubtful
        and (answering or _TRIGGER_RE.search(folded))
    ):
        # "Đặt lịch khám, ngày D" with D impossible: the date stands alone beside a booking clause.
        return None, (), bare_refusals[0][1]

    days_wanted = set(wanted)
    if not wanted and not unclear and not is_change and len({day for _, day in bare}) == 1:
        # "Đặt lịch khám, ngày D": the date stands alone beside a booking clause. A lone "hôm nay" may only frame it.
        day = bare[0][1]
        if day != today and (answering or _TRIGGER_RE.search(folded)) and not doubtful:
            return day, (), None
    # "Hôm nay, tôi muốn đặt lịch ngày D" and "ngày mai, 23/12" name no other day.
    unclear.extend(
        day for before, day in bare if day not in days_wanted and not (day == today and before == 0 and days_wanted)
    )
    if len(days_wanted) == 1 and not unclear:
        return wanted[0], (), None
    named = tuple(sorted(days_wanted.union(unclear)))
    if len(named) > 1 and not is_change and (days_wanted or _TRIGGER_RE.search(folded)):
        return None, named, None
    return nothing


def _year_less_date(day_no: int, month: int, today: date) -> date | None:
    """The next day with this day and month, in this year or the next, on or after today.

    None when the day does not exist in either year, or when it lies in next year more than the horizon ahead.
    """
    for year in (today.year, today.year + 1):
        try:
            day = date(year, month, day_no)
        except ValueError:
            continue
        if day >= today:
            if year > today.year and day - today > _NEXT_YEAR_HORIZON:
                return None
            return day
    return None


def _to_date(found: re.Match[str], today: date) -> date | None:
    rel = found["rel"]
    if rel is not None:
        if rel == "today" or rel.endswith(" nay"):
            return today
        if rel in ("hom qua", "yesterday"):
            return None  # a past day: unusable, never a wanted day
        if rel in ("mai", "tomorrow"):
            return today + timedelta(days=1)
        return today + timedelta(days=2)
    try:
        if found["iso"]:
            day = date.fromisoformat(found["iso"])
        else:
            parts = re.split("[/-]", found["dmy"]) if found["dmy"] else [found["d"], found["m"], found["y"]]
            if len(parts) > 2 and parts[2]:
                day = date(int(parts[2]), int(parts[1]), int(parts[0]))
            else:
                year_less = _year_less_date(int(parts[0]), int(parts[1]), today)
                if year_less is None:
                    return None
                day = year_less
    except ValueError:
        return None
    return day if today <= day <= today + _MAX_AHEAD else None
