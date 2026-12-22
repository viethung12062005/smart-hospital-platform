"""Extract labelled person names from OCR text before calling an LLM provider (AIP-14).

The extraction worker holds only service tokens and must not gain a new clinical read permission, so names are found
locally from form/table labels in the OCR text and handed to `shp_platform.pii.Redactor` (via `Router.complete(...,
known_pii=...)`) to mask the labelled value and every further occurrence of the same full name.
"""

import re
import unicodedata

# Pure name-field labels never open clinical prose, so even a space-separated value (OCR dropped ':') is safe.
_PURE_NAME_LABEL_SRC = (
    r"(?:"
    r"ho\s+va\s+ten(?:\s+(?:benh\s+nhan|nguoi\s+benh|bn))?"
    r"|ho\s+ten(?:\s+(?:benh\s+nhan|nguoi\s+benh|bn))?"
    r"|ten\s+(?:benh\s+nhan|nguoi\s+benh|bn)"
    r"|patient(?:'s)?\s+name"
    r"|full\s+name"
    r")"
)

# Role/entity labels can start clinical prose ("Bệnh nhân nam 45 tuổi", "Patient presents with ..."), so they require
# an explicit field delimiter (colon, table column, or end-of-line for next-line value).
_ROLE_LABEL_SRC = (
    r"(?:"
    r"benh\s+nhan"
    r"|nguoi\s+benh"
    r"|bn"
    r"|patient"
    r"|bac\s+si(?:\s+(?:xet\s+nghiem|ke\s+don|dieu\s+tri|kham|chi\s+dinh|phu\s+trach|thuc\s+hien|doc\s+ket\s+qua|chuyen))?"
    r"|bs\.?(?:\s+(?:xet\s+nghiem|ke\s+don|dieu\s+tri|kham|chi\s+dinh|phu\s+trach))?"
    r"|nguoi\s+nha(?:\s+(?:benh\s+nhan|nguoi\s+benh|bn))?"
    r"|nguoi\s+than"
    r"|nguoi\s+chuyen"
    r"|(?:(?:attending|ordering|referring)\s+)?(?:doctor|physician)"
    r")"
)

_BILINGUAL_SUFFIX_SRC = r"(?:\s*/\s*(?:full\s+name|patient(?:'s)?\s+name|patient|name|doctor|physician))?"

_ANY_LABEL_SRC = rf"(?:{_PURE_NAME_LABEL_SRC}|{_ROLE_LABEL_SRC}){_BILINGUAL_SUFFIX_SRC}"

_EXACT_LABEL_RE = re.compile(rf"^{_ANY_LABEL_SRC}\s*:?$", re.IGNORECASE)
_COLON_LABEL_RE = re.compile(rf"(?<![a-z0-9]){_ANY_LABEL_SRC}\s*:", re.IGNORECASE)
_PURE_SPACE_LABEL_RE = re.compile(rf"(?<![a-z0-9]){_PURE_NAME_LABEL_SRC}{_BILINGUAL_SUFFIX_SRC}\s+", re.IGNORECASE)
_BS_DOT_RE = re.compile(r"(?<![a-z0-9])bs\.\s+", re.IGNORECASE)

_INLINE_FIELD_RE = re.compile(
    r"\s+(?:"
    r"tuoi|gioi(?:\s+tinh)?|nam\s+sinh|ngay\s+sinh|ma\s+bn|mrn|dob|age|sex|gender"
    r"|sdt|dien\s+thoai|phone|dia\s+chi|address|khoa|phong|chan\s+doan|ngay|date|bhyt|cccd|cmnd"
    r")\s*:",
    re.IGNORECASE,
)

_SYNTHETIC_SUFFIX_RE = re.compile(r"\s*(\((?:giả\s+lập|gia\s+lap|test|synthetic)\))\s*$", re.IGNORECASE)

_LEADING_TITLE_RE = re.compile(
    r"^(?:(?:PGS|GS|ThS|TS|BSCK\w*|BS|CK\w*|ĐD|DS|KTV|Dr|Mrs|Mr|Ms|Ông|Bà|Anh|Chị|Cháu|Bé)(?:\.\s*|\s+))+",
    re.IGNORECASE,
)

_DISALLOWED_CHARS_RE = re.compile(r"[0-9%/^=<>+μµ°*@#]")
_WORD_RE = re.compile(r"[^\W\d_]+(?:[-'’][^\W\d_]+)*")
_TABLE_SEP_RE = re.compile(r"^[\s|:\-]+$")

# Folded single words that never appear in a real/synthetic person name and signal clinical/unit/prose text.
_BLOCKED_WORDS: frozenset[str] = frozenset(
    {
        "glucose",
        "hba1c",
        "hemoglobin",
        "creatinine",
        "creatinin",
        "cholesterol",
        "triglyceride",
        "platelets",
        "wbc",
        "rbc",
        "hgb",
        "hct",
        "mcv",
        "potassium",
        "sodium",
        "natri",
        "kali",
        "calci",
        "bilirubin",
        "albumin",
        "protein",
        "ure",
        "urea",
        "uric",
        "ast",
        "alt",
        "ggt",
        "tsh",
        "crp",
        "esr",
        "inr",
        "aptt",
        "mmol",
        "umol",
        "meq",
        "mmhg",
        "mcg",
        "mg",
        "dl",
        "ml",
        "tuoi",
        "gioi",
        "male",
        "female",
        "normal",
        "abnormal",
        "positive",
        "negative",
        "pending",
        "unknown",
        "none",
        "routine",
        "urgent",
        "emergency",
        "blood",
        "pressure",
        "prescription",
        "referral",
        "diagnosis",
        "history",
        "presents",
        "denies",
        "reports",
        "complains",
        "fever",
        "pain",
        "chest",
        "cough",
        "tablet",
        "capsule",
        "daily",
        "twice",
        "days",
        "weeks",
        "months",
        "years",
        "patient",
        "doctor",
        "physician",
        "benh",
        "nhan",
        "khai",
        "sot",
        "trieu",
        "chung",
        "thuoc",
        "chan",
        "doan",
        "huyet",
        "chuyen",
        "tuyen",
        "kham",
    }
)

_BLOCKED_PHRASES: tuple[str, ...] = (
    "xet nghiem",
    "ket qua",
    "dieu tri",
    "don thuoc",
    "benh vien",
    "phong kham",
    "trung tam",
    "y te",
    "tang huyet",
    "dai thao",
    "tim mach",
    "ho hap",
    "noi khoa",
    "ngoai khoa",
    "cap cuu",
    "binh thuong",
    "bat thuong",
    "am tinh",
    "duong tinh",
    "nam sinh",
    "ngay sinh",
    "gioi tinh",
    "so luong",
    "tieu cau",
    "bach cau",
    "hong cau",
    "chi so",
    "don vi",
    "lieu dung",
    "so lan",
    "thoi gian",
    "chuyen khoa",
    "ly do",
    "muc do",
    "tien su",
    "dau nguc",
    "kho tho",
    "nhap vien",
    "xuat vien",
    "ngoai tru",
    "noi tru",
    "tai kham",
    "theo doi",
    "kiem soat",
    "sinh hoa",
    "huyet hoc",
    "nuoc tieu",
    "lab result",
    "test result",
    "test name",
    "blood test",
    "lab test",
)


def _fold(text: str) -> str:
    decomposed = unicodedata.normalize("NFD", text.casefold()).replace("đ", "d")
    return "".join(c for c in decomposed if not unicodedata.combining(c))


def _fold_with_map(text: str) -> tuple[str, list[int]]:
    """Return `(folded, index_map)` where `index_map[i]` is the index in `text` of `folded[i]`."""
    folded_chars: list[str] = []
    index_map: list[int] = []
    for idx, ch in enumerate(text):
        decomposed = unicodedata.normalize("NFD", ch.casefold()).replace("đ", "d")
        for sub in decomposed:
            if not unicodedata.combining(sub):
                folded_chars.append(sub)
                index_map.append(idx)
    index_map.append(len(text))
    return "".join(folded_chars), index_map


def _is_label(text: str) -> bool:
    return bool(_EXACT_LABEL_RE.match(_fold(text).strip()))


def _clean_candidate(raw: str) -> str | None:
    s = unicodedata.normalize("NFC", raw).strip()
    if not s:
        return None

    # Cut at column / inline-field boundaries.
    s = re.split(r"\||\t| {2,}|,|;|\s+[–—-]\s+", s, maxsplit=1)[0].strip()

    # Cut before an inline metadata label such as "Tuổi: 45" even if separated by a single space.
    folded_s, idx_map = _fold_with_map(s)
    inline_m = _INLINE_FIELD_RE.search(folded_s)
    if inline_m:
        s = s[: idx_map[inline_m.start()]].strip()

    # Preserve a trailing synthetic marker like "(giả lập)" or "(test)"; drop any other parenthetical.
    suffix = ""
    syn_m = _SYNTHETIC_SUFFIX_RE.search(s)
    if syn_m:
        suffix = syn_m.group(1)
        s = s[: syn_m.start()].strip()
    elif "(" in s:
        s = s.split("(", 1)[0].strip()

    # Drop trailing age/year/number separated by whitespace (e.g. "Nguyễn Văn An 45 tuổi").
    s = re.split(r"\s+\d", s, maxsplit=1)[0].strip()

    # Strip leading medical titles / honorifics and outer punctuation.
    s = s.strip(":-–—|.,;_ \t")
    s = _LEADING_TITLE_RE.sub("", s).strip(":-–—|.,;_ \t")
    if not s or _DISALLOWED_CHARS_RE.search(s):
        return None

    if _is_label(s):
        return None

    words = _WORD_RE.findall(s)
    if not (2 <= len(words) <= 6):
        return None
    # Reject if non-word punctuation dominates or unexpected tokens exist.
    rebuilt = " ".join(words)
    if sum(len(w) for w in words) < 3:
        return None

    folded_core = _fold(rebuilt)
    folded_words = folded_core.split()
    if any(w in _BLOCKED_WORDS for w in folded_words):
        return None
    if any(phrase in folded_core for phrase in _BLOCKED_PHRASES):
        return None

    return f"{s} {suffix}".strip() if suffix else s


def _split_columns(line: str) -> tuple[str, list[str]] | None:
    if "|" in line:
        raw_cells = [c.strip() for c in line.split("|")]
        if line.strip().startswith("|") and raw_cells:
            raw_cells = raw_cells[1:]
        if line.strip().endswith("|") and raw_cells:
            raw_cells = raw_cells[:-1]
        return ("|", raw_cells) if len(raw_cells) >= 2 else None
    if "\t" in line:
        cells = [c.strip() for c in line.split("\t")]
        return ("\t", cells) if len(cells) >= 2 else None
    if "  " in line:
        cells = [c.strip() for c in re.split(r" {2,}", line.strip()) if c.strip()]
        return ("  ", cells) if len(cells) >= 2 else None
    return None


def _split_with_delim(line: str, delim: str) -> list[str]:
    if delim == "|":
        raw_cells = [c.strip() for c in line.split("|")]
        if line.strip().startswith("|") and raw_cells:
            raw_cells = raw_cells[1:]
        if line.strip().endswith("|") and raw_cells:
            raw_cells = raw_cells[:-1]
        return raw_cells
    if delim == "\t":
        return [c.strip() for c in line.split("\t")]
    return [c.strip() for c in re.split(r" {2,}", line.strip()) if c.strip()]


def _next_data_line(lines: list[str], start_idx: int) -> str | None:
    for j in range(start_idx, len(lines)):
        candidate = lines[j].strip()
        if not candidate or _TABLE_SEP_RE.match(candidate):
            continue
        return lines[j]
    return None


def extract_labelled_names(text: str) -> tuple[str, ...]:
    """Return deduplicated full person names found after form/table labels in `text`."""
    if not text:
        return ()

    found: list[str] = []
    seen_folded: set[str] = set()

    def _add(raw: str) -> bool:
        cleaned = _clean_candidate(raw)
        if not cleaned:
            return False
        key = _fold(cleaned)
        if key not in seen_folded:
            seen_folded.add(key)
            found.append(cleaned)
        return True

    lines = text.splitlines()
    for idx, raw_line in enumerate(lines):
        line = unicodedata.normalize("NFC", raw_line)
        stripped = line.strip()
        if not stripped:
            continue

        # 1. Table columns (horizontal key|value or vertical header row + next-line value row).
        cols = _split_columns(line)
        if cols is not None:
            delim, cells = cols
            for col_idx, cell in enumerate(cells):
                if not _is_label(cell):
                    continue
                matched_inline = False
                if col_idx + 1 < len(cells) and not _is_label(cells[col_idx + 1]):
                    matched_inline = _add(cells[col_idx + 1])
                if not matched_inline:
                    nxt = _next_data_line(lines, idx + 1)
                    if nxt is not None:
                        next_cells = _split_with_delim(unicodedata.normalize("NFC", nxt), delim)
                        if col_idx < len(next_cells):
                            _add(next_cells[col_idx])

        # 2. Colon-delimited `Label: Value` (same line, or next non-empty line if value is blank).
        folded_line, idx_map = _fold_with_map(line)
        colon_matches = list(_COLON_LABEL_RE.finditer(folded_line))
        if colon_matches:
            for m_idx, m in enumerate(colon_matches):
                start_orig = idx_map[m.end()]
                end_orig = idx_map[colon_matches[m_idx + 1].start()] if m_idx + 1 < len(colon_matches) else len(line)
                remainder = line[start_orig:end_orig].strip()
                if remainder:
                    _add(remainder)
                elif m_idx == len(colon_matches) - 1:
                    nxt = _next_data_line(lines, idx + 1)
                    if nxt is not None and ":" not in nxt:
                        _add(nxt)
            continue

        # 3. Standalone label line without colon -> value on next non-empty line.
        if _is_label(stripped):
            nxt = _next_data_line(lines, idx + 1)
            if nxt is not None and ":" not in nxt:
                _add(nxt)
            continue

        # 4. Inline "BS. Name" or pure name-field label where OCR dropped the colon.
        for m in _BS_DOT_RE.finditer(folded_line):
            _add(line[idx_map[m.end()] :])
        for m in _PURE_SPACE_LABEL_RE.finditer(folded_line):
            _add(line[idx_map[m.end()] :])

    return tuple(found)
