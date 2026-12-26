"""Whole quantities of a text (AI-34, #1101): number or range, unit and denominator, as one comparable token.

Nothing is computed or converted. A token keeps the spelling of its number, so a number that can be read in two ways
(`1.000`, `1 500`) equals only the same spelling. When in doubt whether a neighbour belongs to the number (a range, a
product, spaced thousands), it does: a longer token can only cause a rejection. One pass over the text.
"""

import re
import unicodedata

_DIGIT = r"[\d½⅓⅔¼¾⅕⅖⅗⅘⅙⅚⅛⅜⅝⅞]"
_NUMBER = re.compile(rf"{_DIGIT}+(?:[.,·⋅]{_DIGIT}+)*")
_UNITS = (
    r"mg|mcg|µg|μg|microgam|microgram|miligam|milligram|gam|gram|g|kg|ml|mililít|mililit|lít|lit|l|ui|iu|đơn\s+vị|đv"
    r"|%|phần\s+trăm|mmol|µmol|μmol|umol|meq|mmhg|mm|cm|mét|pa|°\s?c|°|độ|viên|nang|ống|gói|giọt|liều|lần|vòng"
    r"|giây|phút|giờ|ngày|tuần|tháng|năm|tuổi"
)
_UNIT = re.compile(
    rf"\s*({_UNITS})(?![^\W\d_])"
    # denominators: /kg, /ngày, /5 ml, /kg/ngày, /m2; "mg mỗi kg" is /kg
    rf"((?:\s*(?:[/⁄∕]|(?:trên\s+(?:mỗi\s+)?|mỗi\s+)(?=kg(?![^\W\d_])))\s*"
    rf"(?:{_DIGIT}+(?:[.,]{_DIGIT}+)?\s*)?[^\W\d_]+[23²³]?)*)",
    re.IGNORECASE,
)
# other spellings of the same unit
_SAME_UNIT = {
    "gam": "g",
    "gram": "g",
    "miligam": "mg",
    "milligram": "mg",
    "microgam": "µg",
    "microgram": "µg",
    "μg": "µg",
    "lít": "l",
    "lit": "l",
    "mililít": "ml",
    "mililit": "ml",
    "phần trăm": "%",
    "μmol": "µmol",
    "đv": "đơn vị",
    "°": "độ",
    "°c": "độ",
    "° c": "độ",
}
_KINDS = ({"mg", "mcg", "µg", "g", "kg"}, {"ml", "l"}, {"giây", "phút", "giờ", "ngày", "tuần", "tháng", "năm"})
_RANGE = r"[-‐‑‒–—―−~]|đến|tới|to"
# between two numbers of one quantity; a line may break after the sign, not before it (a "- " there is a list bullet)
_JOIN = re.compile(rf"[^\S\n]*({_RANGE}|[x×*]|[/⁄∕+±])\s*", re.IGNORECASE)
_RANGE_JOIN = re.compile(rf"[^\S\n]*(?:{_RANGE})\s*", re.IGNORECASE)
_HIDDEN_IN_NUMBER = re.compile(r"(?<=[\d.,])[\u00ad\u200b-\u200f\u2060-\u2064\ufeff]+(?=[\d.,])")


def _prepare(text: str) -> str:
    t = unicodedata.normalize("NFC", text).lower()
    t = re.sub(r"[\"“”'‘’`]", "", t)
    t = _HIDDEN_IN_NUMBER.sub("", t)  # "2,<zero width>5" is 2,5, not 5
    return "".join(" " if unicodedata.category(c) == "Cf" else c for c in t)


def _denominator(text: str) -> str:
    """ "/ kg" and "trên mỗi kg" are both "/kg"."""
    text = re.sub(r"(?:trên|mỗi)+(?=kg)", "/", re.sub(r"\s", "", text))
    return re.sub(r"/{2,}", "/", text)


def _same_kind(a: str, b: str) -> bool:
    """A range can go on from `a` to `b`: "500 mg - 1 g" is one, "5 mg - 1 lần" is not."""
    a, b = a.split("/")[0], b.split("/")[0]
    return a == b or any(a in kind and b in kind for kind in _KINDS)


def _in_a_name(text: str, start: int) -> bool:
    """The digits belong to a word: K2, B1, CoQ-10. A leading x is a multiplication sign."""
    if start and text[start - 1] == "-":
        start -= 1
    return start > 0 and text[start - 1].isalpha() and text[start - 1] != "x"


def _joiner(text: str, gap_start: int, start: int, number: str, previous: str, spaced: bool) -> str | None:
    """How `number` continues the number before it, or None. `spaced`: `previous` is itself a thousands group."""
    gap = text[gap_start:start]
    if not gap or gap.isspace():
        thousands = re.fullmatch(r"\d{3}(?:[.,]\d+)?", number) and (
            re.fullmatch(r"\d{3}" if spaced else r"[1-9]\d{0,2}", previous)
        )
        fraction = not number[0].isdecimal() or (
            number.isdecimal() and re.match(r"[/⁄]\d", text[start + len(number) : start + len(number) + 2])
        )
        return " " if gap and (thousands or (fraction and previous.isdecimal())) else None
    if previous == "0" and gap.strip() in (".", ","):  # "0, 5" may be a mistyped 0,5
        return gap.strip()
    m = _JOIN.fullmatch(gap)
    if m is None:
        return None
    sign = m[1]
    if re.fullmatch(_RANGE, sign):
        return "-"
    return "x" if sign in "x×*" else sign


def _token(parts: list[tuple[str, str, str]]) -> str:
    """(joiner, number, unit) parts as one string; "5 mg - 10 mg" is written like "5-10 mg"."""
    units = [u for _, _, u in parts if u]
    same = len(set(units)) == 1 and all(j in ("", "-", " ") for j, _, _ in parts)
    return "".join(j + n + ("" if same and i < len(parts) - 1 else u) for i, (j, n, u) in enumerate(parts))


def quantities(text: str) -> set[str]:
    text = _prepare(text)
    found: set[str] = set()
    parts: list[tuple[str, str, str]] = []  # the quantity being read
    end = 0  # end of the last number with its unit
    name = False

    def flush() -> None:
        while parts and not parts[-1][2]:  # numbers after the last unit are not part of the quantity
            parts.pop()
        if parts:
            found.add(_token(parts))
        parts.clear()

    for m in _NUMBER.finditer(text):
        start = m.start()
        if start < end:  # inside a denominator
            continue
        while start > end and text[start - 1] in ".,":  # ",5" and "...50" are not "5" and "50"
            start -= 1
        number = text[start : m.end()]
        hyphenated = name and text[end:start] == "-"
        unit_match = _UNIT.match(text, m.end())
        unit = ""
        if unit_match:
            word = " ".join(unit_match[1].split())
            unit = _SAME_UNIT.get(word, word) + _denominator(unit_match[2])
        joiner = None
        if parts:
            _, previous, previous_unit = parts[-1]
            if previous_unit:  # after a unit only a range goes on: "5 mg - 10 mg"
                if _RANGE_JOIN.fullmatch(text[end:start]) and (not unit or _same_kind(previous_unit, unit)):
                    joiner = "-"
            elif not name or hyphenated:
                joiner = _joiner(text, end, start, number, previous, parts[-1][0] == " ")
        if joiner is None:
            flush()
        name = hyphenated or _in_a_name(text, start)
        end = unit_match.end() if unit_match else m.end()
        # one or two decimals cannot be thousands: "7,0" is "7.0" (main's own dose check still compares the text)
        if re.fullmatch(r"\d+,\d{1,2}", number):
            number = number.replace(",", ".")
        parts.append((joiner or "", number, unit))
    flush()
    return found
