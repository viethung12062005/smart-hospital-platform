"""OCR step with local Tesseract CLI + pypdf fallback and D9 document fetcher (AI-23; 06 §3, 10 §4)."""

import io
import logging
import math
import os
import re
import subprocess
import tempfile
import time
import unicodedata
from collections.abc import Callable
from dataclasses import dataclass, field
from pathlib import Path
from typing import IO, Protocol

import httpx

from shp_ai.directory import TokenSource
from shp_ai.extraction.validator import _DOSE_UNITS, _UNIT_CANONICAL, LAB_RANGES

logger = logging.getLogger(__name__)

PDF_CONTENT_TYPE = "application/pdf"
_CONTENT_TYPE_SUFFIX: dict[str, str] = {
    "application/pdf": ".pdf",
    "image/png": ".png",
    "image/jpeg": ".jpg",
    "image/jpg": ".jpg",
    "image/tiff": ".tif",
    "image/webp": ".webp",
}


class OcrError(RuntimeError):
    """Raised when fetching a document or extracting text via OCR fails."""


@dataclass(frozen=True)
class OcrBox:
    """Single recognized word/token with 1-based page number and pixel bounding box `[x, y, w, h]`."""

    text: str
    page: int
    bbox: tuple[int, int, int, int]
    confidence: float


@dataclass(frozen=True)
class OcrResult:
    engine: str
    pages: int
    text: str
    boxes: list[OcrBox] = field(default_factory=list)
    page_sizes: dict[int, tuple[int, int]] = field(default_factory=dict)


class OcrEngine(Protocol):
    def extract(self, data: bytes, content_type: str) -> OcrResult: ...


# A `vie` reading replaces a word only when it is almost as sure as the first pass (Tesseract confidence, 0-100).
_ACCENT_CONF_MARGIN = 10.0
# Two candidates whose IoU differ by at most this much are treated as competing equally for the same word.
_IOU_TIE_EPS = 0.05
# Floating-point tolerance for boundary comparisons such as 1.0 - 0.95 <= 0.05.
_IOU_FLOAT_TOL = 1e-9
# Maximum length of an all-uppercase ASCII token treated as a protected code (e.g. ALT, AST, IU, CRP).
_SHORT_UPPER_CODE_LEN = 5
# Maximum length of a word protected when its line neighbour looks clinical/numeric.
_NEIGHBOUR_PROTECTED_LEN = 3
_CLINICAL_NEIGHBOUR_CHARS = frozenset("/%=<>")
_STRIP_EDGE_CHARS = ".,;:()[]{}\"'`!?~<>"
_REQUIRED_TSV_COLS = ("page_num", "left", "top", "width", "height", "conf", "text")
_LINE_TSV_COLS = ("block_num", "par_num", "line_num")
# Coarse grid cell size (pixels) and max cells per box before falling back to the unbucketed list.
_GRID_CELL_PX = 64
_GRID_MAX_CELLS = 64

_VI_ACCENTED_LETTERS = frozenset(
    "àáảãạăằắẳẵặâầấẩẫậđèéẻẽẹêềếểễệìíỉĩịòóỏõọôồốổỗộơờớởỡợùúủũụưừứửữựỳýỷỹỵ"
    "ÀÁẢÃẠĂẰẮẲẴẶÂẦẤẨẪẬĐÈÉẺẼẸÊỀẾỂỄỆÌÍỈĨỊÒÓỎÕỌÔỒỐỔỖỘƠỜỚỞỠỢÙÚỦŨỤƯỪỨỬỮỰỲÝỶỸỴ"
)
# Unaccented lowercase Vietnamese syllable structure: legal onset + 1-3 vowels + legal coda.
# Rejects foreign letters (f, j, w, z), consonant clusters (gl, cl, pr, ...), and multi-syllable words (Metformin).
_VI_SYLLABLE_RE = re.compile(
    r"^(?:ngh|ng|nh|ch|gh|gi|kh|ph|qu|th|tr|[bcdghklmnpqrstvx])?"
    r"[aeiouy]{1,3}"
    r"(?:ch|ng|nh|[cmnpt])?$"
)

_PROTECTED_CODES: frozenset[str] = frozenset(
    {
        "na",
        "ca",
        "k",
        "cl",
        "mg",
        "fe",
        "bun",
        "min",
        "pa",
        "h",
        "l",
        "g",
        "u",
        "iu",
        "hb",
        "hct",
        "ast",
        "alt",
        "inr",
        "ph",
        "hdl",
        "ldl",
        "crp",
    }
)
_PROTECTED_UNITS: frozenset[str] = frozenset({*(u.lower() for u in _UNIT_CANONICAL), *(u.lower() for u in _DOSE_UNITS)})
_PROTECTED_LAB_NAMES: frozenset[str] = frozenset(
    {
        *(name.lower() for name in LAB_RANGES),
        *(part.lower() for name in LAB_RANGES for part in name.split("_") if len(part) >= 2),
    }
)
_PROTECTED_TOKENS: frozenset[str] = _PROTECTED_CODES | _PROTECTED_UNITS | _PROTECTED_LAB_NAMES


@dataclass(frozen=True, slots=True)
class _VieWord:
    index: int
    bbox: tuple[int, int, int, int]
    conf: float
    text: str  # NFC


def _bare(word: str) -> str:
    decomposed = unicodedata.normalize("NFD", word.replace("đ", "d").replace("Đ", "D"))
    return "".join(c for c in decomposed if not unicodedata.combining(c))


def _iou(a: tuple[int, int, int, int], b: tuple[int, int, int, int]) -> float:
    ax, ay, aw, ah = a
    bx, by, bw, bh = b
    if aw <= 0 or ah <= 0 or bw <= 0 or bh <= 0:
        return 0.0
    overlap = max(0, min(ax + aw, bx + bw) - max(ax, bx)) * max(0, min(ay + ah, by + bh) - max(ay, by))
    union = aw * ah + bw * bh - overlap
    return 0.0 if union <= 0 else overlap / union


def _is_valid_accent_change(orig_nfc: str, cand_nfc: str) -> bool:
    """Whether `cand_nfc` only adds valid Vietnamese diacritics (or d->đ) to `orig_nfc`."""
    if cand_nfc == orig_nfc or len(cand_nfc) != len(orig_nfc):
        return False
    changed = False
    for m_ch, c_ch in zip(orig_nfc, cand_nfc, strict=True):
        if m_ch == c_ch:
            continue
        if c_ch not in _VI_ACCENTED_LETTERS or _bare(c_ch) != m_ch:
            return False
        changed = True
    return changed


def _is_protected_token(token: str) -> bool:
    """Whether a word/part must never be altered by the second OCR pass."""
    stripped = token.strip(_STRIP_EDGE_CHARS)
    if not stripped:
        return True
    low = stripped.lower()
    if low in _PROTECTED_TOKENS:
        return True
    if stripped.isascii() and stripped.isupper() and len(stripped) <= _SHORT_UPPER_CODE_LEN:
        return True
    return not _VI_SYLLABLE_RE.match(low)


def _has_clinical_char(word: str) -> bool:
    return any(c.isdigit() or c in _CLINICAL_NEIGHBOUR_CHARS for c in word)


def _can_replace_word(orig_nfc: str, cand_nfc: str) -> bool:
    """Whether replacing `orig_nfc` with `cand_nfc` is a safe Vietnamese accent restoration."""
    if _bare(orig_nfc) != orig_nfc or any(c.isdigit() for c in orig_nfc):
        return False
    stripped_orig = orig_nfc.strip(_STRIP_EDGE_CHARS).lower()
    if not stripped_orig or stripped_orig in _PROTECTED_TOKENS:
        return False
    if not _is_valid_accent_change(orig_nfc, cand_nfc):
        return False
    orig_parts = orig_nfc.split("/")
    cand_parts = cand_nfc.split("/")
    if len(orig_parts) != len(cand_parts):
        return False
    return all(op == cp or not _is_protected_token(op) for op, cp in zip(orig_parts, cand_parts, strict=True))


def _parse_tsv_row(parts: list[str], col: dict[str, int]) -> tuple[int, tuple[int, int, int, int], float, str] | None:
    if any(col[k] >= len(parts) for k in _REQUIRED_TSV_COLS):
        return None
    try:
        page_num = int(parts[col["page_num"]])
        bbox = (
            int(parts[col["left"]]),
            int(parts[col["top"]]),
            int(parts[col["width"]]),
            int(parts[col["height"]]),
        )
        conf = float(parts[col["conf"]])
    except ValueError:
        return None
    if not math.isfinite(conf) or conf < 0.0 or conf > 100.0:
        return None
    text = unicodedata.normalize("NFC", parts[col["text"]])
    return page_num, bbox, conf, text


def _line_key(parts: list[str], col: dict[str, int], page_num: int, has_line_cols: bool) -> tuple[int, ...]:
    if not has_line_cols or any(col[k] >= len(parts) for k in _LINE_TSV_COLS):
        return (page_num,)
    try:
        return (page_num, int(parts[col["block_num"]]), int(parts[col["par_num"]]), int(parts[col["line_num"]]))
    except ValueError:
        return (page_num,)


def _box_cells(bbox: tuple[int, int, int, int]) -> list[tuple[int, int]] | None:
    """Grid cells covered by `bbox`, or `None` if the box spans too many cells."""
    x, y, w, h = bbox
    if w <= 0 or h <= 0:
        return []
    cx0, cx1 = x // _GRID_CELL_PX, (x + w - 1) // _GRID_CELL_PX
    cy0, cy1 = y // _GRID_CELL_PX, (y + h - 1) // _GRID_CELL_PX
    if (cx1 - cx0 + 1) * (cy1 - cy0 + 1) > _GRID_MAX_CELLS:
        return None
    return [(cx, cy) for cx in range(cx0, cx1 + 1) for cy in range(cy0, cy1 + 1)]


def _restore_accents(tsv: str, vie_tsv: str) -> str:
    """Give words of `tsv` the Vietnamese diacritics that the `vie` model read at the same place.

    The main pass (`tsv`) stays authoritative: a word changes only on the same page, with best IoU > 0.5,
    using each `vie` candidate at most once, keeping the main word on ambiguous ties, and never modifying
    existing diacritics, digits, symbols, units, lab codes/names, short uppercase codes, or non-Vietnamese words.
    Known limit: short all-uppercase words (up to 5 ASCII letters, e.g. TRAN, HUNG) stay unaccented.
    """
    main_lines = tsv.splitlines()
    vie_lines = vie_tsv.splitlines()
    if not main_lines or not vie_lines:
        return tsv

    main_header = main_lines[0].split("\t")
    vie_header = vie_lines[0].split("\t")
    main_col = {name: idx for idx, name in enumerate(main_header)}
    vie_col = {name: idx for idx, name in enumerate(vie_header)}
    if any(k not in main_col for k in _REQUIRED_TSV_COLS) or any(k not in vie_col for k in _REQUIRED_TSV_COLS):
        return tsv

    # Index all valid `vie` candidates (including unaccented ones) by (page, bare_word) and spatial grid cell.
    by_key: dict[tuple[int, str], list[_VieWord]] = {}
    grid: dict[tuple[int, str, int, int], list[_VieWord]] = {}
    wide: dict[tuple[int, str], list[_VieWord]] = {}
    vie_idx = 0
    for line in vie_lines[1:]:
        parsed = _parse_tsv_row(line.split("\t"), vie_col)
        if parsed is None:
            continue
        page_num, bbox, conf, text_nfc = parsed
        if not text_nfc:
            continue
        cells = _box_cells(bbox)
        if cells == []:
            continue
        cand = _VieWord(vie_idx, bbox, conf, text_nfc)
        bare = _bare(text_nfc)
        key = (page_num, bare)
        by_key.setdefault(key, []).append(cand)
        if cells is None:
            wide.setdefault(key, []).append(cand)
        else:
            for cx, cy in cells:
                grid.setdefault((page_num, bare, cx, cy), []).append(cand)
        vie_idx += 1

    if not by_key:
        return tsv

    rows = [line.split("\t") for line in main_lines]
    has_line_cols = all(k in main_col for k in _LINE_TSV_COLS)
    parsed_rows: list[tuple[int, int, tuple[int, int, int, int], float, str, tuple[int, ...]]] = []
    line_words: dict[tuple[int, ...], list[str]] = {}
    line_pos: dict[int, tuple[tuple[int, ...], int]] = {}
    for row_idx in range(1, len(rows)):
        parsed = _parse_tsv_row(rows[row_idx], main_col)
        if parsed is None:
            continue
        page_num, bbox, main_conf, word_nfc = parsed
        if not word_nfc:
            continue
        lkey = _line_key(rows[row_idx], main_col, page_num, has_line_cols)
        words = line_words.setdefault(lkey, [])
        line_pos[row_idx] = (lkey, len(words))
        words.append(word_nfc)
        parsed_rows.append((row_idx, page_num, bbox, main_conf, word_nfc, lkey))

    # Collect best unambiguous candidate per eligible main row: (iou, conf, main_row_idx, vie_word)
    proposals: list[tuple[float, float, int, _VieWord]] = []
    text_col = main_col["text"]

    for row_idx, page_num, bbox, main_conf, word_nfc, lkey in parsed_rows:
        stripped_orig = word_nfc.strip(_STRIP_EDGE_CHARS)
        if len(stripped_orig) <= _NEIGHBOUR_PROTECTED_LEN:
            _, pos = line_pos[row_idx]
            words = line_words[lkey]
            prev_word = words[pos - 1] if pos > 0 else ""
            next_word = words[pos + 1] if pos + 1 < len(words) else ""
            if _has_clinical_char(prev_word) or _has_clinical_char(next_word):
                continue

        key = (page_num, word_nfc)
        if key not in by_key:
            continue
        main_cells = _box_cells(bbox)
        if main_cells == []:
            continue
        if main_cells is None:
            candidates = by_key[key]
        else:
            seen_ids: set[int] = set()
            candidates = []
            for cx, cy in main_cells:
                for cand in grid.get((page_num, word_nfc, cx, cy), ()):
                    if cand.index not in seen_ids:
                        seen_ids.add(cand.index)
                        candidates.append(cand)
            for cand in wide.get(key, ()):
                if cand.index not in seen_ids:
                    seen_ids.add(cand.index)
                    candidates.append(cand)
        if not candidates:
            continue
        min_conf = main_conf - _ACCENT_CONF_MARGIN
        matches: list[tuple[float, float, _VieWord]] = []
        for cand in candidates:
            if cand.conf < min_conf:
                continue
            overlap_iou = _iou(bbox, cand.bbox)
            if overlap_iou <= 0.5:
                continue
            matches.append((overlap_iou, cand.conf, cand))
        if not matches:
            continue
        matches.sort(key=lambda item: (item[0], item[1]), reverse=True)
        best_iou, best_conf, best_cand = matches[0]
        tied_texts = {cand.text for iou_val, _, cand in matches if best_iou - iou_val <= _IOU_TIE_EPS + _IOU_FLOAT_TOL}
        if len(tied_texts) > 1:
            continue
        if not _can_replace_word(word_nfc, best_cand.text):
            continue
        proposals.append((best_iou, best_conf, row_idx, best_cand))

    # Best overlap first; each `vie` candidate is used at most once.
    proposals.sort(key=lambda item: (item[0], item[1]), reverse=True)
    used_vie: set[int] = set()
    for _, _, row_idx, cand in proposals:
        if cand.index in used_vie:
            continue
        used_vie.add(cand.index)
        rows[row_idx][text_col] = cand.text

    return "\n".join("\t".join(row) for row in rows)


def parse_tesseract_tsv(tsv: str) -> OcrResult:
    """Parse Tesseract TSV output into page-ordered text and word bounding boxes."""
    lines_raw = tsv.splitlines()
    if not lines_raw:
        raise OcrError("tesseract returned empty output")

    header = lines_raw[0].split("\t")
    col = {name: idx for idx, name in enumerate(header)}
    required = ("page_num", "block_num", "par_num", "line_num", "left", "top", "width", "height", "conf", "text")
    if any(k not in col for k in required):
        raise OcrError("tesseract TSV missing expected columns")

    boxes: list[OcrBox] = []
    grouped: dict[tuple[int, int, int, int], list[str]] = {}
    page_sizes: dict[int, tuple[int, int]] = {}
    max_page = 0
    level_idx = col.get("level")

    for row_str in lines_raw[1:]:
        parts = row_str.split("\t")
        if len(parts) <= col["text"]:
            continue
        try:
            page_num = int(parts[col["page_num"]])
            block_num = int(parts[col["block_num"]])
            par_num = int(parts[col["par_num"]])
            line_num = int(parts[col["line_num"]])
            left = int(parts[col["left"]])
            top = int(parts[col["top"]])
            width = int(parts[col["width"]])
            height = int(parts[col["height"]])
            conf_raw = float(parts[col["conf"]])
            level = int(parts[level_idx]) if level_idx is not None else 5
        except ValueError:
            continue

        if page_num > max_page:
            max_page = page_num

        if level == 1 and width > 0 and height > 0:
            page_sizes[page_num] = (width, height)

        word = parts[col["text"]].strip()
        if not word or conf_raw < 0:
            continue

        conf = max(0.0, min(1.0, conf_raw / 100.0))
        boxes.append(OcrBox(text=word, page=page_num, bbox=(left, top, width, height), confidence=conf))
        grouped.setdefault((page_num, block_num, par_num, line_num), []).append(word)

    if not boxes:
        raise OcrError("tesseract extracted no text")

    page_lines: dict[int, list[str]] = {}
    for (page_num, _b, _p, _l), words in grouped.items():
        page_lines.setdefault(page_num, []).append(" ".join(words))

    rendered_pages = ["\n".join(page_lines[p]) for p in sorted(page_lines)]
    full_text = "\n\n".join(rendered_pages)
    return OcrResult(engine="tesseract", pages=max(max_page, 1), text=full_text, boxes=boxes, page_sizes=page_sizes)


def _extract_pdf_text(data: bytes) -> OcrResult:
    from pypdf import PdfReader

    try:
        reader = PdfReader(io.BytesIO(data))
        if reader.is_encrypted:
            raise OcrError("PDF is password-protected")
        page_texts = [(page.extract_text() or "").strip() for page in reader.pages]
    except OcrError:
        raise
    except Exception as exc:  # noqa: BLE001
        raise OcrError(f"pypdf extraction failed: {type(exc).__name__}") from exc

    non_empty = [t for t in page_texts if t]
    if not non_empty:
        raise OcrError("PDF contains no extractable text layer")
    return OcrResult(engine="pypdf", pages=max(len(reader.pages), 1), text="\n\n".join(non_empty), boxes=[])


def _page_sort_key(path: Path) -> tuple[int, str]:
    """Sort pdftoppm outputs like `page-1.png`, `page-2.png`, `page-10.png` numerically."""
    stem = path.stem
    _, _, suffix = stem.rpartition("-")
    try:
        return int(suffix), path.name
    except ValueError:
        return 0, path.name


class TesseractOcrEngine:
    """Runs local `tesseract` CLI for TSV OCR output, using `pypdf` for text PDFs and `pdftoppm` for scanned PDFs."""

    def __init__(
        self,
        binary: str = "tesseract",
        lang: str = "vie+eng",
        psm: int = 6,
        timeout_seconds: float = 30.0,
        pdftoppm_binary: str = "pdftoppm",
    ) -> None:
        self._binary = binary
        self._lang = lang
        self._psm = psm
        self._timeout = timeout_seconds
        self._pdftoppm = pdftoppm_binary

    def _run_tesseract_file(self, src: Path) -> OcrResult:
        if self._lang == "vie" or "vie" not in self._lang.split("+"):
            return parse_tesseract_tsv(self._tesseract_tsv(src, self._lang))
        # With `eng` in the language list, words of a mostly unaccented line are read as English, without accents
        # ("Tim mach"), while `vie` alone reads codes and units worse. So a second, `vie` only, pass runs beside the
        # first one and optionally lends it diacritics under one shared monotonic deadline.
        deadline = time.monotonic() + self._timeout
        vie_cmd = self._tesseract_cmd(src, "vie")
        vie_out: IO[bytes] | None = None
        vie_proc: subprocess.Popen[bytes] | None = None
        try:
            vie_out = tempfile.TemporaryFile()
            vie_proc = subprocess.Popen(  # noqa: S603
                vie_cmd,
                stdout=vie_out,
                stderr=subprocess.DEVNULL,
                shell=False,
                # One thread per process: more only slows Tesseract down, badly so under a CPU quota.
                env={"OMP_THREAD_LIMIT": "1", **os.environ},
            )
        except Exception as exc:  # noqa: BLE001
            logger.warning("optional vie accent pass failed: %s", type(exc).__name__)
            if vie_out is not None:
                vie_out.close()
                vie_out = None
            vie_proc = None

        try:
            tsv = self._tesseract_tsv(src, self._lang, timeout=max(0.0, deadline - time.monotonic()))
            if vie_proc is None or vie_out is None:
                return parse_tesseract_tsv(tsv)
            try:
                remaining = deadline - time.monotonic()
                if remaining <= 0:
                    raise subprocess.TimeoutExpired(vie_cmd, self._timeout)
                returncode = vie_proc.wait(timeout=remaining)
                if returncode != 0:
                    raise OcrError(f"tesseract vie exit code {returncode}")
                vie_out.seek(0)
                vie_tsv = vie_out.read().decode("utf-8", errors="replace")
                merged = _restore_accents(tsv, vie_tsv)
            except Exception as exc:  # noqa: BLE001
                logger.warning("optional vie accent pass failed: %s", type(exc).__name__)
                return parse_tesseract_tsv(tsv)
            return parse_tesseract_tsv(merged)
        finally:
            if vie_proc is not None and vie_proc.poll() is None:
                try:
                    vie_proc.kill()
                except OSError:
                    pass
                vie_proc.wait()
            if vie_out is not None:
                vie_out.close()

    def _tesseract_cmd(self, src: Path, lang: str) -> list[str]:
        return [self._binary, str(src), "stdout", "-l", lang, "--psm", str(self._psm), "tsv"]

    def _tesseract_tsv(self, src: Path, lang: str, *, timeout: float | None = None) -> str:
        cmd = self._tesseract_cmd(src, lang)
        effective_timeout = self._timeout if timeout is None else timeout
        env = {"OMP_THREAD_LIMIT": "1", **os.environ}
        try:
            proc = subprocess.run(  # noqa: S603
                cmd,
                capture_output=True,
                text=True,
                timeout=effective_timeout,
                check=False,
                shell=False,
                # One thread per process: more only slows Tesseract down, badly so under a CPU quota.
                env=env,
            )
        except FileNotFoundError as exc:
            raise OcrError(f"tesseract binary not found: {self._binary}") from exc
        except subprocess.TimeoutExpired as exc:
            raise OcrError(f"tesseract timed out after {self._timeout}s") from exc
        except OSError as exc:
            raise OcrError(f"tesseract invocation failed: {type(exc).__name__}") from exc

        if proc.returncode != 0:
            detail = (proc.stderr or "").strip()[:200] or f"exit code {proc.returncode}"
            raise OcrError(f"tesseract failed: {detail}")

        return proc.stdout

    def _run_tesseract(self, data: bytes, content_type: str) -> OcrResult:
        suffix = _CONTENT_TYPE_SUFFIX.get(content_type.split(";")[0].strip().lower(), ".bin")
        with tempfile.TemporaryDirectory(prefix="shp-ocr-") as tmpdir:
            src = Path(tmpdir) / f"input{suffix}"
            src.write_bytes(data)
            return self._run_tesseract_file(src)

    def _ocr_scanned_pdf(self, data: bytes) -> OcrResult:
        with tempfile.TemporaryDirectory(prefix="shp-ocr-pdf-") as tmpdir:
            tmp_path = Path(tmpdir)
            src = tmp_path / "input.pdf"
            src.write_bytes(data)
            prefix = tmp_path / "page"
            cmd = [self._pdftoppm, "-png", str(src), str(prefix)]
            try:
                proc = subprocess.run(  # noqa: S603
                    cmd,
                    capture_output=True,
                    text=True,
                    timeout=self._timeout,
                    check=False,
                    shell=False,
                )
            except FileNotFoundError as exc:
                raise OcrError(f"pdftoppm binary not found: {self._pdftoppm}") from exc
            except subprocess.TimeoutExpired as exc:
                raise OcrError(f"pdftoppm timed out after {self._timeout}s") from exc
            except OSError as exc:
                raise OcrError(f"pdftoppm invocation failed: {type(exc).__name__}") from exc

            if proc.returncode != 0:
                detail = (proc.stderr or "").strip()[:200] or f"exit code {proc.returncode}"
                raise OcrError(f"pdftoppm failed: {detail}")

            page_files = sorted(tmp_path.glob("page-*.png"), key=_page_sort_key)
            if not page_files:
                raise OcrError("pdftoppm produced no page images")

            page_texts: list[str] = []
            all_boxes: list[OcrBox] = []
            all_page_sizes: dict[int, tuple[int, int]] = {}
            for page_idx, page_file in enumerate(page_files, start=1):
                try:
                    page_res = self._run_tesseract_file(page_file)
                except OcrError as exc:
                    if "extracted no text" in str(exc):
                        continue
                    raise
                page_texts.append(page_res.text)
                if 1 in page_res.page_sizes:
                    all_page_sizes[page_idx] = page_res.page_sizes[1]
                for box in page_res.boxes:
                    all_boxes.append(OcrBox(text=box.text, page=page_idx, bbox=box.bbox, confidence=box.confidence))

            if not page_texts:
                raise OcrError("tesseract extracted no text from scanned PDF")

            return OcrResult(
                engine="tesseract",
                pages=len(page_files),
                text="\n\n".join(page_texts),
                boxes=all_boxes,
                page_sizes=all_page_sizes,
            )

    def extract(self, data: bytes, content_type: str) -> OcrResult:
        if not data:
            raise OcrError("empty document payload")
        base_type = content_type.split(";")[0].strip().lower()
        if base_type == PDF_CONTENT_TYPE:
            try:
                return _extract_pdf_text(data)
            except OcrError as pdf_err:
                if "password-protected" in str(pdf_err):
                    raise
                return self._ocr_scanned_pdf(data)
        return self._run_tesseract(data, base_type)


class FakeOcrEngine:
    """Deterministic OCR engine for tests (supports fixed output, custom handler, or failure injection)."""

    def __init__(
        self,
        result: OcrResult | None = None,
        *,
        handler: Callable[[bytes, str], OcrResult] | None = None,
        error: str | None = None,
        fail_times: int = 0,
    ) -> None:
        self._result = result
        self._handler = handler
        self._error = error
        self._fail_times = fail_times
        self.calls: int = 0

    def extract(self, data: bytes, content_type: str) -> OcrResult:
        self.calls += 1
        if self._error is not None and (self._fail_times <= 0 or self.calls <= self._fail_times):
            raise OcrError(self._error)
        if self._handler is not None:
            return self._handler(data, content_type)
        if self._result is not None:
            return self._result
        text = data.decode("utf-8", errors="replace").strip()
        if not text:
            raise OcrError("empty document")
        return OcrResult(engine="fake-ocr", pages=1, text=text, boxes=[])


class DocumentFetcher(Protocol):
    def fetch(self, document_id: str) -> tuple[bytes, str]: ...


class HttpDocumentFetcher:
    """Fetches document bytes via D9 `POST /internal/v1/documents/{id}/read-url` using the ai service token."""

    def __init__(
        self,
        document_url: str,
        tokens: TokenSource,
        http: httpx.Client | None = None,
        timeout: float = 15.0,
    ) -> None:
        self._base = document_url.rstrip("/")
        self._tokens = tokens
        self._http = http or httpx.Client(timeout=timeout)

    def fetch(self, document_id: str) -> tuple[bytes, str]:
        try:
            token = self._tokens.token("document")
            meta_res = self._http.post(
                f"{self._base}/internal/v1/documents/{document_id}/read-url",
                headers={"Authorization": f"Bearer {token}"},
            )
        except httpx.HTTPError as exc:
            raise OcrError(f"document read-url request failed: {type(exc).__name__}") from exc

        if meta_res.status_code != 200:
            raise OcrError(f"document read-url returned HTTP {meta_res.status_code}")

        try:
            payload = meta_res.json()
            signed_url = payload.get("url") if isinstance(payload, dict) else None
        except ValueError as exc:
            raise OcrError("document read-url returned invalid JSON") from exc

        if not isinstance(signed_url, str) or not signed_url:
            raise OcrError("document read-url response missing url")

        try:
            blob_res = self._http.get(signed_url)
        except httpx.HTTPError as exc:
            raise OcrError(f"document blob download failed: {type(exc).__name__}") from exc

        if blob_res.status_code != 200:
            raise OcrError(f"document blob download returned HTTP {blob_res.status_code}")

        content_type = blob_res.headers.get("content-type", "application/octet-stream").split(";")[0].strip()
        return blob_res.content, content_type


class FakeDocumentFetcher:
    """In-memory document fetcher for tests."""

    def __init__(
        self,
        documents: dict[str, tuple[bytes, str]] | None = None,
        *,
        error: str | None = None,
        fail_times: int = 0,
    ) -> None:
        self.documents: dict[str, tuple[bytes, str]] = dict(documents or {})
        self._error = error
        self._fail_times = fail_times
        self.calls: int = 0

    def fetch(self, document_id: str) -> tuple[bytes, str]:
        self.calls += 1
        if self._error is not None and (self._fail_times <= 0 or self.calls <= self._fail_times):
            raise OcrError(self._error)
        if document_id not in self.documents:
            raise OcrError(f"document not found: {document_id}")
        return self.documents[document_id]
