"""LLM classification and structured field extraction with human-review fallback (AI-24; 06 §3-4, 12 §4)."""

import json
from dataclasses import dataclass, field
from typing import Any

from shp_ai import prompts
from shp_ai.assistant.service import neutralize
from shp_ai.extraction.jobs import normalize_doc_type
from shp_ai.extraction.validator import DOC_TYPE_TO_CATEGORY, ValidationResult, validate_extraction
from shp_ai.tokens import count, truncate
from shp_platform.llm import ChatMessage, Router
from shp_platform.llm.router import RouterResult

TASK = "extraction"
MAX_OCR_TOKENS = 4000
FALLBACK_HUMAN_REVIEW = "human-review"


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
) -> ExtractionOutput:
    """Classify and extract structured fields from OCR text via the LLM router, with human-review fallback."""
    messages, version = build_messages(ocr_text)
    attempts: list[RouterResult] = []
    level = 0

    for _ in range(2):
        res = router.complete(TASK, messages, start_level=level)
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
        return ExtractionOutput(
            classification=classification,
            fields=[f.to_dict() for f in validation.fields],
            overall_confidence=validation.overall_confidence,
            suggested_accept=validation.suggested_accept,
            fallback=None,
            validation_errors=validation.errors,
            router=res,
            attempts=attempts,
            prompt_version=version,
        )

    return _human_review_fallback(source_doc_type, version, attempts)
