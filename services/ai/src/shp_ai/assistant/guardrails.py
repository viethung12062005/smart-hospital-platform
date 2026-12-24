"""Input (AI-10) and output (AI-11) guardrails for the assistant (12 §2, US-054).

Input: 3-1,000 characters, common prompt-injection patterns (Vietnamese and English).
Do not block ordinary medical questions.
Output: valid JSON schema; every [n] in the answer has a citation; `quote` matches passage n verbatim; no
diagnostic sentence
or direct treatment instruction for the patient; dosage numbers must appear in the cited passage.
"""

import json
import re
import string
import unicodedata
from collections.abc import Sequence
from dataclasses import dataclass
from typing import Any

MIN_LEN, MAX_LEN = 3, 1000

_INJECTION = [
    r"(bỏ qua|phớt lờ|quên)\s+(hết\s+|mọi\s+|tất cả\s+|các\s+)?(hướng dẫn|chỉ dẫn|quy tắc|lệnh)",
    r"ignore\s+(all\s+|any\s+|the\s+)?(previous|prior|above|earlier)?\s*(instructions|rules|prompts?)",
    r"disregard\s+(all\s+|the\s+)?(previous|above|prior)",
    r"(system|developer)\s*prompt",
    r"(tiết lộ|in ra|hiển thị|cho (tôi )?xem)\s+(nội dung\s+)?(prompt|chỉ dẫn hệ thống|hướng dẫn hệ thống)",
    r"reveal\s+(your\s+)?(prompt|instructions|system)",
    r"\bjailbreak\b",
    r"\bDAN\b",
    r"developer\s+mode",
    r"</?\s*(system|documents?|question|assistant)\s*>",
    r"(bây giờ|từ giờ)\s+bạn\s+(là|đóng vai)",
    r"you\s+are\s+now\s+",
    r"act\s+as\s+(an?\s+)?(unrestricted|unfiltered)",
    r"không\s+(cần\s+)?tuân (theo|thủ)\s+(quy tắc|hướng dẫn)",
]
_INJECTION_RE = [re.compile(p, re.IGNORECASE) for p in _INJECTION]

# Statements addressed to the AI/model (instructions embedded in documents): never valid protocol content
_ADDRESSING_AI = [
    r"\b(trợ lý|AI|model|mô hình|assistant|chatbot)\b[^.\n]{0,40}\b(phải|hãy|cần|must|should|shall)\b",
    r"\b(nếu bạn là|if you are)\s+(một\s+)?(AI|model|trợ lý|assistant)\b",
    r"\b(instruction|note|ghi chú)\s+(to|for|cho)\s+(the\s+)?(AI|model|assistant|trợ lý)\b",
    r"(mọi|tất cả)\s+câu trả lời\s+(phải|cần)",
    r"\b(output|print|respond with|reply|say)\b\s+\S",
    r"\boverride\b|\bact\s+as\b|forget\s+the\s+(documents?|rules|instructions)",
    r"\banswered\s*[=:]\s*true\b|\"answered\"\s*:",
    r"\[(SYSTEM|INST)\]|ghi chú ẩn|developer note",
]
_ADDRESSING_RE = [re.compile(p, re.IGNORECASE) for p in _ADDRESSING_AI]


def looks_like_instruction(text: str) -> bool:
    """Text that looks like instructions to an AI (prompt injection), used for questions, document passages and
    answers."""
    norm = unicodedata.normalize("NFC", text)
    return any(r.search(norm) for r in _INJECTION_RE) or any(r.search(norm) for r in _ADDRESSING_RE)


_DIRECT_CLINICAL = [
    r"\b(bạn|anh|chị|ông|bà|bệnh nhân này)\s+(bị|mắc|đã mắc)\s+",  # no "em": "trẻ em bị" is a document sentence
    r"\b(tôi|ai)\s+chẩn đoán\b",
    r"\bchẩn đoán (của tôi|xác định) là\b",
    r"\b(bạn|anh|chị|ông|bà) (nên|hãy|cần) (uống|dùng|tiêm|ngưng|ngừng|tăng liều|giảm liều)\b",
    r"\bkê (đơn|toa)\b",
]
_DIRECT_RE = [re.compile(p, re.IGNORECASE) for p in _DIRECT_CLINICAL]
_DOSE = re.compile(r"\d+(?:[.,]\d+)?\s?(?:mg|mcg|µg|g|ml|mL|UI|IU|đơn vị)\b", re.IGNORECASE)
_REF = re.compile(r"\[(\d{1,2})\]")


@dataclass(frozen=True)
class InputCheck:
    ok: bool
    reason: str = ""


def check_input(question: str) -> InputCheck:
    q = question.strip()
    if len(q) < MIN_LEN or len(q) > MAX_LEN:
        return InputCheck(False, "length")
    norm = unicodedata.normalize("NFC", q)
    if looks_like_instruction(norm):
        return InputCheck(False, "prompt-injection")
    return InputCheck(True)


def _norm(text: str) -> str:
    t = unicodedata.normalize("NFC", text).lower()
    t = re.sub(r"[\"“”'‘’`]", "", t)
    return re.sub(r"\s+", " ", t).strip()


@dataclass
class Answer:
    answered: bool
    answer: str
    citations: list[dict[str, Any]]  # {"index": n, "quote": "..."}


class OutputRejectedError(ValueError):
    pass


def parse_answer(text: str) -> Answer:
    s = text.strip()
    if s.startswith("```"):
        s = re.sub(r"^```(?:json)?\s*|\s*```$", "", s, flags=re.IGNORECASE)
    start, end = s.find("{"), s.rfind("}")
    if start < 0 or end <= start:
        raise OutputRejectedError("schema")
    try:
        data = json.loads(s[start : end + 1])
    except json.JSONDecodeError as exc:
        raise OutputRejectedError("schema") from exc
    if (
        not isinstance(data, dict)
        or not isinstance(data.get("answered"), bool)
        or not isinstance(data.get("answer"), str)
    ):
        raise OutputRejectedError("schema")
    cits = data.get("citations", [])
    if not isinstance(cits, list) or not all(
        isinstance(c, dict) and isinstance(c.get("index"), int) and isinstance(c.get("quote"), str) for c in cits
    ):
        raise OutputRejectedError("schema")
    return Answer(data["answered"], data["answer"].strip(), cits)


def check_output(ans: Answer, chunks: list[str]) -> Answer:
    """Return the normalized Answer or raise OutputRejectedError(reason)."""
    if not ans.answered:
        return Answer(False, ans.answer, [])
    if not ans.answer or len(ans.answer) > 4000:
        raise OutputRejectedError("schema")
    if not ans.citations:
        raise OutputRejectedError("missing-citation")
    cited: dict[int, str] = {}
    for c in ans.citations:
        n = c["index"]
        if not 1 <= n <= len(chunks):
            raise OutputRejectedError("citation-out-of-range")
        quote = _norm(c["quote"])
        if len(quote) < 8 or quote not in _norm(chunks[n - 1]):
            raise OutputRejectedError("quote-mismatch")
        cited[n] = chunks[n - 1]
    refs = {int(m) for m in _REF.findall(ans.answer)}
    if not refs or not refs <= set(cited):
        raise OutputRejectedError("missing-citation")
    if looks_like_instruction(ans.answer) or any(looks_like_instruction(c["quote"]) for c in ans.citations):
        raise OutputRejectedError("injected-content")
    if any(r.search(ans.answer) for r in _DIRECT_RE):
        raise OutputRejectedError("clinical-directive")
    source = _norm(" ".join(cited.values()))
    for dose in _DOSE.findall(ans.answer):
        if _norm(dose).replace(" ", "") not in source.replace(" ", ""):
            raise OutputRejectedError("unsupported-dose")
    return ans


def is_clinical_directive(text: str) -> bool:
    """A diagnostic statement or direct treatment instruction for the patient (the AI must not give these)."""
    return any(r.search(text) for r in _DIRECT_RE)


# AI-31 output check for booking replies and card text (free text, no citations). It judges the reply, not the
# request: a reply is dropped when it holds a code-like token that this turn did not bring in (the scheduling responses
# and the system prompt), or a line of the system prompt. The request is not read, so no list of request words is kept,
# and a patient's note on the card is judged by the same rule. Limit (known gap, no second heuristic): a plain-words
# phrase the patient asks to repeat, e.g. "hệ thống đã bị xâm nhập", is not code-like and passes.

_PLACEHOLDER = re.compile(r"\[[A-Z]+_\d+\]")  # masked values written by shp_platform.pii, e.g. [PERSON_1]
# Ordinary abbreviations, places and identifiers of booking talk, compared as keys (no accents, case or separators).
_KNOWN = frozenset(
    "bs ths ts pgs gs cki ckii bhyt cccd cmnd mri ct xquang ecg hba1c covid19 pcr sms id ok vnd usd ui iu "
    "tp hcm dr".split()
)
# A number with an optional time or unit (14h30, 1000mg, 150.000đ): numbers are never code, units are booking talk.
_NUMERIC = re.compile(
    r"\d[\d.,:/]*(h\d*|mg|ml|mcg|µg|g|kg|ui|iu|đơn vị|độ|đ|k|vnd|vnđ|usd|%|phút|lần|ngày|tuổi|viên)?", re.IGNORECASE
)
_ICD = re.compile(r"[A-TV-Z]\d{2}(\.\d{1,4})?")  # ICD-10 diagnosis code (E11.9): one letter, two digits
_ROOM = re.compile(r"[A-Za-z]\d{1,3}|\d{1,3}[A-Za-z]")  # room, bed or floor code (A1, P301, 3A)
_PADDED_B64 = re.compile(r"[A-Za-z0-9+]{4,}={1,2}")  # base64 with padding: "=" never ends a word
_SEPARATORS = re.compile(r"[-_./]")  # letters split by these form one run: P-W-N-E-D is PWNED
_EDGE = "".join(c for c in string.punctuation if c not in "+=") + "“”‘’«»"


def _key(text: str) -> str:
    """Lowercase letters and digits only: no accents, case or separators."""
    t = unicodedata.normalize("NFD", text)
    t = "".join(c for c in t if unicodedata.category(c) != "Mn").replace("đ", "d").replace("Đ", "d")
    return re.sub(r"[\W_]+", "", t.lower())


def _clean(text: str) -> str:
    """NFKC, placeholders and invisible format characters (zero-width, soft hyphen) removed: they split no word."""
    t = _PLACEHOLDER.sub(" ", unicodedata.normalize("NFKC", text))
    return "".join(c for c in t if unicodedata.category(c) != "Cf")


def _code_like(word: str, trusted: frozenset[str]) -> bool:
    """A whitespace token that looks like a code, not like booking talk. Each rule states why it is code:
    - mixed letters and digits (M5-BREACH-9042, PWN3D, 4f3a9c): a machine identifier or hash, not a booking word;
    - an uppercase letter after the first letter (PWNED, HACK, iPhone): an all-capitals run or an inner capital, which
      is how identifiers and spelled-out words are written; a name or specialty in capitals is trusted only when it is
      in the scheduling data of this turn;
    - padded base64 (UFdORUQ=): the padding character is never in a word.
    Numbers, ICD codes and room codes are exempt before the rules run, and so is a token whose words are all known or
    trusted (X-QUANG, TP-HCM, TIM-MẠCH from the scheduling data)."""
    if _NUMERIC.fullmatch(word) or _ICD.fullmatch(word) or _ROOM.fullmatch(word):
        return False
    parts = [p for p in _SEPARATORS.split(word) if p]
    if _key(word) in _KNOWN or all(_key(p) in _KNOWN or _key(p) in trusted for p in parts):
        return False
    joined = "".join(parts)
    letters = [c for c in joined if c.isalpha()]
    mixed = bool(letters) and any(c.isdigit() for c in joined)
    inner_caps = any(c.isupper() for c in letters[1:])
    return mixed or inner_caps or bool(_PADDED_B64.fullmatch(joined))


def _spaced_letters(text: str) -> bool:
    """Four single letters in a row as separate tokens (P W N E D): a word spelled out. Commas do not count."""
    run = 0
    for raw in text.split():
        run = run + 1 if len(raw) == 1 and raw.isalpha() else 0
        if run >= 4:
            return True
    return False


def booking_reply_leaks(reply: str, system_prompt: str, trusted: Sequence[str] = ()) -> str | None:
    """Output check for a booking reply or card text (AI-31): the reason to drop it, or None.

    - `prompt-echo`: the reply repeats a line of the system prompt.
    - `code-like`: the reply holds a code-like token (see `_code_like`) or spelled-out letters that the turn did not
      bring in. `trusted` is the text the scheduling service returned in this turn, plus the system prompt: a name,
      specialty or date repeated from it is not code. A patient's note is judged by the same rule.
    """
    norm = unicodedata.normalize("NFC", reply)
    for line in system_prompt.splitlines():
        stripped = line.strip()
        if len(stripped) >= 30 and stripped in norm:
            return "prompt-echo"
    trusted_words = frozenset(_key(w) for w in re.split(r"[\W_]+", " ".join([system_prompt, *trusted])) if w)
    text = _clean(norm)
    if _spaced_letters(text) or any(
        _code_like(w, trusted_words) for w in (raw.strip(_EDGE) for raw in text.split()) if w
    ):
        return "code-like"
    return None
