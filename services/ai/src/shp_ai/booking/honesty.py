"""What a model-written reply of the booking assistant gets added or removed (AI-34).

The chat turn never writes an appointment (the write runs at AI8 after the Confirm button). No attempt is made to
decide whether the model claims otherwise: a reply that names an appointment action together with any sign of
completion keeps its text and gets a note that is true either way, so a false alarm costs nothing.
"""

import re
import unicodedata

from shp_ai.booking.cancel_guard import normalize_text

CLAIM_NOTE = (
    "Lưu ý: tin nhắn này chưa đặt, đổi hay hủy lịch nào. "
    "Trong cuộc trò chuyện này, lịch chỉ thay đổi khi bạn bấm xác nhận trên thẻ đề xuất."
)
CLAIM_NOTE_EN = (
    "Note: this message has not booked, changed or cancelled any appointment. "
    "In this chat, an appointment only changes when you press Confirm on a proposal card."
)
# Added where the turn proposes no card although the text may speak of one. It is about this message only: a card of an
# earlier turn may still be on the screen.
NO_CARD_NOTE = "Tin nhắn này không kèm thẻ xác nhận nào."
NO_CARD_NOTE_EN = "This message comes with no confirmation card."

# Both are matched on text without diacritics, so accented and unaccented Vietnamese are covered by one word list.
_ACTIONS = (
    r"(?:dat|doi|chuyen|huy|hoan|dang ky|cap nhat|chot|xac nhan|tao lich"
    r"|book\w*|schedul\w*|reschedul\w*|mov(?:e|ed|ing)|chang(?:e|ed|ing)|cancel\w*|confirm\w*|postpon\w*)"
)
_ACTION_RE = re.compile(rf"\b{_ACTIONS}\b")
# "đã tìm", "đã kiểm tra" report looking something up or preparing it, not an appointment action. "thay đổi" is
# one, so "thay" (found) only counts as looking up without "doi" after it.
_LOOKUP = r"(?:tim|kiem tra|xem|tra cuu|thay(?! doi\b)|liet ke|chuan bi|tao the|nhan duoc|hieu|ghi nhan yeu cau)"
# "da lieu" is dermatology, and "duoc" alone ("can", "may") says nothing is finished.
_DONE_RE = re.compile(
    rf"\b(?:da(?! (?:lieu|{_LOOKUP})\b)|vua|xong|roi|thanh cong|hoan tat|hoan thanh|duoc(?= {_ACTIONS}\b)"
    r"|booked|scheduled|rescheduled|moved|changed|cancell?ed|confirmed|postponed|all set|done|successfully"
    # Looking up and then acting: "đã kiểm tra và đặt lịch". Both gaps stay inside one clause and are bounded.
    rf"|da {_LOOKUP}\b[^.,;:!?\n]{{0,60}}?\bva (?:(?:cung|da|vua|tien hanh) )?{_ACTIONS})\b"
)
# "Your booking is complete": a state of the appointment itself, with no action word needed. "to complete your
# booking" has no verb of being between the two, in that order.
_STATE_RE = re.compile(
    r"\b(?:appointment|booking)s?\b[^.,;:!?\n]{0,30}?(?:\b(?:is|are|was|were|been|now)\b|'s\b)"
    r"[^.,;:!?\n]{0,20}?\b(?:complete|completed|all set)\b"
)
# Sends the patient to emergency care: the number 115 on its own, or emergency care right after going or calling.
# A mention ("after last week's emergency visit") is not that.
_EMERGENCY_RE = re.compile(
    r"(?<![\w.,])115(?!\w|[.,]\d)"
    r"|\b(?:goi|den|toi|vao|di|call|go to|nearest)(?: \w+){0,3}? (?:cap cuu|emergency)\b"
)
# A wish to move an appointment: the verb right before the appointment or the new time. A wrong hit only costs the
# card the server would add by itself. Moving to another place ("chuyển sang bệnh viện khác") is not one.
_CHANGE_RE = re.compile(
    r"\b(?:(?:doi|chuyen|hoan|roi)(?: (?:lai|ngay|gio|buoi))? (?:lich|hen)"
    r"|(?:doi|chuyen|hoan|roi) (?:sang|qua)(?! (?:benh vien|phong kham|co so|noi|cho)\b)"
    r"|reschedul\w*|postpon\w*"
    r"|(?:move|change) (?:my |the )?(?:appointment|booking)(?! to another (?:hospital|clinic)))\b"
)
# Words that lose their difference from "đã" (done) without diacritics: a polite "yes" and "many".
_NOT_DONE_RE = re.compile(r"\b(?:dạ|đa)\b", re.IGNORECASE)
_ENGLISH_RE = re.compile(
    r"\b(?:the|my|you|your|please|could|would|what|appointment|thanks|thank|hello|i am|i'm|i want|i need)\b"
)

# The end of a complete sentence or line.
_END_RE = re.compile(r"[.!?…](?=\s|$)|\n")
_TITLES = frozenset({"bs", "bscki", "bsckii", "cki", "ckii", "ts", "ths", "gs", "pgs", "tp", "dr", "mr", "mrs", "ms"})
_ECHO_MIN_CHARS = 40


def with_claim_note(reply: str, message: str, *, no_card: bool = False) -> str:
    text = normalize_text(_NOT_DONE_RE.sub("", unicodedata.normalize("NFC", reply)))
    acted = _ACTION_RE.search(text) is not None and _DONE_RE.search(text) is not None
    if not (no_card or acted or _STATE_RE.search(text)):
        return reply
    english = message.isascii() and _ENGLISH_RE.search(message.lower()) is not None
    note = CLAIM_NOTE_EN if english else CLAIM_NOTE
    if no_card:
        note = f"{note} {NO_CARD_NOTE_EN if english else NO_CARD_NOTE}"
    return f"{reply}\n\n{note}"


def noted_reply(model_text: str, reply: str, message: str, *, replaced: str) -> str:
    """`reply` (the model's text, perhaps with server additions) with the note right after the model's text when that
    text calls for it. The note says what `replaced` says, so only that addition is dropped. A reply
    that is not the model's text is the server's own and stays."""
    if not model_text or not reply.startswith(model_text):
        return reply
    noted = with_claim_note(model_text, message)
    if noted == model_text:
        return reply
    return noted + reply[len(model_text) :].replace(f"\n{replaced}", "")


def _complete_part(text: str) -> str:
    """`text`, cut off by the provider, up to its last complete sentence or line, without a heading left alone."""
    end = 0
    for match in _END_RE.finditer(text):
        if match.group() != "\n":
            line = text[text.rfind("\n", 0, match.start()) + 1 : match.start()]
            words = line.split()
            if match.group() == "." and words:
                if words[-1].rsplit(".", 1)[-1].strip("(*").lower() in _TITLES:
                    continue
                if len(words) == 1 and words[0].isdigit():  # a list number: "2."
                    continue
        end = match.end()
    lines = text[:end].rstrip().split("\n")
    while lines and (not lines[-1].strip() or lines[-1].rstrip(" *").endswith(":")):
        lines.pop()
    return "\n".join(lines).rstrip()


def emergency_reply(text: str, message: str) -> str:
    """The model's text when it sends the patient to 115 or to emergency care, else "". Such a text is sent as it is:
    nothing replaces or shortens it, also not the echo check, and the turn proposes no card."""
    reply = text.strip()
    said = " ".join(message.split()).casefold()
    added = " ".join(reply.split()).casefold().removeprefix(said)  # the patient's own "cấp cứu" is not advice
    if not _EMERGENCY_RE.search(normalize_text(added)):
        return ""
    return reply


def usable_reply(text: str, message: str, *, cut_off: bool) -> str:
    """The model's text, or "" when nothing of it can be sent: empty, or the patient's message repeated. A text the
    provider cut off is shortened to what is complete."""
    reply = text.strip()
    said = " ".join(message.split()).casefold()
    echo = " ".join(reply.split()).casefold()
    if echo == said or (len(said) >= _ECHO_MIN_CHARS and echo.startswith(said)):
        return ""
    return _complete_part(reply) if cut_off else reply


_PAST_RE = re.compile(
    r"\b(?:lich su|da qua|truoc day|da kham|lan (?:kham |hen )?truoc"
    r"|hom qua|hom kia|hom truoc|tuan truoc|thang truoc|nam ngoai|nam truoc|sang nay|trua nay|chieu nay"
    r"|past|previous|history|yesterday|last week|last month|last year|this morning|earlier today)\b"
)


def asks_to_change(message: str) -> bool:
    return _CHANGE_RE.search(normalize_text(message)) is not None


def asks_for_past(message: str) -> bool:
    return _PAST_RE.search(normalize_text(message)) is not None
