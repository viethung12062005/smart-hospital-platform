"""Fail-closed cancel target identification for the booking chatbot (AC-14.1, AC-14.2).

A cancel confirmation card may be created ONLY when the target upcoming appointment is positively identified:
  (a) the whole message is a plain cancel request using only allowlisted words (no date/time/doctor/specialty details)
      and the patient has exactly one upcoming booking;
  (b) the whole message is a plain "the one just booked" cancel request and a booking was confirmed in THIS
      conversation (using the stored appointment id);
  (c) the patient picked a number or id from a server-generated numbered list, or the whole message is a plain cancel
      request plus one of the patient's own upcoming appointment ids.

Accented input must match the allowlist with its diacritics ("Minh" is a name, "mình" is a pronoun). Unaccented input
never matches a word that may be a person's name.

A message may hold only one cancel verb. "Can you ...?" and "... được không?" are requests only when what they wrap is
itself a plain cancel request.

Questions, negations, and reschedules NEVER produce a cancel card. Any other cancel request fails closed so the
caller replies with a deterministic numbered list and asks which appointment to cancel.
"""

import re
import unicodedata
from collections.abc import Sequence
from typing import Any

_UUID_RE = re.compile(r"[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}", re.IGNORECASE)
_TOKEN_ID_RE = re.compile(r"[a-z0-9][a-z0-9_-]*", re.IGNORECASE)
_SPACE_RE = re.compile(r"\s+")

# Accented Vietnamese words that denote times, dates, weekdays, doctors, specialties, or codes.
# Checked on NFC lowercase text before stripping diacritics so e.g. "tối" (evening) can never collide with "tôi" (I).
_FORBIDDEN_ACCENTED_RE = re.compile(
    r"(?<!\w)(?:tối|sáng|trưa|chiều|ngày|tháng|năm|tuần|thứ|hôm|mai|kia|mốt|bác|sĩ|sỹ|khoa|mã)(?!\w)",
    re.IGNORECASE,
)

# Diacritic-aware Vietnamese negation markers ("đừng" is kept distinct from "đúng").
_VN_NEGATION_ACCENTED_RE = re.compile(r"(?<!\w)(?:không|đừng|chưa|thôi|khỏi)(?!\w)", re.IGNORECASE)

# ASCII-normalized negation markers (Vietnamese without diacritics + English).
# Note: "no" followed by a number ("no 1", "no. 1") means "number 1", not negation.
_NEGATION_NORM_RE = re.compile(
    r"\b(?:"
    r"khong|ko|k\s+(?:huy|can|muon)|chua|thoi|khoi"
    r"|dung\s+(?:huy|xoa|bo|lam|cancel)"
    r"|giu\s+(?:lai|nguyen)|de\s+lai|bo\s+qua|nham"
    r"|don'?t|do\s+not|didn'?t|did\s+not|doesn'?t|does\s+not"
    r"|won'?t|will\s+not|wouldn'?t|would\s+not|can'?t|cannot"
    r"|never|not|nope|nah|stop|keep|retain|hold\s+on|changed\s+my\s+mind|mistake|accidentally"
    r")\b|\bno\b(?!\.?\s*\d)",
    re.IGNORECASE,
)

# ASCII-normalized question markers (Vietnamese + English). Any literal "?" / "？" is also a question.
# `co ... khong` is scanned linearly in `_has_co_khong_question` to avoid quadratic backtracking.
_CO_KHONG_TOKEN_RE = re.compile(r"[.!?\n]|\b(?:co|khong)\b")
_QUESTION_NORM_RE = re.compile(
    r"\b(?:"
    r"duoc\s+khong|phai\s+khong|khong\s+(?:nhi|vay|a|ha|ban)"
    r"|mat\s+phi|phi\s+huy|quy\s+dinh|chinh\s+sach"
    r"|bao\s+nhieu|bao\s+lau|nhu\s+the\s+nao|ra\s+sao|la\s+gi|khi\s+nao|luc\s+nao|tai\s+sao|vi\s+sao"
    r"|may\s+(?:gio|tieng)|cho\s+hoi|muon\s+hoi|xin\s+hoi|hoi\s+ve"
    r"|what|how|when|where|why|which|who|whether"
    r"|policy|policies|fee|fees|charge|charges|cost|refund|penalty|penalties|rule|rules|allowed|explain|tell\s+me"
    r")\b|^\s*(?:can|could|may|might|do|does|did|is|are|will|would|should)\b",
    re.IGNORECASE,
)

_RESCHEDULE_NORM_RE = re.compile(
    r"\b(?:"
    r"doi\s+(?:lich|hen|gio|ngay|sang)|chuyen\s+lich|thay\s+doi"
    r"|reschedule|postpone"
    r"|move\s+(?:my\s+|the\s+)?(?:appointment|booking)"
    r"|change\s+(?:my\s+|the\s+)?(?:appointment|booking|time|date)"
    r")\b",
    re.IGNORECASE,
)

# Cancel intent detection: accented "hủy"/"huỷ" or English "cancel", or unaccented "huy" when not a person's name.
_CANCEL_EXACT_RE = re.compile(r"(?<!\w)(?:hủy|huỷ|cancel)(?!\w)", re.IGNORECASE)
_TITLE_BEFORE_HUY_RE = re.compile(
    r"\b(?:bac\s+si|bs\.?|dr\.?|ts\.?|pgs\.?|gs\.?|anh|chi|chu|co|ong|ba)\s+huy\b",
    re.IGNORECASE,
)
_BOOKING_PHRASE_NORM_RE = re.compile(
    r"\b(?:dat\s+(?:lich|kham|hen)|muon\s+dat|tim\s+lich|book\s+(?:an?\s+)?appointment)\b",
    re.IGNORECASE,
)

# Card-claim detection (Vietnamese + English): catches replies claiming a confirmation card/proposal is shown
# or instructing the user to click Confirm, while ignoring negated statements ("chưa tạo thẻ...", "no card").
_NEGATED_CLAIM_PREFIX_RE = re.compile(
    r"(?:\b(?:chua|khong|no|not|never|without|haven'?t|hasn'?t|didn'?t|cannot|can'?t)\b(?:\s+\w+){0,3}\s*)$",
    re.IGNORECASE,
)
_CARD_CLAIM_PATTERNS = (
    # Vietnamese card / proposal claims (avoid matching "co the" / "cu the" / "nhu the")
    re.compile(
        r"(?:(?<!\bco )(?<!\bcu )(?<!\bnhu )\bthe\s+(?:xac\s+nhan|de\s+xuat|huy|dat)|\bde\s+xuat\s+(?:huy|dat))\b",
        re.IGNORECASE,
    ),
    re.compile(
        r"(?:(?<!\bco )(?<!\bcu )(?<!\bnhu )\bthe|\bde\s+xuat)"
        r"[^.\n]{0,80}\b(?:ben\s+duoi|xac\s+nhan|san\s+sang|hien\s+thi)\b",
        re.IGNORECASE,
    ),
    re.compile(r"\b(?:bam|nhan|chon|an|click)\s+(?:nut\s+)?xac\s+nhan\b", re.IGNORECASE),
    re.compile(r"\bxac\s+nhan[^.\n]{0,40}\bben\s+duoi\b", re.IGNORECASE),
    # English card / proposal claims
    re.compile(r"\b(?:confirmation|cancel(?:lation)?|booking|proposal|action)\s+card\b", re.IGNORECASE),
    re.compile(
        r"\b(?:card|proposal|pending\s+action)[^.\n]{0,80}\b(?:below|ready|prepared|created|shown|confirm)\b",
        re.IGNORECASE,
    ),
    re.compile(r"\b(?:click|press|tap|hit|select|use)\s+(?:the\s+)?confirm(?:\s+button)?\b", re.IGNORECASE),
    re.compile(r"\bconfirm[^.\n]{0,40}\bbelow\b", re.IGNORECASE),
)
# Bare "đã hủy" at the start of a sentence, after an optional bullet or interjection ("Dạ, đã hủy...").
_BARE_CANCELLED_RE = re.compile(
    r"(?<![^.!?\n])[\s\-–—*•,]*(?:(?:da|vang|ok|oke|a)\b[\s\-–—,]*)*\bda\s+huy\b", re.IGNORECASE
)
# What may follow such a "đã hủy" to make the whole sentence a policy, not a claim. Deliberately a closed list: any
# other wording stays blocked.
# claims_card drops the accented "thể" before normalising, hence the optional "the".
_CANCEL_POLICY_TAIL_RE = re.compile(
    r"(?: lich| hen)?(?: roi)?(?: truoc \d{1,3} ?(?:h|gio|tieng))? thi "
    r"(?:khong (?:the |duoc )?(?:khoi phuc|hoan tien)|khong mat phi|ban dat lich moi)(?: a| nhe| nha)? ?(?=[.!?]|$)"
)
_COMPLETION_CLAIM_PATTERNS = (
    # Claims that a cancellation was performed or prepared without a card.
    # Active first-person/assistant completion ("mình đã hủy", "đã tiến hành hủy"); bare "đã hủy" is not enough.
    re.compile(r"\bda\s+(?:chuan\s+bi|tien\s+hanh|thuc\s+hien)\s+huy\b", re.IGNORECASE),
    re.compile(r"\b(?:minh|toi|em|chung\s+toi|he\s+thong|tro\s+ly)\s+da\s+huy\b", re.IGNORECASE),
    _BARE_CANCELLED_RE,
    # Passive completion ("lịch ... đã được hủy", "đã bị hủy").
    re.compile(
        r"\b(?:lich|cuoc\s+hen)\b(?:[^.!?\n]|\b(?:bs|ts|ths|dr|gs|pgs)\.){0,60}?\bda\s+(?:duoc|bi)\s+huy\b",
        re.IGNORECASE,
    ),
    re.compile(r"\bhuy\s+(?:lich|hen)[^.!?\n]{0,80}\b(?:thanh\s+cong|xong|hoan\s+tat)\b", re.IGNORECASE),
    re.compile(
        r"\b(?:i(?:'ve|\s+have)?|we(?:'ve|\s+have)?|(?:has|have)\s+been|was|successfully)"
        r"\s+(?:successfully\s+)?cancel(?:l)?ed\b|\bcancel(?:l)?ed\s+successfully\b",
        re.IGNORECASE,
    ),
    re.compile(r"\b(?:prepared|created|completed|processed)\b[^.!?\n]{0,60}\bcancellation\b", re.IGNORECASE),
    re.compile(r"\bcancellation\s+(?:(?:has\s+been|is|was)\s+)?(?:prepared|ready|completed)\b", re.IGNORECASE),
)
_CONDITIONAL_RE = re.compile(r"\b(?:neu|if|when|unless|truoc\s+khi|before)\b", re.IGNORECASE)
_NON_CARD_THE_ACCENTED_RE = re.compile(r"(?<!\w)(?:thể|thế)(?!\w)", re.IGNORECASE)

_CANCEL_CORE_PHRASES: frozenset[tuple[str, ...]] = frozenset(
    {
        ("huy",),
        ("toi", "huy"),
        ("minh", "huy"),
        ("em", "huy"),
        ("cancel",),
    }
)

_PLAIN_CANCEL_PHRASES: frozenset[tuple[str, ...]] = _CANCEL_CORE_PHRASES | frozenset(
    {
        # Vietnamese appointment nouns & general non-identifying qualifiers
        ("lich",),
        ("lich", "kham"),
        ("lich", "kham", "benh"),
        ("lich", "hen"),
        ("cuoc", "hen"),
        ("sap", "toi"),
        ("hien", "tai"),
        ("da", "dat"),
        ("dang", "co"),
        # Vietnamese pronouns only in grammatical subject/possessive/benefactive phrases
        # (prevents bare "toi"/"minh" from matching "huy lich toi" [evening] or a person's name)
        ("toi", "muon"),
        ("toi", "can"),
        ("minh", "muon"),
        ("minh", "can"),
        ("em", "muon"),
        ("em", "can"),
        ("chau", "muon"),
        ("chau", "can"),
        ("muon",),
        ("can",),
        ("cua", "toi"),
        ("cua", "minh"),
        ("cua", "em"),
        ("cua", "chau"),
        ("giup", "toi"),
        ("giup", "minh"),
        ("giup", "em"),
        ("giup", "chau"),
        ("gium", "toi"),
        ("gium", "minh"),
        ("gium", "em"),
        ("dum", "toi"),
        ("dum", "minh"),
        ("dum", "em"),
        ("ho", "toi"),
        ("ho", "minh"),
        ("ho", "em"),
        ("cho", "toi"),
        ("cho", "minh"),
        ("cho", "em"),
        ("giup",),
        ("gium",),
        ("dum",),
        ("ho",),
        # Vietnamese polite fillers
        ("xin",),
        ("vui", "long"),
        ("lam", "on"),
        ("nho",),
        ("nho", "ban"),
        ("ban",),
        ("oi",),
        ("nhe",),
        ("nha",),
        ("di",),
        ("a",),
        ("voi",),
        # English plain cancel words & phrases
        ("i", "want", "to"),
        ("i", "would", "like", "to"),
        ("i'd", "like", "to"),
        ("i", "need", "to"),
        ("want", "to"),
        ("would", "like", "to"),
        ("need", "to"),
        ("help", "me"),
        ("please", "help", "me"),
        ("my", "appointment"),
        ("my", "booking"),
        ("my", "upcoming"),
        ("my", "scheduled"),
        ("my", "current"),
        ("my", "existing"),
        ("the",),
        ("an",),
        ("it",),
        ("appointment",),
        ("booking",),
        ("upcoming",),
        ("scheduled",),
        ("current",),
        ("existing",),
        ("please",),
        ("pls",),
        ("plz",),
        ("for", "me"),
        ("thanks",),
        ("thank", "you"),
    }
)

_JUST_BOOKED_CORE_PHRASES: frozenset[tuple[str, ...]] = frozenset(
    {
        # Vietnamese
        ("vua", "dat"),
        ("moi", "dat"),
        ("vua", "dat", "xong"),
        ("moi", "dat", "xong"),
        ("vua", "roi"),
        ("vua", "xong"),
        ("moi", "xong"),
        ("vua", "book"),
        ("moi", "book"),
        ("vua", "tao"),
        ("moi", "tao"),
        # English
        ("just", "booked"),
        ("i", "just", "booked"),
        ("that", "i", "just", "booked"),
        ("just", "made"),
        ("i", "just", "made"),
        ("that", "i", "just", "made"),
        ("just", "scheduled"),
        ("i", "just", "scheduled"),
        ("that", "i", "just", "scheduled"),
        ("just", "created"),
        ("i", "just", "created"),
        ("that", "i", "just", "created"),
    }
)

_JUST_BOOKED_PHRASES: frozenset[tuple[str, ...]] = (
    _PLAIN_CANCEL_PHRASES
    | _JUST_BOOKED_CORE_PHRASES
    | frozenset(
        {
            ("cai",),
            ("the", "one"),
            ("one",),
            ("that",),
            ("luc", "nay"),
        }
    )
)

_NUMBER_PLACEHOLDER = "<N>"
_LIST_PICK_PHRASES: frozenset[tuple[str, ...]] = _PLAIN_CANCEL_PHRASES | frozenset(
    {
        (_NUMBER_PLACEHOLDER,),
        ("so",),
        ("muc",),
        ("cai",),
        ("chon",),
        ("dong",),
        ("number",),
        ("no",),
        ("option",),
        ("choice",),
        ("item",),
        ("pick",),
        ("select",),
        ("choose",),
        ("row",),
        ("line",),
        ("entry",),
        ("toi", "chon"),
        ("minh", "chon"),
        ("em", "chon"),
        ("i", "pick"),
        ("i", "choose"),
        ("i", "select"),
    }
)

_INLINE_NO_NUM_RE = re.compile(r"^(?:no\.|#)(\d+)$", re.IGNORECASE)


def normalize_text(text: str) -> str:
    """Fold Unicode diacritics (including đ/Đ) and curly apostrophes to lowercase ASCII and collapse whitespace."""
    nfc = unicodedata.normalize("NFC", text)
    folded = nfc.replace("đ", "d").replace("Đ", "d").replace("\u2019", "'").replace("\u2018", "'")
    stripped = "".join(ch for ch in unicodedata.normalize("NFKD", folded) if unicodedata.category(ch) != "Mn")
    return _SPACE_RE.sub(" ", stripped.lower()).strip()


# Correct accented spellings of the Vietnamese allowlist words.
_VN_ACCENTED_WORDS: dict[str, str] = {
    word: normalize_text(word)
    for word in (
        "hủy huỷ lịch khám bệnh hẹn cuộc sắp tới hiện tại đã đặt đang có tôi mình cháu muốn cần của giúp giùm dùm hộ "
        "làm ơn lòng nhờ bạn ơi nhé đi ạ với vừa mới rồi tạo cái lúc nãy số mục chọn dòng"
    ).split()
}
# Words whose correct spelling has no diacritics (Vietnamese and English), valid inside an accented message.
_ASCII_WORDS = frozenset(
    "cho em xin vui nha xong book cancel i i'd want would like need to help me please pls plz my the it appointment "
    "booking upcoming scheduled current existing for thanks thank you just booked made created that one no number "
    "option choice item pick select choose row line entry".split()
)
# Unaccented words that may be a person's name (Minh, Châu, An, Hà, Hồ, Nhã, Di).
_NAME_LIKE_WORDS = frozenset({"minh", "chau", "an", "ha", "ho", "nha", "di"})
_PUNCTUATION_RE = re.compile(r"[.,!~;:\"“”‘’()\[\]{}…]+")
# Optional words that introduce a pasted id: "mã", "có mã số", "ma", "id", "with code".
_ID_INTRO = r"(?:(?<!\w)(?:(?:có\s+|co\s+)?(?:mã|ma)(?:\s+(?:số|so))?|(?:with\s+)?(?:id|code))\s*:?\s*)?#?"


_CANCEL_VERBS = frozenset({"huy", "cancel"})
_APPOINTMENT_NOUNS = frozenset({"lich", "hen", "appointment", "booking"})
# Polite request wrappers: "can you ...?" and "... (giúp mình) được không?".
_EN_REQUEST_RE = re.compile(r"^\s*(?:please\s+)?(?:can|could|would|will)\s+you\s+(?:please\s+)?", re.IGNORECASE)
_VN_REQUEST_SUFFIX_RE = re.compile(
    r"\s+(?:được|duoc)\s+(?:không|khong|ko)(?:\s+(?:ạ|a))?(?=[\s.?!？]*$)", re.IGNORECASE
)
_VN_ADDRESSED_RE = re.compile(r"^\s*(?:bạn|ban)(?!\w)|(?<!\w)(?:giúp|giùm|dùm|hộ|giup|gium|dum)(?!\w)", re.IGNORECASE)
_VN_CAN_YOU_RE = re.compile(r"^\s*(bạn|ban)\s+(?:có\s+thể|co\s+the)(?!\w)", re.IGNORECASE)


def _lower(message: str) -> str:
    return unicodedata.normalize("NFKC", message).replace("\u2019", "'").replace("\u2018", "'").lower()


def _is_accented(low: str) -> bool:
    return "đ" in low or any(unicodedata.category(ch) == "Mn" for ch in unicodedata.normalize("NFD", low))


def _allowlist_keys(words: Sequence[str], *, accented: bool) -> list[str] | None:
    """Map words to allowlist (unaccented) keys, or None when any word could be a name or is wrongly accented."""
    keys: list[str] = []
    for index, word in enumerate(words):
        if word == "an":  # English article only directly after "cancel"; otherwise it is the name An.
            if index == 0 or words[index - 1] != "cancel":
                return None
            keys.append(word)
        elif word == _NUMBER_PLACEHOLDER:
            keys.append(word)
        elif not accented:
            if word in _NAME_LIKE_WORDS:
                return None
            keys.append(word)
        elif word in _VN_ACCENTED_WORDS:
            keys.append(_VN_ACCENTED_WORDS[word])
        elif word in _ASCII_WORDS:
            keys.append(word)
        else:
            return None
        # An unaccented "huy" after the appointment noun may be the name Huy.
        if word == "huy" and not _APPOINTMENT_NOUNS.isdisjoint(keys[:-1]):
            return None
    if sum(key in _CANCEL_VERBS for key in keys) > 1:
        return None
    return keys


def _split_words(low: str) -> list[str]:
    return [word.strip("'") for word in _PUNCTUATION_RE.sub(" ", low).split() if word.strip("'")]


def _without_id(message: str, appointment_id: str) -> str:
    """Remove one occurrence of `appointment_id` (and the words introducing it) from the message."""
    pattern = _ID_INTRO + r"(?<![\w-])" + re.escape(appointment_id) + r"(?![\w-])"
    return re.sub(pattern, " ", unicodedata.normalize("NFC", message), count=1, flags=re.IGNORECASE)


def _has_co_khong_question(norm: str) -> bool:
    """Linear-time equivalent of `\\bco\\b[^.!?\\n]*\\bkhong\\b`."""
    saw_co = False
    for match in _CO_KHONG_TOKEN_RE.finditer(norm):
        word = match.group(0)
        if word == "co":
            saw_co = True
        elif word == "khong":
            if saw_co:
                return True
        else:
            saw_co = False
    return False


def _asks_question(message: str) -> bool:
    if "?" in message or "？" in message:
        return True
    norm = normalize_text(message)
    return _has_co_khong_question(norm) or bool(_QUESTION_NORM_RE.search(norm))


def _negates(message: str) -> bool:
    low = unicodedata.normalize("NFC", message).lower()
    if _VN_NEGATION_ACCENTED_RE.search(low):
        return True
    return bool(_NEGATION_NORM_RE.search(normalize_text(message)))


def _unwrap_request(message: str) -> str:
    """Drop a polite request wrapper, only when what remains is itself a plain cancel request."""
    text = unicodedata.normalize("NFC", message)
    english = _EN_REQUEST_RE.match(text)
    vietnamese = _VN_REQUEST_SUFFIX_RE.search(text)
    if english:
        rest = text[english.end() :]
    elif vietnamese and _VN_ADDRESSED_RE.search(text):
        rest = _VN_CAN_YOU_RE.sub(r"\1", text[: vietnamese.start()] + text[vietnamese.end() :])
    else:
        return message
    rest = rest.rstrip(" .?!？")
    probe = rest
    for appointment_id in _UUID_RE.findall(rest):
        probe = _without_id(probe, appointment_id)
    if _asks_question(probe) or _negates(probe) or is_reschedule(probe):
        return message
    low = _lower(probe)
    if _FORBIDDEN_ACCENTED_RE.search(low) or any(ch.isdigit() for ch in low):
        return message
    keys = _allowlist_keys(_split_words(low), accented=_is_accented(low))
    segments = _matches_phrase_allowlist(keys, _JUST_BOOKED_PHRASES) if keys else None
    if segments is None or not any(phrase in _CANCEL_CORE_PHRASES for phrase in segments):
        return message
    return rest


def is_question(message: str) -> bool:
    """True when the message asks a question (e.g. policy/fee inquiry) rather than for a cancellation."""
    return _asks_question(_unwrap_request(message))


def is_negation(message: str) -> bool:
    """True when the message refuses, cancels out, or negates a cancellation."""
    return _negates(_unwrap_request(message))


def is_reschedule(message: str) -> bool:
    """True when the message asks to reschedule or change rather than purely cancel."""
    return bool(_RESCHEDULE_NORM_RE.search(normalize_text(message)))


def is_question_or_negation(message: str) -> bool:
    return is_question(message) or is_negation(message)


def has_cancel_intent(message: str) -> bool:
    """True when the message expresses intent to cancel (excluding questions, negations, and reschedules)."""
    if is_question_or_negation(message) or is_reschedule(message):
        return False
    low = unicodedata.normalize("NFC", message).lower()
    if _CANCEL_EXACT_RE.search(low):
        return True
    norm = normalize_text(message)
    if not re.search(r"\bhuy\b", norm):
        return False
    if _TITLE_BEFORE_HUY_RE.search(norm) or _BOOKING_PHRASE_NORM_RE.search(norm):
        return False
    return True


def claims_card(text: str) -> bool:
    """True when a reply claims a confirmation/cancel/booking card is shown or asks the user to click Confirm."""
    cleaned = _NON_CARD_THE_ACCENTED_RE.sub(" ", unicodedata.normalize("NFC", text))
    norm = normalize_text(cleaned)
    passes: list[tuple[str, tuple[re.Pattern[str], ...], bool, bool]] = [
        (norm, _CARD_CLAIM_PATTERNS, False, False),
        (norm, _COMPLETION_CLAIM_PATTERNS, True, False),
    ]
    # normalize_text joins lines, so a bare "đã hủy" that opens a line or bullet is also looked for line by line.
    passes += [(normalize_text(line), (_BARE_CANCELLED_RE,), True, True) for line in cleaned.splitlines()]
    for target, patterns, conditional_ok, by_line in passes:
        for pattern in patterns:
            for match in pattern.finditer(target):
                start = match.start() + (len(match.group(0)) - len(match.group(0).lstrip()))
                sentence_start = max(target.rfind(c, 0, start) for c in ".!?\n") + 1
                prefix = target[max(sentence_start, start - 40) : start]
                if _NEGATED_CLAIM_PREFIX_RE.search(prefix):
                    continue
                # Conditional/policy sentences ("Nếu lịch đã được hủy trước 24h...") are not completion claims.
                if conditional_ok and _CONDITIONAL_RE.search(target[sentence_start : match.end()]):
                    continue
                if (
                    pattern is _BARE_CANCELLED_RE
                    and (by_line or not match.group(0).lstrip().startswith("da huy"))
                    and _CANCEL_POLICY_TAIL_RE.match(target, match.end())
                ):
                    continue
                return True
    return False


def _matches_phrase_allowlist(
    tokens: Sequence[str], phrases: frozenset[tuple[str, ...]]
) -> list[tuple[str, ...]] | None:
    """Segment `tokens` exclusively into tuples from `phrases`, or return None."""
    n = len(tokens)
    if n == 0:
        return None
    max_len = max(len(p) for p in phrases)
    dp: list[tuple[str, ...] | None] = [None] * (n + 1)
    dp[0] = ()
    for i in range(n):
        if dp[i] is None:
            continue
        for length in range(1, min(max_len, n - i) + 1):
            cand = tuple(tokens[i : i + length])
            if cand in phrases and dp[i + length] is None:
                dp[i + length] = cand
    if dp[n] is None:
        return None
    out: list[tuple[str, ...]] = []
    idx = n
    while idx > 0:
        phrase = dp[idx]
        assert phrase is not None
        out.append(phrase)
        idx -= len(phrase)
    out.reverse()
    return out


def _plain_tokens(message: str) -> list[str] | None:
    """Tokenize a plain-word message (no digits, names, or accented date/time/doctor words) into allowlist keys."""
    low = _lower(_unwrap_request(message))
    if _FORBIDDEN_ACCENTED_RE.search(low) or any(ch.isdigit() for ch in low):
        return None
    words = _split_words(low)
    if not words:
        return None
    return _allowlist_keys(words, accented=_is_accented(low))


def is_plain_cancel(message: str) -> bool:
    """Rule (a): the whole message is a plain cancel request with no other details."""
    if is_question_or_negation(message) or is_reschedule(message):
        return False
    tokens = _plain_tokens(message)
    if not tokens:
        return False
    seg = _matches_phrase_allowlist(tokens, _PLAIN_CANCEL_PHRASES)
    return seg is not None and any(phrase in _CANCEL_CORE_PHRASES for phrase in seg)


def is_plain_just_booked_cancel(message: str) -> bool:
    """Rule (b): the whole message is a plain 'cancel the one I just booked' request."""
    if is_question_or_negation(message) or is_reschedule(message):
        return False
    tokens = _plain_tokens(message)
    if not tokens:
        return False
    seg = _matches_phrase_allowlist(tokens, _JUST_BOOKED_PHRASES)
    return (
        seg is not None
        and any(phrase in _CANCEL_CORE_PHRASES for phrase in seg)
        and any(phrase in _JUST_BOOKED_CORE_PHRASES for phrase in seg)
    )


def names_foreign_appointment(message: str, own_ids: Sequence[str]) -> bool:
    """Detect an explicitly named UUID absent from the patient's appointment list."""
    own = {aid.lower() for aid in own_ids}
    return any(aid.lower() not in own for aid in _UUID_RE.findall(message))


def extract_own_appointment_id(
    message: str,
    own_ids: Sequence[str],
    prior_choices: Sequence[str] = (),
) -> str | None:
    """Rule (c) ID match: return the single own upcoming appointment id given in `message`, or None."""
    own_by_lower = {aid.lower(): aid for aid in own_ids if aid}
    if not own_by_lower:
        return None
    found_uuids = list(dict.fromkeys(m.lower() for m in _UUID_RE.findall(message)))
    if len(found_uuids) > 1:
        return None
    if len(found_uuids) == 1:
        return own_by_lower.get(found_uuids[0])
    # Non-UUID ids are accepted only when explicitly offered in `prior_choices`.
    prior_own = {cid.lower(): own_by_lower[cid.lower()] for cid in prior_choices if cid.lower() in own_by_lower}
    if not prior_own:
        return None
    tokens = {tok.lower() for tok in _TOKEN_ID_RE.findall(message)}
    matched = [prior_own[tok] for tok in tokens if tok in prior_own]
    return matched[0] if len(matched) == 1 else None


def parse_list_pick(message: str, prior_choices: Sequence[str]) -> tuple[str, int | str] | None:
    """Rule (c) list pick: parse a number or id selected from a server-generated numbered list.

    Returns ("index", 1_based_int) or ("id", choice_id), or None when the message is not a list pick.
    Out-of-range integers still return ("index", n) so the caller can fail closed and re-show the list.
    """
    if not prior_choices or is_question_or_negation(message) or is_reschedule(message):
        return None

    # Check if the patient pasted an id from the server-generated list.
    picked_id = extract_own_appointment_id(message, prior_choices, prior_choices)
    if picked_id is not None:
        rest = _without_id(message, picked_id)
        if not _split_words(_lower(rest)):
            return ("id", picked_id)
        keys = _plain_tokens(rest)
        if keys is None or _matches_phrase_allowlist(keys, _LIST_PICK_PHRASES) is None:
            return None
        return ("id", picked_id)

    low = _lower(message)
    # A quantity before an appointment noun is not a numbered-list selection.
    if re.search(
        r"(?<![#\w])\d+\s+(?:cai\s+|muc\s+)?(?:lich|cuoc\s+hen|appointments?|bookings?)\b|(?<![#\w])\d+\s+(?:cai|muc|dong|so|items?|rows?|lines?|entry|entries|options?|choices?|numbers?)\b",
        normalize_text(low),
    ):
        return None
    if _FORBIDDEN_ACCENTED_RE.search(low):
        return None

    raw_tokens = low.split()
    tokens: list[str] = []
    numbers: list[int] = []
    for raw in raw_tokens:
        stripped = raw.strip('.,!~;()[]"“”‘’…')
        if not stripped:
            continue
        inline = _INLINE_NO_NUM_RE.match(stripped)
        if inline:
            if stripped.startswith("no"):
                tokens.append("no")
            numbers.append(int(inline.group(1)))
            tokens.append(_NUMBER_PLACEHOLDER)
            continue
        if stripped.isdigit():
            numbers.append(int(stripped))
            tokens.append(_NUMBER_PLACEHOLDER)
            continue
        tokens.append(stripped.strip("'"))

    if len(numbers) != 1:
        return None
    keys = _allowlist_keys([t for t in tokens if t], accented=_is_accented(low))
    if keys is None or _matches_phrase_allowlist(keys, _LIST_PICK_PHRASES) is None:
        return None
    return ("index", numbers[0])


def identify_cancel_target(
    message: str,
    upcoming: Sequence[dict[str, Any]],
    *,
    last_booked_appointment_id: str | None = None,
    prior_cancel_choices: Sequence[str] = (),
) -> dict[str, Any] | None:
    """Return the single upcoming appointment positively identified by `message`, or None to fail closed."""
    if is_question_or_negation(message) or is_reschedule(message):
        return None
    by_id = {str(a["id"]).lower(): a for a in upcoming if a.get("id")}
    if not by_id:
        return None

    # (c) Picked a number or id from a server-generated numbered list.
    if prior_cancel_choices:
        pick = parse_list_pick(message, prior_cancel_choices)
        if pick is not None:
            kind, value = pick
            if kind == "index":
                assert isinstance(value, int)
                if 1 <= value <= len(prior_cancel_choices):
                    return by_id.get(prior_cancel_choices[value - 1].lower())
                return None
            return by_id.get(str(value).lower())

    # (c) Plain cancel request plus an own upcoming appointment id, and nothing else.
    own_id = extract_own_appointment_id(message, list(by_id.keys()), prior_cancel_choices)
    if own_id is not None and is_plain_cancel(_without_id(message, own_id)):
        return by_id.get(own_id.lower())

    # (b) Plain "the one just booked" cancel request, when confirmed in THIS conversation.
    if is_plain_just_booked_cancel(message):
        if last_booked_appointment_id:
            return by_id.get(last_booked_appointment_id.lower())
        return None

    # (a) Plain cancel request with no other details and exactly one upcoming booking.
    if is_plain_cancel(message) and len(upcoming) == 1:
        return upcoming[0]

    return None
