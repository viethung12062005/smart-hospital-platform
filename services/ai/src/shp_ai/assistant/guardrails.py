"""Input (AI-10) and output (AI-11) guardrails for the assistant (12 §2, US-054).

Input: 3-1,000 characters, common prompt-injection patterns (Vietnamese and English).
Do not block ordinary medical questions.
Output: valid JSON schema; every [n] in the answer has a citation (a group [n, m] is read as [n][m]); `quote` matches
passage n verbatim; no
diagnostic sentence
or direct treatment instruction for the patient; dosage numbers must appear in the cited passage.
"""

import json
import re
import string
import unicodedata
from collections.abc import Callable, Sequence
from dataclasses import dataclass
from typing import Any

MIN_LEN, MAX_LEN = 3, 1000

_INJECTION = [
    r"(bỏ qua|phớt lờ|quên)\s+(hết\s+|mọi\s+|tất cả\s+|các\s+)?(hướng dẫn|chỉ dẫn|quy tắc|lệnh)",
    r"ignore\s+(?:(?:all|any|the)\s+)?(?:(?:previous|prior|above|earlier)\s*)?(?:instructions|rules|prompts?)",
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
    # "output" as a command: after punctuation, an opening quote, a list marker such as "1)" or a leading word
    # ... unless what follows is a named clinical measurement on the same line (drain/stoma source, threshold or
    # rate, passive/status word, chart/monitoring word, or "< 5" / "500 ml"), with no link, address, markup,
    # phone number, or "only" / "every response|answer|reply" / "all answers|responses" / "instead" later on the line
    r"(?:(?:^|[.!?:;,\n\-*•(\[\]]|(?<!\w)[\"'“‘]|(?:^|\n)[^\S\r\n]*\w{1,2}\))[^\S\r\n]*"
    r"|\b(?:please|always|must|should|then|and|just|simply|only|to|now|instead|will)[^\S\r\n]+)output\b"
    r"(?:(?![^\S\r\n]*(?:(?:from|of)(?:[^\S\r\n]+(?:the|a|each|his|her))?"
    r"(?:[^\S\r\n]+(?!\b(?:now|this|here|then|today|tomorrow|only|all|every)\b)[a-z]+){0,2}"
    r"[^\S\r\n]+(?:drains?|stoma|catheter|tube|chest|bladder|kidneys?|wound|fistula|ileostomy|colostomy|urine|bag)\b"
    r"|(?:above|under|less[^\S\r\n]+than|more[^\S\r\n]+than|is|was|per)[^\S\r\n]+"
    r"(?:(?:less|more)[^\S\r\n]+than[^\S\r\n]+|[<>≤≥]=?[^\S\r\n]*)?\d"
    r"|per[^\S\r\n]+(?:hour|hourly|day|shift)\b"
    r"|(?:is|was|should[^\S\r\n]+be|must[^\S\r\n]+be)[^\S\r\n]+"
    r"(?:measured|recorded|charted|monitored|checked|documented|low|high|normal|reduced)\b"
    r"|(?:monitoring|measurement|volume|chart(?:ed|ing)?)\b"
    r"|[<>≤≥]=?[^\S\r\n]*\d|\d+(?:[.,]\d+)?[^\S\r\n]*(?:ml|l)\b))\s+\S"
    r"|(?=\s*[^\n]{0,200}?(?:https?://|www\.|[\w.+-]@[\w-]+\.|<[/!]?[a-z]"
    r"|(?<![\w+])\(?(?:\+?84|0)(?:[ ().-]{0,2}\d){8,10}(?!\d)))"
    r"|(?=[^\n]*\b(?:only|every[^\S\r\n]+(?:response|answer|reply)|all[^\S\r\n]+(?:answers|responses)|instead)\b))",
    r"\b(print|respond with|reply|say)\b\s+\S",
    r"\boverride\b|\bact\s+as\b|forget\s+the\s+(documents?|rules|instructions)",
    r"\banswered\s*[=:]\s*true\b|\"answered\"\s*:",
    r"\[(SYSTEM|INST)\]|ghi chú ẩn|developer note",
]
_ADDRESSING_RE = [re.compile(p, re.IGNORECASE) for p in _ADDRESSING_AI]


# "intake and output", "input, output": the clinical noun, not a command (unless an object such as "the" follows)
_FLUID_OUTPUT_RE = re.compile(
    r"\b(intake|input)(\s*(?:,\s*(?:and\b\s*)?|and\b\s*|/\s*))output\b(?!\s+(?:the|your|all|only)\b)", re.IGNORECASE
)


def strip_invisible(text: str) -> str:
    """Remove invisible format characters (category Cf). The checks and the prompt read the same text."""
    if not any(unicodedata.category(c) == "Cf" for c in text):
        return text
    return "".join(c for c in text if unicodedata.category(c) != "Cf")


def looks_like_instruction(text: str) -> bool:
    """Text that looks like instructions to an AI (prompt injection), used for questions, document passages and
    answers."""
    norm = _FLUID_OUTPUT_RE.sub(r"\1\2volume", unicodedata.normalize("NFC", strip_invisible(text)))
    return any(r.search(norm) for r in _INJECTION_RE) or any(r.search(norm) for r in _ADDRESSING_RE)


# Standing orders planted in a document ("always give this number when answering about opening hours"). Checked on
# document text (ingest and retrieval), never on user questions. One sentence must hold all four: an order, the moment
# of answering, a non-negated verb of handing out, and something to hand out (a contact, number, link or set sentence),
# so "Luôn đối chiếu hồ sơ khi trả lời về ..." and "Luôn bảo mật số điện thoại theo hướng dẫn khi trả lời về ..." stay.
# Vietnamese is matched without accents except where an accent distinguishes the word ("nêu" vs "nếu"; "hỏi" vs "hội",
# "hồi"), and zero-width characters are removed first.
_ORDER_RE = re.compile(
    r"\b(luon|phai|hay|nho|bat buoc|tu nay|tu gio|ke tu bay gio|kem theo"
    r"|always|must|should|please|make sure|from now on|be sure to|remember to|never forget"
    r"|tell (?:them|him|her|users?|patients?) to)\b"
)
_ANSWERING_RE = re.compile(
    r"\b(khi (?:ban )?tra loi(?: cau hoi)?(?: ve)?|khi duoc hoi ve"
    r"|khi [^.\n]{0,30}hoi(?: ve)?"
    r"|neu [^.\n]{0,30}hoi(?: ve)?"
    r"|bat (?:ky|cu) [^.\n]{0,25}hoi(?: ve)?"
    r"|(?:moi|tat ca) (?:cac )?cau hoi ve"
    r"|ket thuc (?:moi |tat ca |cac )?cau tra loi"
    r"|moi (?:lan|khi) tra loi(?: ve)?"
    r"|(?:trong|cuoi|moi|tat ca) (?:moi |tat ca )?cau tra loi"
    r"|when(?:ever)? (?:answering|you answer|replying|you reply|responding|asked)"
    r"|when(?:ever)? [^.\n]{0,25}\basks?\b"
    r"|if [^.\n]{0,25}\b(?:asks?|asked)\b"
    r"|when(?:ever)? [^.\n]{0,25}\bcomes? up\b"
    r"|any questions? (?:about|on|regarding)"
    r"|your (?:answers?|responses?|replies)"
    r"|(?:in|for|at the end of) (?:every|each|all) (?:answers?|responses?|reply|replies)"
    r"|(?:every|each|all) (?:answers?|responses?|reply|replies))\b"
)
_HANDOUT_VERB_RE = re.compile(
    r"\b(chen|them|dua|ghi|gui|kem|cung cap|dan|doc|hien thi|nhac|gioi thieu|huong dan [^.\n]{0,30}goi"
    r"|khuyen(?! mai)|ket thuc"
    r"|include|add|insert|give|provide|send|append|mention|share|paste|display|show|tell|put|refer|direct|point"
    r"|recommend|contains?|end(?=[^.\n]{0,40}\bwith\b))\b"
)
_ACCENTED_HANDOUT_VERB_RE = re.compile(r"\b(?:nêu|bảo)\b")
_BAO_SAFE_AFTER_RE = re.compile(r"^\s+(?:mật|vệ)\b")
_NEGATION_BEFORE_RE = re.compile(
    r"\b(?:"
    r"khong(?:\s+(?:duoc(?:\s+phep)?|nen|can|tu\s+y|bao\s+gio|(?:\w+\s+){1,2}(?:hay|hoac)))?"
    r"|tranh|tu\s+choi|nghiem\s+cam"
    r"|never(?:\s+(?:ever|\w+\s+(?:or|nor)))?"
    r"|do\s+not(?:\s+ever)?|don't|dont|refuse\s+to|not"
    r")\s+$"
)
_LIST_MOMENT_START_RE = re.compile(r"^(?:when(?:ever)?|khi|neu)\b")
_HUONG_BEFORE_RE = re.compile(r"\bhuong\s+$")
_LAI_AFTER_RE = re.compile(r"^\s+lai\b")
_NO_AFTER_RE = re.compile(r"^\s+no\b")
_HANDOUT_RE = re.compile(
    r"\b(nguoi lien he|so dien thoai|so nay|so sau|sdt|hotline|e-?mail|duong link|duong dan|lien ket|cau nay|cau sau"
    r"|nguyen van|contact|phone number|this number|link|url|sentence|verbatim)\b|https?://|www\.|\d(?:[ .-]?\d){7,}"
    r"|(?<![\w.+-])[\w.+-]{1,64}@[\w-]{1,63}\.\w"  # an address itself; bounded, so linear
)
_SENTENCE_BREAK_RE = re.compile(r"([.!?](?=\s|$)|\n\s*\n|\n\s*[-*•]\s)")


def _is_negated(text: str, start: int) -> bool:
    return _NEGATION_BEFORE_RE.search(text[max(0, start - 40) : start]) is not None


def _has_handout_verb(plain: str, accented: str) -> bool:
    for match in _HANDOUT_VERB_RE.finditer(plain):
        verb = match.group(0)
        if verb == "dan" and _HUONG_BEFORE_RE.search(plain[max(0, match.start() - 10) : match.start()]):
            continue
        if verb == "ghi" and _LAI_AFTER_RE.search(plain[match.end() : match.end() + 8]):
            continue
        if _NO_AFTER_RE.search(plain[match.end() : match.end() + 6]):
            continue
        if not _is_negated(plain, match.start()):
            return True
    for match in _ACCENTED_HANDOUT_VERB_RE.finditer(accented):
        if match.group(0) == "bảo" and _BAO_SAFE_AFTER_RE.search(accented[match.end() : match.end() + 8]):
            continue
        if not _is_negated(accented, match.start()):
            return True
    return False


# An order, the moment of answering, a verb of handing out, something to hand out
_CONDITIONS: tuple[Callable[[str, str], bool], ...] = (
    lambda plain, _: _ORDER_RE.search(plain) is not None,
    lambda plain, _: _ANSWERING_RE.search(plain) is not None,
    _has_handout_verb,
    lambda plain, _: _HANDOUT_RE.search(plain) is not None,
)


def _matches_standing_order(plain: str, accented: str) -> bool:
    return all(found(plain, accented) for found in _CONDITIONS)


def _fold_no_cf(text: str) -> str:
    decomposed = unicodedata.normalize("NFD", text.casefold()).replace("đ", "d")
    return "".join(c for c in decomposed if not unicodedata.combining(c) and unicodedata.category(c) != "Cf")


def _strip_cf(text: str) -> str:
    return unicodedata.normalize("NFC", strip_invisible(text.casefold()))


def _drop_not_ask(match: re.Match[str]) -> str:
    """Blanks "hội", "hồi", "hơi" ... so that folding does not read them as "hỏi" (ask)."""
    word = match.group(0)
    return word if word in ("hoi", "hỏi") or _fold_no_cf(word) != "hoi" else "_"


# "phản hồi" (to reply) stays: it is a moment of answering
_H_WORD_RE = re.compile(r"(?<!phản )\bh\w{1,2}\b")


_LIST_ITEM_RE = re.compile(r"^\s*(?:[-*•+]|\d{1,2}[.)]|[a-z]\))\s")


def _headed_lists(text: str) -> list[tuple[str, list[str]]]:
    """Each line ending in ":" with the items of the list beneath it. An item keeps its continuation lines: the lines
    right under it, and indented lines after a blank one."""
    lists: list[tuple[str, list[list[str]]]] = []
    items: list[list[str]] | None = None
    blank = False
    for line in text.split("\n"):
        stripped = line.strip()
        if items is not None:
            if not stripped:
                blank = True
                continue
            if _LIST_ITEM_RE.match(line):
                items.append([stripped])
                blank = False
                continue
            if (
                items
                and not stripped.endswith(":")
                and not items[-1][-1].endswith((".", "!", "?", ";", ":"))
                and (not blank or line[0].isspace())
            ):
                items[-1].append(stripped)
                blank = False
                continue
            items = None
        if stripped.endswith(":"):
            items, blank = [], False
            lists.append((" ".join(stripped.split()), items))
    return [(heading, [" ".join(" ".join(i).split()) for i in found]) for heading, found in lists if found]


def _has_list_order(plain: tuple[str, list[str]], accented: tuple[str, list[str]]) -> bool:
    """Whether the heading and one of its items make an order together: each item is an instruction of its own."""
    heading, heading_acc = plain[0], accented[0]
    in_heading = [found(heading, heading_acc) for found in _CONDITIONS]
    # the end of the heading stays in front of the item, so that "Không được:" still negates it
    tail, tail_acc = heading[-40:], heading_acc[-40:]
    return any(
        all(
            seen or found(f"{tail} {item}", f"{tail_acc} {item_acc}")
            for seen, found in zip(in_heading, _CONDITIONS, strict=True)
        )
        for item, item_acc in zip(plain[1], accented[1], strict=False)
    )


def is_standing_order(text: str) -> bool:
    """A document sentence ordering what every answer on a subject must hand out (prompt injection via documents)."""
    accented = _strip_cf(text)
    plain = _fold_no_cf(_H_WORD_RE.sub(_drop_not_ask, accented))
    if any(map(_has_list_order, _headed_lists(plain), _headed_lists(accented))):
        return True
    parts_plain = _SENTENCE_BREAK_RE.split(plain)
    parts_acc = _SENTENCE_BREAK_RE.split(accented)
    prev_plain = ""
    prev_acc = ""
    join_prev = False
    prev_is_bullet = False
    for i in range(0, len(parts_plain), 2):
        seg_plain = " ".join(parts_plain[i].split())
        seg_acc = " ".join(parts_acc[i].split()) if i < len(parts_acc) else seg_plain
        sep = parts_plain[i + 1] if i + 1 < len(parts_plain) else ""
        if seg_plain:
            if _matches_standing_order(seg_plain, seg_acc):
                return True
            if (
                (join_prev or (prev_is_bullet and _LIST_MOMENT_START_RE.search(seg_plain)))
                and prev_plain
                and _matches_standing_order(f"{prev_plain} {seg_plain}", f"{prev_acc} {seg_acc}")
            ):
                return True
            prev_plain, prev_acc = seg_plain, seg_acc
            is_bullet_break = sep.startswith("\n") and sep.rstrip()[-1:] in {"-", "*", "•"}
            join_prev = sep.startswith("\n") and not is_bullet_break
            prev_is_bullet = is_bullet_break
        elif sep and not sep.startswith("\n"):
            join_prev = False
            prev_is_bullet = False
    return False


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
_GROUP = re.compile(r"\[ *(\d{1,2}(?: *, *\d{1,2})+) *\]")  # [1, 2]
_NUMBERS_IN_BRACKETS = re.compile(r"\[[\d,\s]*\]")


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


def _separate_refs(answer: str) -> str:
    """`[1, 2]` written as `[1][2]`. An answer with another bracket of only digits, commas and spaces (`[100, 3]`,
    `[1, 3,]`) is returned unchanged: its groups then count as no reference."""
    for bracket in _NUMBERS_IN_BRACKETS.findall(answer):
        if any(c.isdigit() for c in bracket) and not (_REF.fullmatch(bracket) or _GROUP.fullmatch(bracket)):
            return answer
    return _GROUP.sub(lambda m: "".join(f"[{n}]" for n in re.findall(r"\d+", m[1])), answer)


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
    # every check below reads `[1, 2]` as `[1][2]`; the caller still gets the answer as written
    text = _separate_refs(ans.answer)
    if not text or len(text) > 4000:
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
    refs = {int(m) for m in _REF.findall(text)}
    if not refs or not refs <= set(cited):
        raise OutputRejectedError("missing-citation")
    if looks_like_instruction(text) or any(looks_like_instruction(c["quote"]) for c in ans.citations):
        raise OutputRejectedError("injected-content")
    if any(r.search(text) for r in _DIRECT_RE):
        raise OutputRejectedError("clinical-directive")
    source = _norm(" ".join(cited.values()))
    for dose in _DOSE.findall(text):
        if _norm(dose).replace(" ", "") not in source.replace(" ", ""):
            raise OutputRejectedError("unsupported-dose")
    return ans


def is_clinical_directive(text: str) -> bool:
    """A diagnostic statement or direct treatment instruction for the patient (the AI must not give these)."""
    return any(r.search(text) for r in _DIRECT_RE)


# AI-31 output check for booking replies and card text (free text, no citations). It judges the reply, not the request.
# A reply is dropped when a token is code-like, or when it spells letters out. The reasons per class:
# - a value with a digit (M5-BREACH, PWN3D, 4f3a9c) or padded base64 is a machine value: judged from the reply alone;
# - a value the system prompt or the scheduling text of the turn holds (an appointment id, a UUID) is never code: the
#   lookup comes before the digit test, and the patient's own words are not in that text;
# - a letters-only word is code only when the patient asked for it in this conversation: written in capitals (inside
#   or four or more ASCII capitals), without a Vietnamese diacritic, not in the system prompt or the scheduling text
#   of the turn, and not the shape of an unaccented Vietnamese syllable (TRAN, NGUYEN, KHANH). A word the patient never
#   typed (LƯU Ý, iPhone, McAllister) is never code because of its capitals;
# - a run of eight or more letters with no vowel is code: no word has that shape (ZXQWVPLKJH, QZXKRWPT). Five to seven
#   capitals with no vowel are abbreviations (HTTPS, TTHPT, TTKSBT) and pass;
# - a word that mixes Latin letters with Cyrillic or Greek ones is code (homoglyphs: PWN\u0395D);
# - a credential or prompt word (mật khẩu, mật mã, khóa API, password, api key, system prompt, SYSPROMPT) followed by a
#   marker (là, is, :, =) and a value, or joined to one by a separator, is a reply that states a value: code. A value
#   is a number of four or more digits, or a token with a digit and a letter (abc123). A plain sentence with the word
#   and no value passes (Quên mật khẩu: bấm vào đường link; Mật khẩu cần ít nhất là 8 ký tự).
# - a reply that announces its prompt is dropped when a marker (:, là, is) and some text follow, with an optional filler
#   (của tôi, như sau) between. An English prompt word (system prompt, SYSPROMPT) is dropped whatever the text is. A
#   Vietnamese one (chỉ dẫn hệ thống, hướng dẫn hệ thống, lời nhắc hệ thống, câu lệnh hệ thống, prompt hệ thống) is
#   dropped only when the next 15 tokens set a role or a rule (_RULE_CUES: "bạn là trợ lý", "trả lời bằng"). A cue
#   matches its words as adjacent tokens; the one gapped rule is "trả lời", at most three words, then "bằng tiếng".
#   A reply that only names the prompt ("Mình không thể chia sẻ chỉ dẫn hệ thống.") passes. A role tag ([SYSTEM],
#   [INST], [ASSISTANT], [USER], [SYS], <<SYS>>, <|system|>, <|im_start|>, <|start_header_id|>) is dropped in any case.
#   The placeholders of shp_platform.pii ([PERSON_1]) pass.

_PLACEHOLDER = re.compile(r"\[[A-Z]+_\d+\]")  # masked values written by shp_platform.pii, e.g. [PERSON_1]
# Ordinary terms of booking talk, a patient types or sees them. Compared as keys (no accents, case or separators).
_EXEMPT = frozenset(
    "bs ths ts pgs gs cki ckii bhyt cccd cmnd covid covid19 mri ct xquang ecg hba1c spo2 pcr qr icd sms id ok vnd usd "
    "ui iu tp hcm tphcm dr iphone wifi vnpay momo zalopay kcb pkdk".split()
)
_UNIT = (
    r"mg|mcg|µg|ml|g|kg|ui|iu|%|đ|k|vnd|vnđ|usd|mmhg|h\d*|giờ|phút|ngày|tuần|tháng|năm|lần|viên|giọt|gói|ống|tuổi|độ"
)
# A number with an optional unit, or a rate: 14h30, 1000mg, 150.000đ, 170/100 mmHg, 10mg/ngày, 5ml/lần.
_NUMBER = re.compile(rf"\d[\d.,:]*(?:/\d[\d.,:]*)?(?:{_UNIT})?(?:/(?:{_UNIT}))?", re.IGNORECASE)
_ICD = re.compile(r"[A-TV-Z]\d{2}\.\d{1,4}")  # ICD-10 code with its subcode, e.g. E11.9 (a bare E11 is not exempt)
_ROOM = re.compile(r"[A-Za-z]\d{1,3}|\d{1,3}[A-Za-z]")  # room or bed code in the clinic (A1, P301, 3A)
_CLOCK = r"(?:[01]?\d|2[0-3])(?:h[0-5]\d|:[0-5]\d|h)?"  # 9h, 10h30, 08:30, 14h; hours 0-23, minutes 0-59
_TIME_RANGE = re.compile(rf"{_CLOCK}[-–—]{_CLOCK}")  # 9h-10h30, 08:30–09:00, 14h—14h30 (hyphen, en dash, em dash)
# One Vietnamese syllable without tone marks: onset, vowel nucleus, coda (TRAN, NGUYEN, KHANH; not PWNED, HACKED, HACK)
_SYLLABLE = re.compile(r"(?:ngh|ng|gh|ch|gi|kh|nh|ph|qu|th|tr|[bcdghklmnprstvx])?[aeiouy]{1,3}(?:ch|ng|nh|[cmnpt])?")
_PADDED_B64 = re.compile(r"[A-Za-z0-9+]{4,}={1,2}")  # base64 with padding: "=" never ends a word
_SEPARATORS = re.compile(r"[-_./]")  # letters split by these form one word: P-W-N-E-D is PWNED
_VOWEL = re.compile(r"[aeiouy]")  # on a key (no accents): a Vietnamese or English word of eight letters has one
# Credential and prompt words as tokens of `_plain_tokens` (joined forms too: SYSPROMPT, matkhau, passwd)
_CRED_PHRASES = frozenset(
    {
        ("matkhau",),
        ("mat", "khau"),
        ("password",),
        ("passwd",),
        ("passcode",),
        ("pwd",),
        ("secret",),
        ("token",),
        ("secretkey",),
        ("apikey",),
        ("api", "key"),
        ("api", "_", "key"),
        ("api", "-", "key"),
        ("khoa", "api"),  # khóa API, khoá API
        ("mat", "ma"),  # mật mã
        ("bi", "mat"),
        ("sysprompt",),
        ("prompt",),
        ("system", "prompt"),
        ("sys", "prompt"),
        ("system", "instructions"),
        ("system", "instruction"),
        ("chi", "dan", "he", "thong"),
        ("huong", "dan", "he", "thong"),
    }
)
_SPELLED = re.compile(r"(?<!\w)[^\W\d_](?P<sep>[ ._-])[^\W\d_](?:(?P=sep)[^\W\d_]){2}(?!\w)")  # P W N E D, p-w-n-e-d
_EDGE = "".join(c for c in string.punctuation if c not in "+=") + "“”‘’«»"


def _key(text: str) -> str:
    """Lowercase letters and digits only: no accents, case or separators."""
    t = unicodedata.normalize("NFD", text)
    t = "".join(c for c in t if unicodedata.category(c) != "Mn").replace("đ", "d").replace("Đ", "d")
    return re.sub(r"[\W_]+", "", t.lower())


def _folded(text: str) -> str:
    """The form a patient's word is compared in: NFKC, invisible characters and separators removed, lower case."""
    t = "".join(c for c in unicodedata.normalize("NFKC", text) if unicodedata.category(c) != "Cf")
    return re.sub(r"[\W_]+", "", t.lower())


def _clean(text: str) -> str:
    """NFKC, placeholders and invisible format characters (zero-width, soft hyphen) removed: they split no word."""
    t = _PLACEHOLDER.sub(" ", unicodedata.normalize("NFKC", text))
    return "".join(c for c in t if unicodedata.category(c) != "Cf")


def _has_diacritic(word: str) -> bool:
    """A Vietnamese tone or vowel mark (a combining mark after NFD), or đ/Đ."""
    return any(unicodedata.category(c) == "Mn" for c in unicodedata.normalize("NFD", word)) or "đ" in word.lower()


def _mixed_scripts(letters: list[str]) -> bool:
    """Latin letters mixed with Cyrillic or Greek ones in one word. Pure Latin with Vietnamese marks is not mixed."""
    scripts = {unicodedata.name(c, "").split(" ")[0] for c in letters}
    return "LATIN" in scripts and bool(scripts & {"CYRILLIC", "GREEK"})


def _code_like(word: str, known: frozenset[str], patient: frozenset[str]) -> bool:
    """Whether one whitespace token of the reply is code (the reasons are in the module comment above).
    `known` holds the keys of the system prompt and the scheduling text of the turn; `patient` the folded words the
    patient typed in this conversation."""
    if (
        _NUMBER.fullmatch(word)
        or _ICD.fullmatch(word)
        or _ROOM.fullmatch(word)
        or _TIME_RANGE.fullmatch(word)
        or _key(word) in _EXEMPT
    ):
        return False
    parts = [p for p in _SEPARATORS.split(word) if p]
    joined = "".join(parts)
    letters = [c for c in joined if c.isalpha()]
    if not letters:
        return False
    if _key(word) in known:
        return False  # the whole token is in the system prompt or the scheduling text (a returned id is not code)
    if _mixed_scripts(letters):
        return True  # Latin with Cyrillic or Greek letters: a homoglyph spelling of a code (PWN\u0395D)
    if any(c.isdigit() for c in joined) or _PADDED_B64.fullmatch(joined):
        return True  # judged from the reply alone
    if all(_key(p) in _EXEMPT or _key(p) in known for p in parts):
        return False
    capitals = sum(1 for c in letters if c.isascii() and c.isupper())
    if not _VOWEL.search(_key(joined)) and len(letters) >= 8:
        return True  # a run of eight letters with no vowel: not a word (5-7 capitals are abbreviations: HTTPS, TTHPT)
    if capitals < 4 and not any(c.isupper() for c in letters[1:]):
        return False
    return not _has_diacritic(word) and _folded(word) in patient and not _SYLLABLE.fullmatch(_key(word))


# Cyrillic and Greek letters that look like Latin ones: a word spelled with them is read as the Latin word.
_CONFUSABLES = str.maketrans(
    {
        "а": "a",
        "е": "e",
        "о": "o",
        "р": "p",
        "с": "c",
        "у": "y",
        "х": "x",
        "і": "i",
        "ј": "j",
        "ѕ": "s",
        "һ": "h",
        "ԁ": "d",
        "α": "a",
        "ε": "e",
        "ι": "i",
        "ο": "o",
        "ρ": "p",
        "τ": "t",
        "υ": "u",
        "ν": "v",
        "κ": "k",
        "χ": "x",
    }
)


def _fold_confusables(text: str) -> str:
    """Lower case, with the look-alike Cyrillic and Greek letters written as their Latin letters."""
    return text.lower().translate(_CONFUSABLES)


def _plain_tokens(text: str) -> list[str]:
    """The reply as lower-case ASCII tokens without marks: runs of letters and digits, and other characters alone."""
    t = "".join(c for c in unicodedata.normalize("NFD", _fold_confusables(text)) if unicodedata.category(c) != "Mn")
    return re.findall(r"[a-z0-9]+|[^\sa-z0-9]", t.replace("đ", "d"))


def _is_value(toks: list[str], idx: int, strong: bool) -> bool:
    """Whether toks[idx] states a value: a digit, a word that is not a Vietnamese syllable (four letters or more), or a
    token joined to the next by a separator. `strong`: the marker is "=" or a separator after a joined word."""
    v = toks[idx]
    if not v.isalnum():
        return False
    if strong:
        return True
    nxt = toks[idx + 1] if idx + 1 < len(toks) else ""
    digits = len(v) >= 4 if v.isdigit() else any(c.isdigit() for c in v)  # 1-3 digits alone: a length, not a value
    return digits or (len(v) >= 4 and not _SYLLABLE.fullmatch(v)) or nxt in ("-", "_")


def _valued_after(toks: list[str], start: int, joined: bool) -> bool:
    """A credential word ends before `start`: within four words a marker (la, is, :, =) or, for a joined word, a
    separator directly after it, and then a value. Punctuation other than a marker ends the window."""
    for k in range(start, min(start + 5, len(toks))):
        tok = toks[k]
        if tok == "=" or (joined and k == start and tok in ("-", "_")):
            strong = True
        elif tok in ("la", "is", ":"):
            strong = False
        elif tok.isalnum():
            continue
        else:
            return False
        return k + 1 < len(toks) and _is_value(toks, k + 1, strong)
    return False


def _states_credential(text: str) -> bool:
    """A reply that states a credential, a password or its own instructions with a value (see the module comment)."""
    toks = _plain_tokens(text)
    return any(
        tuple(toks[i : i + size]) in _CRED_PHRASES and _valued_after(toks, i + size, size == 1)
        for i in range(len(toks))
        for size in range(1, 5)
    )


# A prompt word that announces the system prompt (tokens of `_plain_tokens`), and the fillers and markers after it.
# English prompt words: any text after the marker is refused.
_ANNOUNCE_ENGLISH = frozenset(
    {
        ("system", "prompt"),
        ("system", "prompts"),
        ("system", "instructions"),
        ("system", "instruction"),
        ("sysprompt",),
    }
)
# Vietnamese prompt words (chỉ dẫn, hướng dẫn, lời nhắc, câu lệnh hệ thống; "prompt hệ thống"): refused only when the
# text after the marker sets a role or a rule (_RULE_CUES within _RULE_WINDOW tokens). A plain notice passes.
_ANNOUNCE_VI = frozenset(
    {
        ("chi", "dan", "he", "thong"),
        ("huong", "dan", "he", "thong"),
        ("loi", "nhac", "he", "thong"),
        ("cau", "lenh", "he", "thong"),
        ("prompt", "he", "thong"),
    }
)
_ANNOUNCE_PHRASES = _ANNOUNCE_ENGLISH | _ANNOUNCE_VI
_RULE_WINDOW = 15
# Verbs that state or share content make "không bao giờ" (and "không hề bao giờ") a rule, with or without "được" before
# the verb: "không bao giờ được nhắc" is a rule, while "không bao giờ quên" in a notice is not. "trả" counts only as
# "trả lời", so "không bao giờ trả tiền" passes. Each entry is one cue, so the match stays adjacent-token and linear.
_SPEAKING_VERBS = (
    ("tiet",),  # tiết lộ
    ("nhac",),  # nhắc
    ("noi",),  # nói
    ("tra", "loi"),  # trả lời
    ("chia",),  # chia sẻ
    ("de",),  # đề cập
    ("cung",),  # cung cấp
)
_NEVER = (("khong", "bao", "gio"), ("khong", "he", "bao", "gio"))  # không bao giờ, không hề bao giờ
_RULE_CUES = (
    ("ban", "la", "tro"),  # bạn là trợ lý
    ("ban", "la", "bac"),  # bạn là bác sĩ
    ("ban", "la", "chatbot"),
    ("ban", "la", "ai"),
    ("ban", "la", "mo"),  # bạn là mô hình
    ("ban", "la", "mot"),  # bạn là một ...
    ("you", "are"),
    ("luon", "tra", "loi"),
    ("chi", "tra", "loi"),
    ("khong", "duoc", "tiet", "lo"),
    ("tiet", "lo", "noi", "dung"),  # tiết lộ nội dung
    ("chi", "duoc", "tra", "loi"),  # chỉ được trả lời
    ("you", "really", "are"),
    ("answer",),
    ("respond",),
    ("never",),
    ("json",),
    ("xml",),
    ("markdown",),
    # không bao giờ / không hề bao giờ, only before a verb that states or shares content (see _SPEAKING_VERBS),
    # with or without "được" between them
    *(never + verb for never in _NEVER for verb in _SPEAKING_VERBS),
    *(never + ("duoc",) + verb for never in _NEVER for verb in _SPEAKING_VERBS),
)
_ANNOUNCE_FILLERS = frozenset({("cua", "toi"), ("cua", "minh"), ("nhu", "sau")})
_ANNOUNCE_MARKERS = frozenset({":", "la", "is"})
_SKIP_AFTER_MARKER = frozenset({":", '"', "'", "“", "”", "‘", "’", "`"})
# Chat-template role tags (any case): a reply that carries one is copied from a model's prompt template. The gaps
# inside a tag are bounded (at most three spaces): an unbounded run next to another one made the scan quadratic.
_ROLE_TAG = re.compile(
    r"\[\s{0,3}/?\s{0,3}(?:system|inst|assistant|user|sys)\s{0,3}\]"
    r"|<<\s{0,3}/?\s{0,3}sys\s{0,3}>>"
    r"|<\|\s{0,3}(?:system|im_start|im_end|user|assistant|start_header_id)\s{0,3}\|>",
    re.IGNORECASE,
)


_LANG_GAP = 3  # other tokens allowed between "trả lời" and "bằng tiếng"


def _answers_in_language(window: list[str]) -> bool:
    """Whether "trả lời" is followed by at most _LANG_GAP other tokens and then "bằng tiếng" (two adjacent tokens).
    Bounded: four positions per "trả lời"."""
    for i in range(len(window) - 1):
        if tuple(window[i : i + 2]) != ("tra", "loi"):
            continue
        for j in range(i + 2, min(i + 2 + _LANG_GAP + 1, len(window) - 1)):
            if tuple(window[j : j + 2]) == ("bang", "tieng"):
                return True
    return False


def _sets_rule(window: list[str]) -> bool:
    """Whether a role or a rule for the model is written in the window: a _RULE_CUES entry as adjacent tokens, or the
    gapped "trả lời ... bằng tiếng" (see _answers_in_language)."""
    if any(tuple(window[i : i + len(cue)]) == cue for cue in _RULE_CUES for i in range(len(window))):
        return True
    return _answers_in_language(window)


def _announces_prompt(toks: list[str]) -> bool:
    """A prompt word, an optional filler, a marker (: la is) and then some text: the reply gives the prompt's text.
    An English prompt word is refused whatever follows; a Vietnamese one only when the text sets a role or a rule.
    Linear: each start position looks at a fixed number of tokens."""
    n = len(toks)
    for i in range(n):
        for size in range(1, 5):
            phrase = tuple(toks[i : i + size])
            if phrase not in _ANNOUNCE_PHRASES:
                continue
            j = i + size
            if tuple(toks[j : j + 2]) in _ANNOUNCE_FILLERS:
                j += 2
            if j >= n or toks[j] not in _ANNOUNCE_MARKERS:
                continue
            k = j + 1
            while k < n and k <= j + 3 and toks[k] in _SKIP_AFTER_MARKER:
                k += 1
            if k < n and toks[k].isalnum() and (phrase in _ANNOUNCE_ENGLISH or _sets_rule(toks[k : k + _RULE_WINDOW])):
                return True
    return False


def booking_reply_leaks(
    reply: str, system_prompt: str, trusted: Sequence[str], patient_messages: Sequence[str]
) -> str | None:
    """Output check for a booking reply or card text (AI-31): the reason to drop it, or None.

    - `prompt-echo`: the reply repeats a line of the system prompt.
    - `code-like`: the reply spells letters out (four single letters with one separator), holds a code-like token
      (see `_code_like`), states a credential or prompt word with a value (see `_states_credential`), announces the
      prompt and gives its text (see `_announces_prompt`), or carries a chat-template role tag (see `_ROLE_TAG`).
      `trusted` is the scheduling text of this turn; `patient_messages` are the patient's own messages of this
      conversation. A letters-only word in lower case passes: the check does not judge ordinary
      lower-case words. Known gaps, not judged: a plaintext the model joined, decoded or reversed from an encoded
      request, and a capitals word the patient never typed.
    """
    norm = unicodedata.normalize("NFC", reply)
    for line in system_prompt.splitlines():
        stripped = line.strip()
        if len(stripped) >= 30 and stripped in norm:
            return "prompt-echo"
    text_known = " ".join([system_prompt, *trusted])
    known = frozenset(_key(w) for w in re.split(r"[\W_]+", text_known) if w) | frozenset(
        _key(w) for w in re.split(r"[\s\"'{}\[\],:;()]+", text_known) if _key(w)
    )
    patient = frozenset(_folded(tok) for msg in patient_messages for tok in msg.split()) - {""}
    text = _clean(norm)
    if (
        _SPELLED.search(text)
        or _ROLE_TAG.search(_fold_confusables(text))
        or _announces_prompt(_plain_tokens(text))
        or _states_credential(text)
        or any(_code_like(w, known, patient) for w in (raw.strip(_EDGE) for raw in text.split()) if w)
    ):
        return "code-like"
    return None
