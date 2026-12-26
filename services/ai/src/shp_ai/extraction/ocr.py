"""OCR step with local Tesseract CLI + pypdf fallback and D9 document fetcher (AI-23; 06 §3, 10 §4)."""

import io
import os
import subprocess
import tempfile
import unicodedata
from collections.abc import Callable
from concurrent.futures import ThreadPoolExecutor
from dataclasses import dataclass, field
from pathlib import Path
from typing import Protocol

import httpx

from shp_ai.directory import TokenSource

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


def _bare(word: str) -> str:
    decomposed = unicodedata.normalize("NFD", word.replace("đ", "d").replace("Đ", "D"))
    return "".join(c for c in decomposed if not unicodedata.combining(c))


def _same_place(a: list[str], b: list[str]) -> bool:
    """Whether two TSV rows cover the same pixels (intersection over union above one half)."""
    ax, ay, aw, ah = (int(v) for v in a[6:10])
    bx, by, bw, bh = (int(v) for v in b[6:10])
    overlap = max(0, min(ax + aw, bx + bw) - max(ax, bx)) * max(0, min(ay + ah, by + bh) - max(ay, by))
    return 2 * overlap > aw * ah + bw * bh - overlap


def _restore_accents(tsv: str, vie_tsv: str) -> str:
    """Give words of `tsv` the diacritics that the `vie` model read at the same place.

    A word changes only if it has no diacritic and no digit, and the `vie` word differs from it by diacritics alone,
    so letters, numbers and codes stay as the first pass read them.
    """
    rows = [line.split("\t") for line in tsv.splitlines()]
    vie = [r for r in (line.split("\t") for line in vie_tsv.splitlines()[1:]) if len(r) > 11]
    for row in rows[1:]:
        if len(row) <= 11:
            continue
        word = row[11]
        if _bare(word) != word or any(c.isdigit() for c in word):
            continue
        for other in vie:
            read = other[11]
            sure = float(other[10]) >= float(row[10]) - _ACCENT_CONF_MARGIN
            if sure and read != word and _bare(read) == word and _same_place(row, other):
                row[11] = read
                break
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
        # first one and lends it diacritics.
        with ThreadPoolExecutor(max_workers=1) as pool:
            vie = pool.submit(self._tesseract_tsv, src, "vie")
            tsv = self._tesseract_tsv(src, self._lang)
            return parse_tesseract_tsv(_restore_accents(tsv, vie.result()))

    def _tesseract_tsv(self, src: Path, lang: str) -> str:
        cmd = [self._binary, str(src), "stdout", "-l", lang, "--psm", str(self._psm), "tsv"]
        try:
            proc = subprocess.run(  # noqa: S603
                cmd,
                capture_output=True,
                text=True,
                timeout=self._timeout,
                check=False,
                shell=False,
                # One thread per process: more only slows Tesseract down, badly so under a CPU quota.
                env={"OMP_THREAD_LIMIT": "1", **os.environ},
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
