"""Redact PII before sending text to an LLM outside Azure (PY-06, NFR-SEC8).

Replace sensitive values with fake tokens ([PHONE_1], [PERSON_1] ...) and keep a reverse map to restore the answer.
Matched by pattern: email, Vietnamese phone numbers, CCCD/CMND, health-insurance card numbers, UUIDs (record ids),
dates.
Names and addresses cannot be matched by pattern, so the caller MUST pass the known values from the record (`known`).
Known limits, sent unmasked: names nobody passed (a relative or another person mentioned in free text, a name typed by
a doctor, an unlabelled name in OCR text) and a part of a passed name ("chị Hoà" for "Nguyễn Thị Hoà").
The reverse map lives only in request memory; it is not logged or stored in a DB.
"""

import json
import re
import unicodedata
from collections.abc import Callable, Iterable, Mapping, Sequence
from dataclasses import dataclass, field
from typing import Any

# Credentials that must never reach a log (mask_pii only): "Bearer <token>" in any case, and a bare JWT (its header
# always starts with "eyJ"). Possessive quantifiers and the lookbehind keep the match linear on long input.
_SECRET_PATTERNS: list[tuple[str, re.Pattern[str]]] = [
    ("BEARER", re.compile(r"(?i)\bBearer[ \t]++[A-Za-z0-9._~+/-]+=*")),
    ("JWT", re.compile(r"(?<![A-Za-z0-9_-])eyJ[A-Za-z0-9_-]*+\.[A-Za-z0-9_-]+\.[A-Za-z0-9_-]*+")),
]

# Order matters: longer/specific patterns first so shorter ones do not cut them off.
_PATTERNS: list[tuple[str, re.Pattern[str]]] = [
    # the whole local part is masked ("o'brien", "user%tag", "nguyễn"); a domain label ends in a word character, so a
    # dash or dot after the address stays out of the match; the lookbehind starts a match only where a run begins
    # (\b would retry at every dot and go quadratic); possessive quantifiers stop the domain from backtracking
    ("EMAIL", re.compile(r"(?<![\w.+'%-])[\w.+'%-]+@\w++(?:-++\w++)*+(?:\.\w++(?:-++\w++)*+)++\b")),
    ("ID", re.compile(r"\b[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}\b")),
    # Health-insurance card: a real card is 2 letters + 13 digits; the synthetic spec uses TEST + 11 digits
    # (docs/00-synthetic-data.md §3), so both shapes are matched.
    ("INSURANCE", re.compile(r"\b(?:[A-Z]{2}\d{13}|TEST\d{11})\b")),
    # CCCD 12 digits, CMND 9 digits; also written in groups (4-4-4 or 3-3-3-3 for CCCD) with one kind of separator
    # (space, dot or dash), not part of a longer run of numbers (CLN-32 found "0000 8506 7890" passing).
    # A 12-digit CCCD starts with 0, so a grouped form must start with 0: clinical text is sent to the LLM, and
    # "120 130 140" (three readings) or "123.456.789 đ" must not be redacted. The Java log converter uses the same
    # rule; the 3-3-3 form of a 9-digit CMND is not matched in either language.
    (
        "NATIONAL_ID",
        re.compile(
            r"(?<!\d)(?:\d{12}|\d{9})(?!\d)"
            r"|(?<!\d)(?<!\d[ .-])(?:0\d{3}([ .-])\d{4}\1\d{4}"
            r"|0\d{2}([ .-])\d{3}\2\d{3}\2\d{3})(?!\d)(?![ .-]\d)"
        ),
    ),
    ("PHONE", re.compile(r"(?<![\w+])(?:\+?84|0)(?:[\s.-]?\d){9}(?!\d)")),
    ("DATE", re.compile(r"\b(?:\d{1,2}[/-]\d{1,2}[/-]\d{4}|\d{4}-\d{2}-\d{2})\b")),
]


@dataclass
class Redaction:
    text: str
    reverse: dict[str, str] = field(repr=False)  # token -> original value; repr=False so it never leaks into logs

    def restore(self, output: str, json_text: bool = False) -> str:
        """Restore tokens in the LLM's answer (unknown tokens invented by the model are left as is).

        `json_text`: `output` is JSON source and the tokens stand inside its strings, so the values are escaped (a name
        wrapped over two lines contains a line break, which JSON does not allow unescaped)."""
        for token in sorted(self.reverse, key=len, reverse=True):
            value = self.reverse[token]
            output = output.replace(token, json.dumps(value, ensure_ascii=False)[1:-1] if json_text else value)
        return output


class StreamRestorer:
    """Restore tokens in an answer that arrives in chunks (provider streaming).

    A token such as ``[PHONE_1]`` can be split across chunks (``"[PHO"`` + ``"NE_1]"``), so the tail of the text
    that could still grow into a known token is held back until the next chunk decides it. `feed` returns only
    text that is safe to show; `flush` returns whatever is still held when the stream ends.
    The redactions are applied in the same order as the non-streaming path, so both paths restore identically.
    `json_text`: see `Redaction.restore`.
    """

    def __init__(self, redactions: Sequence[Redaction], json_text: bool = False) -> None:
        self._redactions = list(redactions)
        self._json_text = json_text
        self._tokens = sorted({t for r in self._redactions for t in r.reverse})
        self._max = max((len(t) for t in self._tokens), default=0)
        self._held = ""

    def _restore(self, text: str) -> str:
        for r in self._redactions:
            text = r.restore(text, self._json_text)
        return text

    def feed(self, chunk: str) -> str:
        buf = self._held + chunk
        hold = 0
        for k in range(min(len(buf), self._max - 1), 0, -1):  # longest tail that is a proper prefix of a token
            tail = buf[-k:]
            if any(t.startswith(tail) for t in self._tokens):
                hold = k
                break
        self._held = buf[len(buf) - hold :] if hold else ""
        return self._restore(buf[: len(buf) - hold])

    def flush(self) -> str:
        out, self._held = self._restore(self._held), ""
        return out


# Person names. Vietnamese names are typed with and without accents, in any case and with either tone position
# (Hoà/Hòa), so the letters are matched without their marks and `_same_name` then rejects accidental matches.
_MARKS = "\u0300-\u036f"
_SEPARATOR = r"(?:[\s._\-'\u2019\u200b]|&\#x27;)"
_TITLE = re.compile(r"^(?:(?:PGS|GS|ThS|TS|BSCK\w*|BS|CK\w*|\u0110D|DS|KTV|Dr|Mrs|Mr|Ms)(?:\.\s*|\s+))+", re.IGNORECASE)
_SUFFIX = re.compile(r"\s*(\([^()]*\))$")  # "Nguyễn Văn An (test)": the marker of synthetic records
_SYLLABLE = re.compile(rf"(?:[^\W_][{_MARKS}]*)+")


def _fold(text: str) -> str:
    """Lower case without accents (đ becomes d)."""
    decomposed = unicodedata.normalize("NFD", text.casefold()).replace("đ", "d")
    return "".join(c for c in decomposed if not unicodedata.combining(c))


def _letter_classes() -> dict[str, str]:
    out: dict[str, str] = {}
    for code in (*range(0xC0, 0x250), *range(0x1E00, 0x1F00)):  # Latin letters with diacritics
        base = _fold(chr(code))
        if len(base) == 1 and base.isascii() and base.isalpha():
            out[base] = out.get(base, base + base.upper()) + chr(code)
    return out


_LETTERS = _letter_classes()


def _spelling(text: str) -> list[str]:
    """Letters and marks without their order, so both tone positions of one syllable compare equal."""
    return sorted(unicodedata.normalize("NFD", text))


def _plain_d(text: str) -> str:
    return text.casefold().replace("đ", "d")


@dataclass(frozen=True)
class _Name:
    pattern: re.Pattern[str]
    syllables: tuple[str, ...]

    def matches(self, written: str) -> bool:
        """A name of three or more syllables is distinctive enough whatever its accents. With two, each syllable must
        carry the right accents or none ("độ bình" in "nồng độ bình thường" is not Đỗ Bình); đ and the other accents
        may be typed independently ("Đo Binh", "Dỗ Bình"), but then only capitalised, because "đo bình thường" is
        ordinary text. A single syllable is usually also a common word, so it must be written like the name, in either
        tone position."""
        if len(self.syllables) >= 3:
            return True
        parts = _SYLLABLE.findall(written.replace("&#x27;", "'"))[: len(self.syllables)]
        if len(self.syllables) == 1:
            return _spelling(parts[0]) == _spelling(self.syllables[0])
        pairs = list(zip(parts, self.syllables, strict=True))
        if all(_spelling(p.casefold()) == _spelling(s.casefold()) or p.casefold() == _fold(s) for p, s in pairs):
            return True
        return all(
            p[0].isupper() and (_spelling(_plain_d(p)) == _spelling(_plain_d(s)) or _plain_d(p) == _fold(s))
            for p, s in pairs
        )


def _name(value: str) -> _Name | None:
    value = unicodedata.normalize("NFC", value).strip()
    suffix = _SUFFIX.search(value)
    tail = rf"(?:\s*{re.escape(suffix.group(1))})?" if suffix else ""
    core = _SUFFIX.sub("", value)
    syllables = tuple(_SYLLABLE.findall(_TITLE.sub("", core)))
    if sum(map(len, syllables)) < 2:
        return None

    def letters(syllable: str) -> str:
        return "".join(
            f"[{_LETTERS[c]}][{_MARKS}]*" if c in _LETTERS else re.escape(c) + f"[{_MARKS}]*" for c in _fold(syllable)
        )

    few = "{0,3}" if len(syllables) >= 3 else "{1,3}"
    between = rf"(?:{_SEPARATOR}{few}|\s{{4,40}})"  # OCR and line wraps leave wide gaps
    body = between.join(letters(s) for s in syllables)
    # a whole name only: not inside a longer word
    pattern = rf"(?<![^\W_])(?<![{_MARKS}]){body}(?![^\W_]|[{_MARKS}]){tail}"
    return _Name(re.compile(pattern, re.IGNORECASE), syllables)


_ID = dict(_PATTERNS)["ID"]
_PLACEHOLDER = re.compile(r"\[\w+_\d+\]")
_JSON_ESCAPE = re.compile(r"\\u([0-9a-fA-F]{4})")


class Redactor:
    """Redacts the texts of one LLM call with one numbering: a token means the same value in every message, so the
    answer restores to the right one.

    `known`: {"PERSON": ["Nguyễn Văn A"], "ADDRESS": ["12 Lê Lợi, Q1"]}. PERSON values match as whole names in any
    Vietnamese spelling, without the title ("BS."). Each spelling gets its own token and is restored as it was written,
    so a verbatim quote stays verbatim.

    A text may already contain what looks like a token ("[PERSON_1]" typed by a user or written in a document). It is no
    token of this call: `reserve` every text before the first `redact`, so that its number is not given out.
    """

    def __init__(self, known: Mapping[str, Iterable[str]] | None = None) -> None:
        self._names: list[_Name] = []
        self._values: list[tuple[str, str]] = []
        for kind, values in (known or {}).items():
            for value in sorted({v.strip() for v in values if v and len(v.strip()) >= 2}, key=len, reverse=True):
                if kind != "PERSON":
                    self._values.append((kind, value))
                elif (name := _name(value)) is not None:
                    self._names.append(name)
        self._forward: dict[tuple[str, str], str] = {}
        self._counters: dict[str, int] = {}
        self._reserved: set[str] = set()

    def reserve(self, text: str) -> None:
        """Never use the placeholders written in `text` as tokens, nor those that appear when its JSON is decoded."""
        self._reserved.update(_PLACEHOLDER.findall(text))
        if "\\u" in text:
            decoded = _JSON_ESCAPE.sub(lambda m: chr(int(m.group(1), 16)), text)
            self._reserved.update(_PLACEHOLDER.findall(decoded))

    def _token(self, kind: str, value: str) -> str:
        key = (kind, value)
        if key not in self._forward:
            number = self._counters.get(kind, 0) + 1
            while f"[{kind}_{number}]" in self._reserved:
                number += 1
            self._counters[kind] = number
            self._forward[key] = f"[{kind}_{number}]"
        return self._forward[key]

    def _replacer(self, kind: str, fixed: str | None = None) -> Callable[[re.Match[str]], str]:
        return lambda m: self._token(kind, fixed if fixed is not None else m.group(0))

    def _name_replacer(self, name: _Name) -> Callable[[re.Match[str]], str]:
        return lambda m: self._token("PERSON", m.group(0)) if name.matches(m.group(0)) else m.group(0)

    def redact(self, text: str) -> Redaction:
        self.reserve(text)
        return self._redaction(self._mask(text))

    def redact_json(self, text: str) -> Redaction:
        """Redact the strings of a JSON text (tool call arguments). Record ids (UUIDs) stay: the backend made them and
        the model must read them back intact. A text that is not JSON is redacted as plain text."""
        self.reserve(text)
        try:
            data = json.loads(text)
        except ValueError:
            return self._redaction(self._mask_keeping_ids(text))
        masked = self._mask_json(data)
        # unchanged content is sent exactly as the model wrote it
        return self._redaction(text if masked == data else json.dumps(masked, ensure_ascii=False))

    def _mask_json(self, value: Any) -> Any:
        if isinstance(value, str):
            return self._mask_keeping_ids(value)
        if isinstance(value, list):
            return [self._mask_json(v) for v in value]
        if isinstance(value, dict):
            return {self._mask_keeping_ids(k): self._mask_json(v) for k, v in value.items()}
        if isinstance(value, int) and not isinstance(value, bool):  # an ID or phone number written as a number
            masked = self._mask(str(value))
            return value if masked == str(value) else masked
        return value

    def _mask_keeping_ids(self, text: str) -> str:
        out, end = [], 0
        for m in _ID.finditer(text):
            out += [self._mask(text[end : m.start()]), m.group(0)]
            end = m.end()
        return "".join([*out, self._mask(text[end:])])

    def _redaction(self, out: str) -> Redaction:
        return Redaction(out, {token: value for (_, value), token in self._forward.items() if token in out})

    def _mask(self, text: str) -> str:
        out = text
        for kind, value in self._values:
            out = re.sub(re.escape(value), self._replacer(kind, value), out, flags=re.IGNORECASE)
        for kind, pattern in _PATTERNS:
            if kind == "EMAIL":  # before the names: an address may contain one
                out = pattern.sub(self._replacer(kind), out)
        for name in self._names:
            out = name.pattern.sub(self._name_replacer(name), out)
        for kind, pattern in _PATTERNS:
            if kind != "EMAIL":
                out = pattern.sub(self._replacer(kind), out)
        return out


def redact(text: str, known: Mapping[str, Iterable[str]] | None = None) -> Redaction:
    """Redact one text on its own; see `Redactor`. The same value always yields the same token."""
    return Redactor(known).redact(text)


def contains_pii(text: str) -> bool:
    """Quick check (tests, output guardrail): whether any PII pattern remains."""
    return any(p.search(text) for _, p in _PATTERNS)


_REDACTED = "[REDACTED]"


def mask_pii(text: str) -> str:
    """Mask PII in a log message with the common token ``[REDACTED]`` (no restore, no data kind).

    Mirrors Java ``PiiMaskingConverter`` (shp-service-defaults): same patterns, same order, same token.
    Names and addresses cannot be caught by patterns, so they must still be kept out of logs at the source.
    """
    out = text
    for _, pattern in (*_SECRET_PATTERNS, *_PATTERNS):
        out = pattern.sub(_REDACTED, out)
    return out
