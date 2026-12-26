"""Find Vietnamese full names that carry no label, in assistant questions and passages (AIP-14).

A name is a common family name followed by one to four capitalised Vietnamese syllables. There is no model and no name
dictionary, so this is a heuristic: a miss is sent as written, and a false hit is only masked and restored. A name has a
bounded length, so the time is linear in the length of the text.
"""

import re
import unicodedata

from shp_ai.extraction.names import _CLINICAL_TERMS, _LEADING_CLINICAL_TERMS, _UNACCENTED_STATE_RE, _fold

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

# Ordinary phrases that open with the letters of a family name, written with their accents. Accented text is compared as
# written ("Phân Công" is not the name "Phan Công"), text without accents against the folded form.
# The first set opens no name, so it stands whatever follows it.
_NEVER_NAMES = (
    "hồ sơ, lâm sàng, đào tạo, triệu chứng, tiêu chảy, tiểu đường, vi khuẩn, vi sinh, đồng ý, đông y, kim tiêm, "
    "cao huyết, cao đẳng, lý do, lý lịch, từ chối, tư vấn, tăng huyết, tăng nhịp, tăng đường, tăng kali, tăng áp, "
    "dương tính, đường huyết, đường dùng, bạch cầu, quan sát, quản lý, thân nhân, thân nhiệt, thai nhi, thai sản, "
    "bạch truật, chu kỳ, châu á, châu âu, tổ chức, lưu ý, lưu đồ, kim loại, kim tiền, cao tuổi, cao ích"
)
# The second set can also open a name ("Đoàn Thanh Tâm"), so it stands only when no further syllable follows.
_MAYBE_NAMES = (
    "đoàn thanh, đoàn thể, lương thực, hà nội, hạ long, hà tĩnh, hà giang, hà nam, hà đông, thái lan, thái nguyên, "
    "thái bình, lễ tân, lệ phí, võ trung, vô trùng, vô khuẩn, đăng ký, từ dũ, bạch mai, dinh dưỡng, đình chỉ, "
    "hoàng đản, hoàng liên, hoàng kỳ, tràn dịch, tràn khí, phản ứng, phân loại, phân công, phan thiết, phan rang, "
    "ngộ độc, vũ khí, chú ý, giảng viên, là gì, tờ trình, tả chảy, mắc bệnh, phí tổn, tổng hợp, tổng đài, cao bằng, "
    "nồng độ, lộ trình, đường lây, đường tiêm, đường uống, đào nhân, hồ tây, lâm đồng, đồng tháp, đồng nai, "
    "ninh bình, ninh thuận"
)
# Three or four words; the city stands only on its own ("Hồ Chí Minh Khang" is a person).
_NEVER_LONG = "hà thủ ô, đồng thành phố, kim ngân hoa, lý lâm sàng, đoàn thanh niên"
_MAYBE_LONG = "hồ chí minh"


def _phrases(listed: str) -> tuple[frozenset[str], frozenset[str]]:
    """The phrases as written, and without accents."""
    accented = frozenset(unicodedata.normalize("NFC", p) for p in listed.split(", "))
    return accented, frozenset(_fold(p) for p in accented)


_NEVER, _MAYBE = _phrases(_NEVER_NAMES), _phrases(_MAYBE_NAMES)
_NEVER_3, _MAYBE_3 = _phrases(_NEVER_LONG), _phrases(_MAYBE_LONG)

# Words that end a name: they are no part of one. ("anh", "mai", "khoa", "áp", "về", "mình", "bạn", "đi", "họ", "sẽ"
# are omitted because they appear as given names.)
_STOP: frozenset[str] = (
    frozenset(
        "bệnh viện phòng khoa thứ và của tại là có không được các những cho với khi nếu này ngày giờ sđt "
        "tôi nó sọ đã đang".split()
    )
    - {"khoa"}  # "Khoa" is a common given name
)
# The words before a street, a hospital, a school or an administrative unit named after a person, without accents.
# "tinh" (tỉnh, province) and "di qua" are omitted: province names are listed explicitly in _NOT_NAMES.
_PLACE_BEFORE: tuple[str, ...] = (
    *("benh vien", "bv", "duong", "pho", "ngo", "hem", "phuong", "xa", "quan", "huyen", "thi tran", "thi xa"),
    *("dai hoc", "hoc y", "truong", "da khoa", "phong kham", "trung tam", "cau", "cong vien", "giai thuong"),
)
# The same words with their accents. "cho" (chợ, market) is left out above: without accents it reads as "for".
_PLACE_ACCENTED: frozenset[str] = frozenset(
    (
        *("bệnh viện", "bv", "đường", "phố", "ngõ", "hẻm", "phường", "xã", "quận", "huyện"),
        *("thị trấn", "thị xã", "đại học", "học y", "trường", "đa khoa", "phòng khám", "trung tâm"),
        *("cầu", "chợ", "công viên", "giải thưởng"),
    )
)

# Place words that are also parts of ordinary words, without accents: after these words they name no place
# ("tiểu đường", "môi trường", "tổ trưởng", "liên quan").
_NOT_PLACE_AFTER: dict[str, frozenset[str]] = {
    "duong": frozenset({"tieu", "thao", "dai", "ha", "tang", "luong"}),
    "truong": frozenset({"moi", "thi", "to", "pho", "khoa", "phong", "ban", "hien"}),
    "quan": frozenset({"lien", "tong"}),
}
# "cầu" is mostly part of another word ("yêu cầu", "nhu cầu"): a bridge only on its own or after one of these.
_BEFORE_BRIDGE: frozenset[str] = frozenset("chan gan qua tai o den tu tren duoi dau ben".split())

_WORD = re.compile(r"[^\W\d_]+(?:['’][^\W\d_]+)?")
_SYLLABLE = re.compile(r"(?:ngh|ng|nh|ch|gh|gi|kh|ph|th|tr|qu|[bcdghklmnpqrstvx])?[aeiouy]{1,3}(?:ch|ng|nh|[cmnpt])?")
_GAP = re.compile(r"[^\S\r\n]+")
_SENTENCE_END = re.compile(r"(?:^|[.!?…:;|\n\r#>*\-•\"“(\[])[^\S\r\n]*$")
_STREET_NUMBER = re.compile(r"\b(?:số|so)\s+\d{1,4}[a-z]?(?:/\d+)*\s*,?\s*$", re.IGNORECASE)
_MAX_GIVEN = 4
# The clinical words of the labelled-name rule, less those that are also names ("Trung Tâm", "Dương Tính", "Khám").
_NAME_LIKE_TERMS = frozenset({"trung tâm", "dương tính", "khám", "bình thường"})
_CAPS_CLINICAL_RE = re.compile(
    rf"(?:{'|'.join(t for t in (*_CLINICAL_TERMS, *_LEADING_CLINICAL_TERMS) if t not in _NAME_LIKE_TERMS)})(?!\w)"
)
# Folded states that read as given names ("Phú Hải", "Đông", "Thái", "Tú", "Sơn").
_NAME_LIKE_STATES = frozenset({"phu", "dong", "thai", "tu", "soi"})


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
    if words:
        last, prior = _fold(words[-1]), words[-2] if len(words) > 1 else ""
        if _fold(prior) in _NOT_PLACE_AFTER.get(last, ()):
            return False
        if last == "cau" and prior[-1:].isalpha() and _fold(prior) not in _BEFORE_BRIDGE:
            return False
    tails = {" ".join(words[-n:]) for n in (1, 2) if words}
    if before.isascii():
        return not tails.isdisjoint(_PLACE_BEFORE)
    return not tails.isdisjoint(_PLACE_ACCENTED)


def _listed(words: list[str], phrases: tuple[frozenset[str], frozenset[str]]) -> bool:
    text = " ".join(words).casefold()
    return text in phrases[text.isascii()]


def _is_ordinary_phrase(words: list[str]) -> bool:
    if len(words) >= 3 and (_listed(words[:3], _NEVER_3) or _listed(words[:4], _NEVER_3)):
        return True
    if len(words) == 3 and _listed(words, _MAYBE_3):
        return True
    return _listed(words[:2], _NEVER) or (len(words) == 2 and _listed(words, _MAYBE))


def _is_name(text: str, start: int, words: list[str], *, all_caps_line: bool = False) -> bool:
    surname = words[0].casefold()
    given = len(words) - 1
    if not given or _is_ordinary_phrase(words) or _after_place(text, start):
        return False
    if surname in _DISTINCT:
        return True
    # "SỐT CAO CO GIẬT": a word-like family name straight before a clinical word is that word's neighbour, not a name
    if all_caps_line and surname in _WORDLIKE and _starts_clinical(words[1:], 1):
        return False
    if all_caps_line:
        if surname in _WORDLIKE:
            return True
        if all(w.isascii() for w in words):
            return surname in _DISTINCT_PLAIN or surname in _PLAIN_OTHER
        return False
    if surname in _WORDLIKE:
        return given >= 2 or _SENTENCE_END.search(text[max(0, start - 8) : start]) is None
    if not all(w.isascii() for w in words):
        return False
    return surname in _DISTINCT_PLAIN or (surname in _PLAIN_OTHER and given >= 2)


def _starts_clinical(words: list[str], given: int) -> bool:
    """Whether a known clinical word or phrase opens `words`, which follow `given` given names. A single word needs two
    given names before it, since it can be a given name itself."""
    text = " ".join(words).casefold()
    found = _CAPS_CLINICAL_RE.match(text)
    if found is None:
        state = _UNACCENTED_STATE_RE.match(_fold(text))
        if state is None or state[0].split()[0] in _NAME_LIKE_STATES:
            return False
        # one folded word is too often a name ("Nhiệm", "Liệt")
        if " " not in state[0] and state[0] not in ("sot", "viem", "khong"):
            return False
        return given >= (1 if " " in state[0] else 2)
    return given >= (1 if " " in found[0] else 2)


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


def _follows(text: str, before: re.Match[str], word: re.Match[str]) -> bool:
    return _GAP.fullmatch(text, before.end(), word.start()) is not None and _is_syllable(word.group())


def _phrase_at(text: str, tokens: list[re.Match[str]], j: int) -> list[str]:
    """Up to three words on one line from `tokens[j]`: the length of the longest clinical phrase looked for."""
    end = j + 1
    while end < min(j + 3, len(tokens)) and _GAP.fullmatch(text, tokens[end - 1].end(), tokens[end].start()):
        end += 1
    return [t.group() for t in tokens[j:end]]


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
        all_caps = bool(line_caps) and line_caps[line_idx][1]
        j = i + 1
        while j < len(tokens) and j - i <= _MAX_GIVEN and _follows(text, tokens[j - 1], tokens[j]):
            # in capitals a symptom looks like a syllable of the name
            if all_caps and j - i >= 2 and _starts_clinical(_phrase_at(text, tokens, j), j - i - 1):
                break
            j += 1
        if _is_name(text, first.start(), [t.group() for t in tokens[i:j]], all_caps_line=all_caps):
            found[" ".join(t.group() for t in tokens[i:j])] = None
            i = j
        else:
            i += 1
    return tuple(found)
