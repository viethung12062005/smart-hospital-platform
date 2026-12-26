"""Find Vietnamese full names that carry no label, in assistant questions and passages (AIP-14).

A name is a common family name followed by one to four capitalised Vietnamese syllables. There is no model and no name
dictionary, so this is a heuristic: a miss is sent as written, and a false hit is only masked and restored. One pass
over the words, so linear in the length of the text.
"""

import re
import unicodedata

from shp_ai.extraction.names import _fold

# Family names that are rarely an ordinary word: one following syllable is enough.
_DISTINCT: frozenset[str] = frozenset(
    "nguyễn trần lê phạm hoàng huỳnh vũ võ đặng bùi đỗ ngô đinh trịnh đoàn phan trương phùng".split()
)
_DISTINCT_PLAIN: frozenset[str] = frozenset("nguyen tran pham hoang huynh bui ngo trinh phan".split())
# Family names that are also ordinary words ("Từ", "Cao", "Mai"): with one following syllable they do not count at the
# start of a sentence, where every word is capitalised.
_WORDLIKE: frozenset[str] = frozenset(
    "dương lý đào mai lương vương châu hồ lâm tạ tô hà cao lưu tăng kiều triệu tống từ chu nghiêm mạc thạch kim ninh "
    "khuất lục doãn phí đàm cù giang thân quách thái la đồng tôn hứa quan vi nông lò bạch âu tiêu diệp khúc".split()
)
# Without accents these read as other words ("Do not", "Ho ra máu", "Le"), so two following syllables are needed.
_PLAIN_OTHER: frozenset[str] = frozenset(
    "le vu vo dang do dinh doan duong truong ly dao mai luong phung vuong chau ho ha cao luu ta to lam".split()
)

# Phrases that open with the letters of a family name, compared without accents: the first two or three words.
_NOT_NAMES: frozenset[str] = frozenset(
    {
        *("ho so", "lam sang", "dao tao", "trieu chung", "tieu chay", "tieu duong", "vi khuan", "vi sinh"),
        *("dong y", "kim tiem", "cao huyet", "cao dang", "ly do", "ly lich", "tu choi", "tu van", "tang huyet"),
        *("duong tinh", "duong huyet", "duong dung", "bach cau", "quan sat", "quan ly", "than nhan", "than nhiet"),
        *("doan thanh", "doan the", "luong thuc", "ha noi", "ha long", "ha tinh", "ha giang", "ha nam", "thai lan"),
        *("thai nguyen", "thai binh", "thai nhi", "thai san", "le tan", "le phi", "vo trung", "vo khuan", "dang ky"),
        *("tu du", "bach mai", "dinh duong", "dinh chi", "hoang dan", "tran dich", "tran khi", "phan ung"),
        *("phan loai", "phan cong", "ngo doc", "vu khi", "chu y", "chu ky", "chau a", "chau au", "giang vien"),
        *("la gi", "to chuc", "to trinh", "ta chay", "mac benh", "phi ton", "luu y", "tong hop", "tong dai"),
        *("cao tuoi", "kim loai", "nong do", "lo trinh", "duong lay", "duong tiem", "duong uong", "ly lam"),
    }
)
_NOT_NAMES_3: frozenset[str] = frozenset({"ho chi minh"})
# Words that end a name: they are no part of one. ("anh" and "mai" are omitted because they are common given names.)
_STOP: frozenset[str] = (
    frozenset(
        "bệnh viện phòng khoa thứ và của tại là có không được các những cho với khi nếu này ngày giờ sđt "
        "tôi mình bạn họ nó đi áp sọ về đã đang sẽ".split()
    )
    - {"khoa"}  # "Khoa" is a common given name
)
# The words before a street, a hospital, a school or an administrative unit named after a person, without accents.
# "tinh" (tỉnh, province) is left out: without accents it matches "dương tính" (positive).
_PLACE_BEFORE: tuple[str, ...] = (
    *("benh vien", "bv", "duong", "pho", "ngo", "hem", "phuong", "xa", "quan", "huyen", "thi tran", "thi xa"),
    *("dai hoc", "hoc y", "truong", "da khoa", "phong kham", "trung tam", "cau", "cong vien", "giai thuong", "di qua"),
)
# The same words with their accents. "cho" (chợ, market) is left out above: without accents it reads as "for".
_PLACE_ACCENTED: frozenset[str] = frozenset(
    (
        *("bệnh viện", "bv", "đường", "phố", "ngõ", "hẻm", "phường", "xã", "quận", "huyện", "tỉnh"),
        *("thị trấn", "thị xã", "đại học", "học y", "trường", "đa khoa", "phòng khám", "trung tâm"),
        *("cầu", "chợ", "công viên", "giải thưởng", "đi qua"),
    )
)
# Context words before a word-like family name that mark a drug or department rather than a person.
_WORDLIKE_BEFORE_PLAIN: frozenset[str] = frozenset(("uong", "thuoc", "khoa", "chuyen khoa"))
_WORDLIKE_BEFORE_ACCENTED: frozenset[str] = frozenset(("uống", "thuốc", "khoa", "chuyên khoa"))
# Locative prepositions before a word-like family name: block only a single following syllable (Hồ Tây, Hà Đông).
_LOCATIVE_BEFORE_PLAIN: frozenset[str] = frozenset(("tai", "den", "o", "qua"))
_LOCATIVE_BEFORE_ACCENTED: frozenset[str] = frozenset(("tại", "đến", "ở", "qua"))
# Titles that introduce a person even when the title ends with "khoa".
_HEAD_ROLE_PLAIN: frozenset[str] = frozenset(("truong khoa", "pho khoa"))
_HEAD_ROLE_ACCENTED: frozenset[str] = frozenset(("trưởng khoa", "phó khoa"))
# All-caps heading lead words that share a word-like family name.
_HEADING_SURNAMES: frozenset[str] = frozenset(("tăng", "tang"))

_WORD = re.compile(r"[^\W\d_]+(?:['’][^\W\d_]+)?")
_SYLLABLE = re.compile(r"(?:ngh|ng|nh|ch|gh|gi|kh|ph|th|tr|qu|[bcdghklmnpqrstvx])?[aeiouy]{1,3}(?:ch|ng|nh|[cmnpt])?")
_GAP = re.compile(r"[^\S\r\n]+")
_SENTENCE_END = re.compile(r"(?:^|[.!?…:;|\n\r#>*\-•\"“(\[])[^\S\r\n]*$")
_STREET_NUMBER = re.compile(r"\b(?:số|so)\s+\d{1,4}[a-z]?(?:/\d+)*\s*,?\s*$", re.IGNORECASE)
_MAX_GIVEN = 4


def _capitalised(word: str) -> bool:
    return word[0].isupper() and (word[1:].islower() or word[1:].isupper() or not word[1:])


def _is_syllable(word: str) -> bool:
    return _capitalised(word) and word.casefold() not in _STOP and _SYLLABLE.fullmatch(_fold(word)) is not None


def _after_place(text: str, start: int) -> bool:
    before = text[max(0, start - 40) : start]
    if _STREET_NUMBER.search(before):
        return True
    before = before.rstrip()
    words = before.casefold().split()[-2:]
    tails = {" ".join(words[-n:]) for n in (1, 2) if words}
    if before.isascii():
        return not tails.isdisjoint(_PLACE_BEFORE)
    return not tails.isdisjoint(_PLACE_ACCENTED)


def _after_wordlike_context(text: str, start: int, given: int) -> bool:
    before = text[max(0, start - 40) : start].rstrip()
    words = before.casefold().split()[-2:]
    if not words:
        return False
    tails = {" ".join(words[-n:]) for n in (1, 2)}
    if before.isascii():
        if not tails.isdisjoint(_HEAD_ROLE_PLAIN):
            return False
        if not tails.isdisjoint(_WORDLIKE_BEFORE_PLAIN):
            return True
        return given == 1 and not tails.isdisjoint(_LOCATIVE_BEFORE_PLAIN)
    if not tails.isdisjoint(_HEAD_ROLE_ACCENTED):
        return False
    if not tails.isdisjoint(_WORDLIKE_BEFORE_ACCENTED):
        return True
    return given == 1 and not tails.isdisjoint(_LOCATIVE_BEFORE_ACCENTED)


def _is_name(text: str, start: int, words: list[str], *, all_caps_line: bool = False) -> bool:
    surname = words[0].casefold()
    given = len(words) - 1
    if not given or _fold(f"{words[0]} {words[1]}") in _NOT_NAMES or _after_place(text, start):
        return False
    if given >= 2 and _fold(f"{words[0]} {words[1]} {words[2]}") in _NOT_NAMES_3:
        return False
    if surname in _DISTINCT:
        return True
    if all_caps_line:
        if surname in _HEADING_SURNAMES:
            return False
        if surname in _WORDLIKE:
            return (given >= 1 and _fold(words[1]) in {"thi", "van"}) or 2 <= given <= 3
        if all(w.isascii() for w in words):
            if surname in _DISTINCT_PLAIN:
                return True
            return surname in _PLAIN_OTHER and ((given >= 1 and _fold(words[1]) in {"thi", "van"}) or 2 <= given <= 3)
        return False
    if surname in _WORDLIKE:
        if _after_wordlike_context(text, start, given):
            return False
        return given >= 2 or _SENTENCE_END.search(text[max(0, start - 8) : start]) is None
    if not all(w.isascii() for w in words):
        return False
    return surname in _DISTINCT_PLAIN or (surname in _PLAIN_OTHER and given >= 2)


def _line_all_caps(text: str) -> list[tuple[int, bool]]:
    """Map each line start offset to whether that line has no lowercase letters."""
    lines: list[tuple[int, bool]] = []
    pos = 0
    for line in text.splitlines(keepends=True):
        has_upper = any(c.isupper() for c in line)
        has_lower = any(c.islower() for c in line)
        lines.append((pos, has_upper and not has_lower))
        pos += len(line)
    return lines


def _strip_cf_with_map(text: str) -> tuple[str, list[int]]:
    """Remove format (zero-width) characters while tracking original character offsets."""
    if not any(unicodedata.category(c) == "Cf" for c in text):
        return text, []
    chars: list[str] = []
    offsets: list[int] = []
    for idx, ch in enumerate(text):
        if unicodedata.category(ch) != "Cf":
            chars.append(ch)
            offsets.append(idx)
    return "".join(chars), offsets


def extract_full_names(text: str) -> tuple[str, ...]:
    """Return the distinct full names written in `text`, in NFC."""
    text = unicodedata.normalize("NFC", text)
    text, _offsets = _strip_cf_with_map(text)
    tokens = list(_WORD.finditer(text))
    surnames = _DISTINCT | _WORDLIKE | _DISTINCT_PLAIN | _PLAIN_OTHER
    line_caps = _line_all_caps(text)
    line_idx = 0
    found: dict[str, None] = {}
    i = 0
    while i < len(tokens):
        first = tokens[i]
        if first.group().casefold() not in surnames or not _capitalised(first.group()):
            i += 1
            continue
        while line_idx + 1 < len(line_caps) and line_caps[line_idx + 1][0] <= first.start():
            line_idx += 1
        j = i + 1
        while (
            j < len(tokens)
            and j - i <= _MAX_GIVEN
            and _GAP.fullmatch(text, tokens[j - 1].end(), tokens[j].start())
            and _is_syllable(tokens[j].group())
        ):
            j += 1
        all_caps = bool(line_caps) and line_caps[line_idx][1]
        if _is_name(text, first.start(), [t.group() for t in tokens[i:j]], all_caps_line=all_caps):
            found[" ".join(t.group() for t in tokens[i:j])] = None
            i = j
        else:
            i += 1
    return tuple(found)
