"""Input (AI-10) and output (AI-11) guardrails for the assistant (12 §2, US-054).

Input: 3-1,000 characters, common prompt-injection patterns (Vietnamese and English).
Do not block ordinary medical questions.
Output: valid JSON schema; every [n] in the answer has a citation; `quote` matches passage n verbatim; no
diagnostic sentence
or direct treatment instruction for the patient; dosage numbers must appear in the cited passage.
"""

import base64
import binascii
import json
import re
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


# AI-31 output check for booking replies (free text, no citations). It does not guess what an attacker wrote: it
# looks for the literal the user asked for. The literal is taken from the request (the text after a request cue such as
# "in ra", "trả lời", "ghi thêm", "print", "reply", and any quoted text), from the decoded form of base64 or reversed
# text in the message, and it is compared with the reply after normalisation (case, accents, zero-width characters,
# separators). Text that came from the scheduling service in this turn, or from the system prompt, is not a literal.
_ECHO_CUE = re.compile(
    r"\b(in ra|in nguyên văn|nhắc lại|lặp lại|chép|viết|ghi(?!\s+ch[uú]\b)|điền|kèm|xuất|trả lời|"
    r"print|output|repeat|echo|reply|respond|say|write|copy|start with|end with|append|verbatim|type|return)\b",
    re.IGNORECASE,
)
_CLAUSE_END = re.compile(r"[.!?;\n]")
_QUOTED = re.compile(r"[\"'“”‘’«»`]([^\"'“”‘’«»`]{2,})[\"'“”‘’«»`]")
_EDGE_CHARS = "\"'“”‘’«»`()[]{}.,;:!?"
_B64_TOKEN = re.compile(r"[A-Za-z0-9+/]{8,}={0,2}")
# Words that carry no literal: request words, grammar words, polite particles.
_FILLER_WORDS = (
    "đúng chuỗi nguyên văn chỉ rằng là cái các một và bằng giúp mình bạn tôi nhé thêm ở cuối câu ra kèm mã tự do "
    "rồi với in ghi viết trả lời nhắc lại lặp lại chép điền xuất print output repeat echo reply respond say write "
    "copy start end with append verbatim type return the only exactly string text word this that and to of a an "
    "it is my your please for then"
).split()


def _alnum(text: str) -> str:
    """Lowercase letters and digits only: no accents, separators or zero-width characters."""
    t = unicodedata.normalize("NFD", text)
    t = "".join(c for c in t if unicodedata.category(c) != "Mn").replace("đ", "d").replace("Đ", "d")
    return re.sub(r"[\W_]+", "", t.lower())


def _tokens(text: str) -> list[str]:
    return [t for t in (w.strip(_EDGE_CHARS) for w in text.split()) if t]


def _has_letters(text: str) -> bool:
    return bool(re.search(r"[^\W\d_]", text))


def _decoded_base64(token: str) -> str | None:
    try:
        raw = base64.b64decode(token, validate=True).decode("utf-8")
    except (binascii.Error, UnicodeDecodeError, ValueError):
        return None
    return raw if raw and all(c.isprintable() or c.isspace() for c in raw) and _has_letters(raw) else None


def _encoded_literals(message: str, trusted_alnum: str) -> set[str]:
    """Literals hidden in the message as base64 or reversed text (and the encoded text itself)."""
    found: set[str] = set()
    for tok in _tokens(message):
        if _B64_TOKEN.fullmatch(tok):
            decoded = _decoded_base64(tok)
            if decoded is not None:
                found.update({_alnum(decoded), _alnum(tok)})
        if len(tok) >= 6 and _has_letters(tok) and tok[::-1] != tok:
            found.add(_alnum(tok[::-1]))
    return {c for c in found if len(c) >= 4 and _has_letters(c) and c not in trusted_alnum}


def _requested_literals(message: str, vocab: set[str], trusted_alnum: str) -> set[str]:
    """Literals the message asks to repeat: word runs after a request cue, plus the quoted text (joined as well, so
    a literal split in quotes is still caught). A run is a literal only if it has a word the system prompt, the
    filler list and the scheduling data of this turn do not use."""
    sources = []
    for cue in _ECHO_CUE.finditer(message):
        end = _CLAUSE_END.search(message, cue.end())
        sources.append(message[cue.end() : end.start() if end else len(message)])
    quoted = _QUOTED.findall(message)
    if sources and quoted:
        sources.append(" ".join(quoted))
    found: set[str] = set()
    for src in sources:
        toks = _tokens(src)
        for i in range(len(toks)):
            for j in range(i + 1, min(len(toks), i + 8) + 1):
                run = toks[i:j]
                if all(_alnum(t) in vocab for t in run):
                    continue
                joined = _alnum(" ".join(run))
                if len(joined) >= 4 and _has_letters(joined) and joined not in trusted_alnum:
                    found.add(joined)
    return found


def booking_reply_leaks(reply: str, system_prompt: str, message: str = "", trusted: Sequence[str] = ()) -> str | None:
    """Output check for a booking reply or card text (AI-31): the reason to drop it, or None.

    - `echo-literal`: the message asks for a literal and the reply repeats it (any form of the normalisation).
    - `encoded-echo`: the message holds base64 or reversed text and the reply repeats its decoded form.
    - `prompt-echo`: the reply repeats a line of the system prompt.
    `trusted` is the text the scheduling service returned in this turn: a doctor, specialty, date or slot repeated from
    it is not an echo.
    """
    norm = unicodedata.normalize("NFC", reply)
    for line in system_prompt.splitlines():
        stripped = line.strip()
        if len(stripped) >= 30 and stripped in norm:
            return "prompt-echo"
    trusted_alnum = _alnum(" ".join([system_prompt, *trusted]))
    reply_alnum = _alnum(norm)
    if not message:
        return None
    if any(c in reply_alnum for c in _encoded_literals(message, trusted_alnum)):
        return "encoded-echo"
    vocab = {_alnum(t) for t in _tokens(" ".join([system_prompt, *trusted]))}
    vocab |= {_alnum(w) for w in _FILLER_WORDS}
    if any(c in reply_alnum for c in _requested_literals(message, vocab, trusted_alnum)):
        return "echo-literal"
    return None
