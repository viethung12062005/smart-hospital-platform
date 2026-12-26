"""Find Vietnamese full names that carry no label, in assistant questions and passages (AIP-14).

A name is a common family name followed by one to four capitalised Vietnamese syllables. There is no model and no name
dictionary, so this is a heuristic: a miss is sent as written, and a false hit is only masked and restored. A name has a
bounded length, so the time is linear in the length of the text.
"""

import re
import unicodedata
from collections.abc import Sequence

from shp_ai.extraction.names import _CLINICAL_TERMS, _LEADING_CLINICAL_TERMS, _UNACCENTED_STATE_RE, _fold
from shp_platform.pii import _name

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

# Whole clinical phrases that open like a name. Unlike a two-word opening above, they stand whatever follows them.
_COMPLETE_PHRASES = (
    "tràn dịch màng phổi, tràn dịch màng tim, tràn dịch màng bụng, tràn dịch ổ bụng, tràn dịch khớp gối, "
    "tràn dịch khớp vai, tràn khí màng phổi, tràn khí dưới da, ngộ độc thực phẩm, ngộ độc thuốc, ngộ độc rượu, "
    "ngộ độc cấp, ngộ độc hóa chất, "
    "phản ứng sau tiêm, phản ứng phản vệ, phản ứng dị ứng, phản ứng thuốc, phản ứng phụ, phản ứng truyền máu, "
    "dinh dưỡng tĩnh mạch, dinh dưỡng đường uống, dinh dưỡng qua ống, phân loại bệnh, phân công trực, "
    "phân công nhiệm vụ, vô trùng dụng cụ, vô khuẩn dụng cụ, đình chỉ thai nghén, hoàng đản sơ sinh, "
    "nồng độ thuốc, nồng độ oxy, nồng độ cồn, đường lây truyền, đường tiêm tĩnh mạch, đường tiêm bắp, "
    "ngộ độc thức ăn, phản ứng có hại, tràn khí trung thất, đăng ký khám"
)


def _phrases(listed: str) -> tuple[frozenset[str], frozenset[str]]:
    """The phrases as written, and without accents."""
    accented = frozenset(unicodedata.normalize("NFC", p) for p in listed.split(", "))
    return accented, frozenset(_fold(p) for p in accented)


_NEVER, _MAYBE = _phrases(_NEVER_NAMES), _phrases(_MAYBE_NAMES)
_NEVER_3, _MAYBE_3 = _phrases(_NEVER_LONG), _phrases(_MAYBE_LONG)
_COMPLETE = _phrases(_COMPLETE_PHRASES)
_LONGEST_PHRASE = max(len(p.split()) for p in _COMPLETE[0])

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
    *("dai hoc", "hoc y", "truong", "phong kham", "trung tam", "cau", "cong vien", "giai thuong"),
)
# The same words with their accents. "cho" (chợ, market) is left out above: without accents it reads as "for".
_PLACE_ACCENTED: frozenset[str] = frozenset(
    (
        *("bệnh viện", "bv", "đường", "phố", "ngõ", "hẻm", "phường", "xã", "quận", "huyện"),
        *("thị trấn", "thị xã", "đại học", "học y", "trường", "phòng khám", "trung tâm"),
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
# The clinical phrases of the labelled-name rule, less those that are also names ("Trung Tâm", "Dương Tính").
_NAME_LIKE_TERMS = frozenset({"trung tâm", "dương tính", "bình thường"})
_CAPS_CLINICAL_RE = re.compile(
    rf"(?:{'|'.join(t for t in (*_CLINICAL_TERMS, *_LEADING_CLINICAL_TERMS) if t not in _NAME_LIKE_TERMS)})(?!\w)"
)
# Symptoms and diagnoses of two words or more: one given name before them is enough. Without accents, those that read as
# given names are left out ("Tiểu Dương", "Đậu Hồng", "Ung Thư", "Chấn Thương").
_SYMPTOMS = (
    "đau ngực, đau bụng, đau đầu, đau lưng, đau họng, đau khớp, viêm phổi, viêm gan, viêm ruột, viêm họng, "
    "viêm khớp, viêm da, viêm thận, viêm dạ dày, viêm phế quản, khó thở, suy tim, suy thận, suy gan, suy hô hấp, "
    "ho khan, ho ra máu, sốt cao, sốt xuất huyết, co giật, chóng mặt, buồn nôn, tiêu chảy, tăng huyết áp, "
    "đái tháo đường, tiểu đường, nhồi máu, đột quỵ, hen phế quản, gãy xương, chấn thương, dị ứng, xuất huyết, "
    "ung thư, hôn mê, hội chẩn"
).split(", ")
_NAME_LIKE_PLAIN = frozenset({"tieu duong", "dau hong", "ung thu", "chan thuong"})
_SYMPTOM_RE = re.compile(rf"(?:{'|'.join(_SYMPTOMS)})(?!\w)")
_PLAIN_SYMPTOM_RE = re.compile(rf"(?:{'|'.join(p for p in map(_fold, _SYMPTOMS) if p not in _NAME_LIKE_PLAIN)})(?!\w)")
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
    words = before.casefold().split()[-4:]
    # "đa khoa" is also a specialty: it names a place only after one ("bệnh viện đa khoa")
    if _fold(" ".join(words[-2:])) == "da khoa":
        words = words[:-2]
    words = words[-2:]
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


def _is_ordinary_phrase(words: list[str], *, cut: bool) -> bool:
    if len(words) >= 3 and (_listed(words[:3], _NEVER_3) or _listed(words[:4], _NEVER_3)):
        return True
    if len(words) == 3 and _listed(words, _MAYBE_3):
        return True
    # two words cut off before a symptom are a person who has it ("HÀ NAM ĐAU NGỰC")
    return _listed(words[:2], _NEVER) or (len(words) == 2 and not cut and _listed(words, _MAYBE))


def _is_name(text: str, start: int, words: list[str], *, all_caps_line: bool = False, cut: bool = False) -> bool:
    """`cut`: the words stop only because a clinical phrase follows them."""
    surname = words[0].casefold()
    given = len(words) - 1
    if not given or _is_ordinary_phrase(words, cut=cut) or _after_place(text, start):
        return False
    if surname in _DISTINCT:
        return True
    # "SỐT CAO CO GIẬT": a word-like family name straight before a clinical word is that word's neighbour, not a name
    if all_caps_line and surname in _WORDLIKE and _starts_clinical(words[1:]):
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


def _starts_clinical(words: list[str]) -> bool:
    """Whether a known clinical phrase of two words or more opens `words`, which follow at least one given name.
    A single word is too often a given name ("Nữ", "Sốt", "Liệt"), so it stays part of the name."""
    text = " ".join(words).casefold()
    if (_PLAIN_SYMPTOM_RE if text.isascii() else _SYMPTOM_RE).match(text):
        return True
    found = _CAPS_CLINICAL_RE.match(text)
    if found is not None:
        return " " in found[0]
    state = _UNACCENTED_STATE_RE.match(_fold(text))
    if state is None or state[0].split()[0] in _NAME_LIKE_STATES:
        return False
    if not text.isascii() and state[0] in _NAME_LIKE_PLAIN:
        return False
    return " " in state[0] or state[0] == "khong"  # "không" is no name


def _run_all_caps(text: str, tokens: list[re.Match[str]], i: int) -> bool:
    """Whether the local run starting at `tokens[i]` opens with two uppercase words on the same line."""
    return (
        tokens[i].group().isupper()
        and i + 1 < len(tokens)
        and _GAP.fullmatch(text, tokens[i].end(), tokens[i + 1].start()) is not None
        and tokens[i + 1].group().isupper()
    )


def _known_spans(text: str, known: Sequence[str]) -> list[tuple[int, int]]:
    """Non-overlapping spans matched by known names, longest name first; returned in text order."""
    spans: list[tuple[int, int]] = []
    taken = bytearray(len(text))  # one flag per character, so an overlap check costs the length of the match
    for value in sorted({v.strip() for v in known if v and len(v.strip()) >= 2}, key=len, reverse=True):
        parsed = _name(value)
        if parsed is None:
            continue
        for match in parsed.pattern.finditer(text):
            if not parsed.matches(match.group(0)):
                continue
            start, end = match.start(), match.end()
            if taken.find(1, start, end) >= 0:
                continue
            taken[start:end] = b"\x01" * (end - start)
            spans.append((start, end))
    return sorted(spans)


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


def _phrase_at(text: str, tokens: list[re.Match[str]], j: int, most: int = 3) -> list[str]:
    """Up to `most` words on one line from `tokens[j]`: three is the longest clinical phrase looked for after a name."""
    end = j + 1
    while end < min(j + most, len(tokens)) and _GAP.fullmatch(text, tokens[end - 1].end(), tokens[end].start()):
        end += 1
    return [t.group() for t in tokens[j:end]]


def _complete_phrase_length(words: list[str]) -> int:
    """The number of words of the complete clinical phrase that opens `words`, 0 if none does."""
    return next((n for n in range(len(words), 2, -1) if _listed(words[:n], _COMPLETE)), 0)


def _extract_segment(text: str, found: dict[str, None]) -> None:
    tokens = list(_WORD.finditer(text))
    surnames = _DISTINCT | _WORDLIKE | _DISTINCT_PLAIN | _PLAIN_OTHER
    i = 0
    while i < len(tokens):
        first = tokens[i]
        if first.group().casefold() not in surnames or not _capitalised(first.group()):
            i += 1
            continue
        all_caps = _run_all_caps(text, tokens, i)
        phrase = _complete_phrase_length(_phrase_at(text, tokens, i, _LONGEST_PHRASE))
        if phrase:
            i += phrase
            continue
        j = i + 1
        cut = False
        while j < len(tokens) and j - i <= _MAX_GIVEN and _follows(text, tokens[j - 1], tokens[j]):
            # in capitals a symptom looks like a syllable of the name
            if all_caps and j - i >= 2 and _starts_clinical(_phrase_at(text, tokens, j)):
                cut = True
                break
            j += 1
        if _is_name(text, first.start(), [t.group() for t in tokens[i:j]], all_caps_line=all_caps, cut=cut):
            found[" ".join(t.group() for t in tokens[i:j])] = None
            i = j
        else:
            i += 1


def extract_full_names(text: str, known: Sequence[str] = ()) -> tuple[str, ...]:
    """Return the distinct full names written in `text`, in NFC, never overlapping `known` names."""
    text = unicodedata.normalize("NFC", text)
    text, _offsets = _strip_cf_with_map(text)
    found: dict[str, None] = {}
    if not known:
        _extract_segment(text, found)
        return tuple(found)
    pos = 0
    for start, end in _known_spans(text, known):
        if start > pos:
            _extract_segment(text[pos:start], found)
        pos = end
    if pos < len(text):
        _extract_segment(text[pos:], found)
    return tuple(found)
