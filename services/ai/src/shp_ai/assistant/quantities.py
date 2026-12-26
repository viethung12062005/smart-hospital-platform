"""Whole quantities of a text (AI-34, #1101): number or range, unit and denominator, as one comparable token.

Nothing is computed or converted. A token keeps the spelling of its number, so a number that can be read in two ways
(`1.000`, `1 500`) equals only the same spelling. When in doubt whether a neighbour belongs to the number (a range, a
product, spaced thousands), it does: a longer token can only cause a rejection. A multiplication or division sign
whose right side cannot be read marks the token as incomplete: it equals only the same spelling. One pass over the text.
"""

import re
import unicodedata

_FRAC = r"½⅓⅔¼¾⅕⅖⅗⅘⅙⅚⅛⅜⅝⅞"
_DIGIT = rf"[\d{_FRAC}]"
_LETTER = rf"[^\W\d_²³{_FRAC}]"
_NUMBER = re.compile(rf"{_DIGIT}+(?:[.,·⋅]{_DIGIT}+)*")
_UNITS = (
    r"mg|mcg|µg|μg|microgam|microgram|miligam|milligram|gam|gram|g|kg|ml|mililít|mililit|lít|lit|l|ui|iu|đơn\s+vị|đv"
    r"|%|phần\s+trăm|mmol|µmol|μmol|umol|meq|mmhg|mm|cm|mét|pa|(?:°|độ)\s*(?:celsius|fahrenheit|c|f)|°|độ|viên|nang|ống|gói|giọt|liều|lần|vòng"
    r"|giây|phút|giờ|ngày|tuần|tháng|năm|tuổi"
)
# a denominator is "[number or range] word", or such terms in brackets: /kg, /5 ml, /1 500 ml, /12-24 giờ, /(kg·ngày)
_RANGE = r"[-‐‑‒–—―−~]|đến|tới|to"
_AMOUNT = rf"{_DIGIT}+(?:[.,]{_DIGIT}+)?(?:\s\d{{3}}(?!\d))*"
_TERM = rf"(?:{_AMOUNT}(?:\s*(?:{_RANGE})\s*{_AMOUNT})?\s*)?{_LETTER}+[23²³]?"
# a letter x separates two terms only between spaces: otherwise it is part of a word
_GROUP = rf"\(\s*{_TERM}(?:(?:\s*[/×*·⋅.]\s*|\s+x\s+){_TERM})*\s*\)"
# "mg mỗi kg" is /kg
_PER_KG = r"(?:trên\s+(?:mỗi\s+)?|mỗi\s+)(?=kg(?![^\W\d_]))"
_UNIT = re.compile(
    rf"\s*(?P<open>[(\[]\s*)?({_UNITS})(?!(?!x(?![^\W\d_]))[^\W\d_{_FRAC}])"  # "5mgx2" and "5mgx 2" are products
    rf"((?:\s*(?:/(?:\s*{_PER_KG})?|{_PER_KG})\s*(?:{_GROUP}|{_TERM}))*)"
    r"(?(open)(?:\s*[)\]])?)",  # "5 (mg)"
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
    # a bare degree is Celsius, never Fahrenheit
    "°": "°c",
    "độ": "°c",
    **{
        f"{sign}{gap}{scale}": f"°{scale[0]}"
        for sign in ("°", "độ")
        for gap in ("", " ")
        for scale in ("c", "f", "celsius", "fahrenheit")
    },
}
_KINDS = (
    {"mg", "mcg", "µg", "g", "kg"},
    {"ml", "l"},
    {"giây", "phút", "giờ", "ngày", "tuần", "tháng", "năm"},
    {"°c", "°f"},
)
# between two numbers of one quantity; after a number without a unit a line may break before the sign, unless the
# sign is a list bullet ("- ", "* ")
_JOIN = re.compile(rf"\s*({_RANGE}|[x×*·⋅÷/+±])\s*", re.IGNORECASE)
# after a unit a range goes on, and so does a product or a quotient; at the start of a line "- " and "* " are bullets,
# a typographic dash or a dash glued to its number is not
_AFTER_UNIT = re.compile(
    r"\s*(đến|tới|to|[×÷/x·⋅])\s*|\s*([‐‑‒–—―−~])\s*|\s*(-)|[^\S\n]*([-*])\s*",
    re.IGNORECASE,
)
# a product or quotient sign with no number after it: the quantity cannot be read completely. Markdown emphasis is not
# told apart from a multiplication, because a multiplier can be emphasised too (`5 mg *hai lần*`)
_OPEN_SIGN = re.compile(
    rf"(?:\s*(?:[×÷/·⋅]|x(?![^\W\d_]))|[^\S\n]*\*(?=[^\S\n]*[\w(\[/×÷·⋅]))(?!\s*{_DIGIT})",
    re.IGNORECASE,
)
# a number of these is a count, not the end of a range: "5 mg - 1 tablet daily"
_COUNTED = re.compile(r"\s*(?:tablets?|capsules?|pills?|times?|doses?|drops?|puffs?)(?![^\W\d_])")
# a character glued to a denominator that is already complete ("/kg½", "/m²h"), or a fraction glued to a unit
_GLUED = re.compile(rf"{_DIGIT}|[²³]|{_LETTER}")
# a divisor whose unit is not a known one: "5 mg/1 ½h"
_WORD_NEXT = re.compile(rf"\s*{_LETTER}")
# after a quantity that cannot be read, the rest of its expression is no evidence for another quantity
_EXPRESSION_END = re.compile(r"[\n;]|\.\s|\Z")
# an expression that goes on in the next line
_NEXT_LINE_SIGN = re.compile(r"\n\s*(?:[×÷/·⋅]|x(?![^\W\d_]))")
# a minus sign: glued to the number and not to a word before it
_MINUS = re.compile(r"(?:^|[\s(\[:,;=<>≤≥])[-‐‑‒–—―−]")
_SCALE = ("x", "/", "÷", "·", "⋅")  # joiners that stay in the token when no unit follows
# fullwidth digits and punctuation, division signs and degree signs, each as its usual character
_SAME_CHAR = str.maketrans(
    {**{chr(c): chr(c - 0xFEE0) for c in range(0xFF01, 0xFF5F)}, "∕": "/", "⁄": "/", "º": "°", "℃": "°c", "℉": "°f"}
)
# neither a middle dot that starts a list item (unless it wraps after a digit, or "· 200" has no unit)
# nor the "X" of "X-quang" or "X-ray" is a multiplication sign
_DOT_BULLET = re.compile(
    r"^(?<!\d\n)(?<!\d \n)(?<!\d  \n)[^\S\n]*[·⋅][^\S\n]++"
    r"(?![\d.,]++(?:[^\S\n]\d{3}(?!\d))*+(?:/\d++)?+[^\S\n]*+(?![^\W\d_]|[°%‐‑‒–-]))",
    re.MULTILINE,
)
_X_RAY = re.compile(r"(?<!\w)x[^\S\n]*+[-‐‑‒–]?+[^\S\n]*+(?=(?:quang|rays?)(?!\w))")
_HIDDEN_IN_NUMBER = re.compile(r"(?<=[\d.,])[\u00ad\u200b-\u200f\u2060-\u2064\ufeff]+(?=[\d.,])")


def _prepare(text: str) -> str:
    t = unicodedata.normalize("NFC", text).translate(_SAME_CHAR).lower()
    t = re.sub(r"[\"“”'‘’`]|\*\*", "", t)  # quotes and Markdown bold
    t = re.sub(r"(?<!\w)_+|(?<!_)_+(?!\w)", "", t)  # Markdown emphasis: "_5 mg_/kg"
    t = _HIDDEN_IN_NUMBER.sub("", t)  # "2,<zero width>5" is 2,5, not 5
    t = _DOT_BULLET.sub("- ", t)
    t = _X_RAY.sub("x", t)
    return "".join(" " if unicodedata.category(c) == "Cf" else c for c in t)


def _denominator(text: str) -> str:
    """One spelling: "/ lít" is "/l", "trên mỗi kg" is "/kg", "/0,5 l" is "/0.5l"; "1 500" keeps its space."""
    text = re.sub(r"(?:/ ?)?(?:trên (?:mỗi )?|mỗi )(?=kg)", "/", " ".join(text.split()))
    text = re.sub(r" (?!\d{3}(?!\d))|(?<!\d) ", "", re.sub(r"[‐‑‒–—―−]", "-", text))
    text = re.sub(r"(?<![\d.,])(\d+),(\d{1,2})(?![\d.,])", r"\1.\2", text)
    return re.sub(r"[^\W\d_]+", lambda m: _SAME_UNIT.get(m[0], m[0]), text)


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
    if m is None or ("\n" in gap[: m.start(1)] and re.match(r"[-*]\s", gap[m.start(1) :])):  # a list bullet
        return None
    sign = m[1]
    if re.fullmatch(_RANGE, sign):
        return "-"
    return "x" if sign in "x×*" else sign


class _Unreadable(str):
    """A quantity that cannot be read or compared safely; it equals no other token."""

    __slots__ = ()

    def __eq__(self, other: object) -> bool:
        return False

    def __ne__(self, other: object) -> bool:
        return True

    def __hash__(self) -> int:
        return object.__hash__(self)


def _spelled(text: str, end: int) -> str | None:
    """The sign after `end` and the rest of its line, without citation numbers.

    None if that exceeds 200 characters or the expression goes on in the next line.
    """
    # a bounded slice keeps many open signs linear; the line may break before and after the sign
    m = re.match(r"\s*(?:[^\w\s]\s*)?[^\n]*", text[end : end + 201])
    rest = m[0] if m else ""
    if len(rest) > 200 or _NEXT_LINE_SIGN.match(text, end + len(rest)):
        return None
    return " ".join(re.sub(r"\[[\d, ]*\]", "", rest).split()).rstrip(" .,;:!?")


def _token(parts: list[tuple[str, str, str]]) -> str:
    """(joiner, number, unit) parts as one string; "5 mg - 10 mg" is written like "5-10 mg"."""
    units = [u for _, _, u in parts if u]
    same = parts[-1][2] and len(set(units)) == 1 and all(j in ("", "-", " ") for j, _, _ in parts)
    return "".join(j + n + ("" if same and i < len(parts) - 1 else u) for i, (j, n, u) in enumerate(parts))


def quantities(text: str) -> set[str]:
    text = _prepare(text)
    found: set[str] = set()
    parts: list[tuple[str, str, str]] = []  # the quantity being read
    end = 0  # end of the last number with its unit
    name = False
    incomplete: str | None = ""
    measured = divides = False  # the quantity has a unit before its last number; it has a division sign

    def flush() -> None:
        nonlocal incomplete, measured, divides
        if any(unit for _, _, unit in parts):
            # numbers after the last unit are not part of the quantity, except factors, divisors and the end of a range
            last_unit = max(i for i, (_, _, unit) in enumerate(parts) if unit)
            if not any(j == "-" or j in _SCALE for j, _, _ in parts[last_unit + 1 :]):
                del parts[last_unit + 1 :]
            token = _token(parts)
            found.add(_Unreadable(token + "?") if incomplete is None else token + incomplete)
        parts.clear()
        incomplete = ""
        measured = divides = False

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
            word = " ".join(unit_match[2].split())
            unit = _SAME_UNIT.get(word, word) + _denominator(unit_match[3])
        joiner = None
        if parts:
            _, previous, previous_unit = parts[-1]
            if previous_unit:  # "5 mg - 10 mg", "5 mg × 3"
                after = _AFTER_UNIT.fullmatch(text[end:start])
                sign = after and after[after.lastindex or 0]
                if sign and re.fullmatch(_RANGE, sign):
                    if _same_kind(previous_unit, unit) if unit else not _COUNTED.match(text, m.end()):
                        joiner = "-"
                elif sign and (not name or hyphenated):
                    joiner = "x" if sign in "x×*" else sign
            elif not name or hyphenated:
                # a minus sign does not stop thousands or a fraction: "-1 500", "-1 ½"
                joiner = _joiner(text, end, start, number, previous.lstrip("-"), parts[-1][0] == " ")
        if joiner is None:
            flush()
            if start > end and _MINUS.fullmatch(text, max(start - 2, 0), start):
                number = "-" + number
        name = hyphenated or _in_a_name(text, start)
        end = unit_match.end() if unit_match else m.end()
        # one or two decimals cannot be thousands: "7,0" is "7.0" (main's own dose check still compares the text)
        if re.fullmatch(r"\d+,\d{1,2}", number):
            number = number.replace(",", ".")
        measured = measured or bool(parts and parts[-1][2])
        divides = divides or joiner in ("/", "÷")
        divisor = measured and divides
        parts.append((joiner or "", number, unit))
        if unit_match and (unit_match[3] or divisor or text[end : end + 1] in _FRAC) and _GLUED.match(text, end):
            incomplete = None
            if rest_end := _EXPRESSION_END.search(text, end):
                end = rest_end.start()
        elif incomplete is not None and (
            _OPEN_SIGN.match(text, end) or (divisor and not unit and _WORD_NEXT.match(text, end))
        ):
            rest = _spelled(text, end)
            incomplete = None if rest is None else "?" + rest
    flush()
    return found
