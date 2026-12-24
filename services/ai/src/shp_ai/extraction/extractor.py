"""LLM classification and structured field extraction with human-review fallback (AI-24; 06 §3-4, 12 §4)."""

import json
import math
import re
from dataclasses import dataclass, field
from typing import Any

from shp_ai import prompts
from shp_ai.assistant.service import neutralize
from shp_ai.extraction.jobs import normalize_doc_type
from shp_ai.extraction.names import extract_labelled_names
from shp_ai.extraction.ocr import OcrBox
from shp_ai.extraction.validator import DOC_TYPE_TO_CATEGORY, ValidationResult, validate_extraction
from shp_ai.tokens import count, truncate
from shp_platform.llm import ChatMessage, Router
from shp_platform.llm.router import RouterResult

TASK = "extraction"
MAX_OCR_TOKENS = 4000
FALLBACK_HUMAN_REVIEW = "human-review"
_STRIP_PUNCT = ".,;:()[]{}\"'`~!?<>"
_DECIMAL_COMMA_RE = re.compile(r"(?<=\d),(?=\d)")


def _norm_token(raw: str) -> str:
    cleaned = _DECIMAL_COMMA_RE.sub(".", raw.strip().strip(_STRIP_PUNCT).lower())
    return cleaned


def _tokenize(text: str, *, split_slash: bool = False) -> list[str]:
    parts = re.split(r"[\s/]+" if split_slash else r"\s+", text.strip())
    return [tok for p in parts if (tok := _norm_token(p))]


def _candidate_token_sequences(value: Any) -> list[list[str]]:
    if value is None or isinstance(value, bool):
        return []
    raw_strings: list[str] = []
    if isinstance(value, float) and math.isfinite(value) and value.is_integer():
        raw_strings.append(str(int(value)))
    raw_strings.append(str(value))

    sequences: list[list[str]] = []
    seen: set[tuple[str, ...]] = set()
    for s in raw_strings:
        for split_slash in (False, True):
            seq = _tokenize(s, split_slash=split_slash)
            if seq and tuple(seq) not in seen:
                seen.add(tuple(seq))
                sequences.append(seq)
            if len(seq) > 1:
                joined = ["".join(seq)]
                if tuple(joined) not in seen:
                    seen.add(tuple(joined))
                    sequences.append(joined)
    return sequences


def _is_valid_field_bbox(
    bbox: Any,
    page: int,
    page_sizes: dict[int, tuple[int, int]] | None,
) -> bool:
    if not isinstance(bbox, (list, tuple)) or len(bbox) != 4:
        return False
    nums: list[float] = []
    for item in bbox:
        if isinstance(item, bool) or not isinstance(item, (int, float)):
            return False
        fval = float(item)
        if not math.isfinite(fval):
            return False
        nums.append(fval)
    x, y, w, h = nums
    if x < 0.0 or y < 0.0 or w <= 0.0 or h <= 0.0:
        return False
    if all(v <= 1.0 for v in nums):
        return x + w <= 1.0001 and y + h <= 1.0001
    if page_sizes and page in page_sizes:
        pw, ph = page_sizes[page]
        if pw > 0 and ph > 0 and (x + w > pw or y + h > ph):
            return False
    return True


def _union_bbox(
    matched: list[OcrBox],
    page: int,
    page_sizes: dict[int, tuple[int, int]] | None,
) -> list[int | float]:
    min_x = min(b.bbox[0] for b in matched)
    min_y = min(b.bbox[1] for b in matched)
    max_x = max(b.bbox[0] + b.bbox[2] for b in matched)
    max_y = max(b.bbox[1] + b.bbox[3] for b in matched)
    pw_ph = (page_sizes or {}).get(page)
    if pw_ph is not None and pw_ph[0] > 0 and pw_ph[1] > 0:
        pw, ph = pw_ph
        nx = round(max(0.0, min(1.0, min_x / pw)), 4)
        ny = round(max(0.0, min(1.0, min_y / ph)), 4)
        nw = round(max(0.0001, min(1.0 - nx, (max_x - min_x) / pw)), 4)
        nh = round(max(0.0001, min(1.0 - ny, (max_y - min_y) / ph)), 4)
        return [nx, ny, nw, nh]
    return [min_x, min_y, max_x - min_x, max_y - min_y]


def _match_on_page(
    page_boxes: list[OcrBox],
    sequences: list[list[str]],
    name_tokens: set[str],
    unit_token: str | None,
) -> list[OcrBox] | None:
    norm_words = [_norm_token(b.text) for b in page_boxes]
    anchor_indices = [
        idx
        for idx, word in enumerate(norm_words)
        if word and any(nt == word or (len(nt) >= 3 and nt in word) for nt in name_tokens)
    ]

    for seq in sequences:
        n = len(seq)
        if n > len(page_boxes):
            continue
        candidates: list[tuple[int, list[OcrBox]]] = []
        for start in range(len(page_boxes) - n + 1):
            window = norm_words[start : start + n]
            if window == seq:
                score = 0
                if unit_token and start + n < len(norm_words) and norm_words[start + n] == unit_token:
                    score -= 100
                if anchor_indices:
                    score += min(abs(start - a) for a in anchor_indices)
                candidates.append((score, page_boxes[start : start + n]))
        if candidates:
            candidates.sort(key=lambda item: item[0])
            return candidates[0][1]

    for seq in sequences:
        if len(seq) == 1 and len(seq[0]) >= 3:
            needle = seq[0]
            for box, word in zip(page_boxes, norm_words, strict=True):
                if needle in word:
                    return [box]
    return None


def align_fields_to_ocr_boxes(
    fields: list[dict[str, Any]],
    boxes: list[OcrBox],
    page_sizes: dict[int, tuple[int, int]] | None = None,
) -> list[dict[str, Any]]:
    """Prefer real OCR box matches over LLM-guessed bboxes; fall back to valid LLM bboxes only when unmatched."""
    if not fields or not boxes:
        return fields

    by_page: dict[int, list[OcrBox]] = {}
    for box in boxes:
        if box.bbox[2] > 0 and box.bbox[3] > 0:
            by_page.setdefault(box.page, []).append(box)
    if not by_page:
        return fields

    sorted_pages = sorted(by_page)
    aligned: list[dict[str, Any]] = []
    for raw_field in fields:
        item = dict(raw_field)
        preferred_page = int(item.get("page") or 1)
        has_valid_llm_bbox = _is_valid_field_bbox(item.get("bbox"), preferred_page, page_sizes)

        sequences = _candidate_token_sequences(item.get("value"))
        if not sequences:
            if not has_valid_llm_bbox:
                item["bbox"] = None
            aligned.append(item)
            continue

        name_raw = str(item.get("name") or "")
        name_tokens = {t for t in re.split(r"[\s_]+", name_raw.lower()) if t}
        unit_raw = item.get("unit")
        unit_token = _norm_token(str(unit_raw)) if isinstance(unit_raw, str) and unit_raw.strip() else None

        page_order = (
            [preferred_page] + [p for p in sorted_pages if p != preferred_page]
            if preferred_page in by_page
            else list(sorted_pages)
        )
        matched_boxes: list[OcrBox] | None = None
        matched_page = preferred_page
        for page_num in page_order:
            found = _match_on_page(by_page[page_num], sequences, name_tokens, unit_token)
            if found:
                matched_boxes = found
                matched_page = page_num
                break

        if matched_boxes:
            item["page"] = matched_page
            item["bbox"] = _union_bbox(matched_boxes, matched_page, page_sizes)
        elif not has_valid_llm_bbox:
            item["bbox"] = None
        aligned.append(item)
    return aligned


@dataclass
class ExtractionOutput:
    classification: dict[str, Any] | None
    fields: list[dict[str, Any]]
    overall_confidence: float
    suggested_accept: bool
    fallback: str | None = None
    validation_errors: list[str] = field(default_factory=list)
    router: RouterResult | None = None
    attempts: list[RouterResult] = field(default_factory=list)
    prompt_version: str = ""


def build_messages(ocr_text: str) -> tuple[list[ChatMessage], str]:
    version, system = prompts.load(TASK)
    safe_text = neutralize(ocr_text)
    if count(safe_text) > MAX_OCR_TOKENS:
        safe_text = truncate(safe_text, MAX_OCR_TOKENS)
    user = f"<document>\n{safe_text}\n</document>"
    return [ChatMessage("system", system), ChatMessage("user", user)], version


def parse_extraction_response(
    raw: str,
    *,
    source_doc_type: str | None = None,
) -> tuple[dict[str, Any], ValidationResult]:
    """Parse LLM JSON output into classification + validated fields."""
    stripped = raw.strip()
    start, end = stripped.find("{"), stripped.rfind("}")
    if not (0 <= start < end):
        raise ValueError("response does not contain a JSON object")
    data = json.loads(stripped[start : end + 1])
    if not isinstance(data, dict):
        raise ValueError("response root must be a JSON object")

    raw_cls = data.get("classification")
    if not isinstance(raw_cls, dict):
        raise ValueError("missing classification object")

    doc_type = (
        normalize_doc_type(str(raw_cls.get("docType") or ""))
        or normalize_doc_type(str(raw_cls.get("category") or ""))
        or normalize_doc_type(source_doc_type)
    )
    if doc_type is None:
        raise ValueError("unsupported or missing docType")

    raw_conf = raw_cls.get("confidence", 0.0)
    if isinstance(raw_conf, bool) or not isinstance(raw_conf, (int, float)):
        raise ValueError("classification.confidence must be a number")
    cls_conf = float(raw_conf)
    if not (0.0 <= cls_conf <= 1.0):
        raise ValueError("classification.confidence must be in [0.0, 1.0]")

    raw_fields = data.get("fields")
    if not isinstance(raw_fields, list):
        raise ValueError("fields must be a JSON array")

    validation = validate_extraction(doc_type, raw_fields)
    classification = {
        "docType": doc_type,
        "category": DOC_TYPE_TO_CATEGORY[doc_type],
        "confidence": round(cls_conf, 4),
    }
    return classification, validation


def _human_review_fallback(
    source_doc_type: str | None,
    version: str,
    attempts: list[RouterResult],
) -> ExtractionOutput:
    canonical = normalize_doc_type(source_doc_type)
    classification = (
        {"docType": canonical, "category": DOC_TYPE_TO_CATEGORY[canonical], "confidence": 0.0}
        if canonical is not None
        else None
    )
    return ExtractionOutput(
        classification=classification,
        fields=[],
        overall_confidence=0.0,
        suggested_accept=False,
        fallback=FALLBACK_HUMAN_REVIEW,
        validation_errors=[],
        router=attempts[-1] if attempts else None,
        attempts=attempts,
        prompt_version=version,
    )


def extract_document(
    router: Router,
    ocr_text: str,
    *,
    source_doc_type: str | None = None,
    ocr_boxes: list[OcrBox] | None = None,
    ocr_page_sizes: dict[int, tuple[int, int]] | None = None,
) -> ExtractionOutput:
    """Classify and extract structured fields from OCR text via the LLM router, with human-review fallback."""
    names = extract_labelled_names(ocr_text)
    known_pii: dict[str, tuple[str, ...]] | None = {"PERSON": names} if names else None
    messages, version = build_messages(ocr_text)
    attempts: list[RouterResult] = []
    level = 0

    for _ in range(2):
        res = router.complete(TASK, messages, known_pii=known_pii, start_level=level, json_reply=True)
        attempts.append(res)
        if not res.answered:
            break
        try:
            classification, validation = parse_extraction_response(res.text, source_doc_type=source_doc_type)
        except (ValueError, json.JSONDecodeError):
            level = res.fallback_level + 1
            if level >= router.chain_length(TASK):
                break
            continue
        fields = [f.to_dict() for f in validation.fields]
        if ocr_boxes:
            fields = align_fields_to_ocr_boxes(fields, ocr_boxes, ocr_page_sizes)
        return ExtractionOutput(
            classification=classification,
            fields=fields,
            overall_confidence=validation.overall_confidence,
            suggested_accept=validation.suggested_accept,
            fallback=None,
            validation_errors=validation.errors,
            router=res,
            attempts=attempts,
            prompt_version=version,
        )

    return _human_review_fallback(source_doc_type, version, attempts)
