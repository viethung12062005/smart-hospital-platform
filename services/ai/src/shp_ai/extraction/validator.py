"""Per-docType schemas, clinical value/unit plausibility validator, and confidence aggregation (AI-24; 06 §3, 12 §4)."""

import json
import math
import re
from dataclasses import dataclass, field
from typing import Any

from shp_ai.extraction.jobs import (
    DOC_TYPE_LAB_RESULT,
    DOC_TYPE_PRESCRIPTION,
    DOC_TYPE_REFERRAL,
    SUGGEST_ACCEPT_THRESHOLD,
    normalize_doc_type,
)

DOC_TYPE_TO_CATEGORY: dict[str, str] = {
    DOC_TYPE_LAB_RESULT: "lab_result",
    DOC_TYPE_PRESCRIPTION: "prescription",
    DOC_TYPE_REFERRAL: "referral",
}

REQUIRED_FIELDS: dict[str, tuple[str, ...]] = {
    DOC_TYPE_LAB_RESULT: (),  # at least one valid lab measurement required
    DOC_TYPE_PRESCRIPTION: ("medication_name", "dosage", "frequency"),
    DOC_TYPE_REFERRAL: ("specialty", "reason"),
}

# Clinical plausibility bounds per lab field and canonical unit: (min_inclusive, max_inclusive)
LAB_RANGES: dict[str, dict[str, tuple[float, float]]] = {
    "glucose": {"mmol/L": (0.5, 60.0), "mg/dL": (10.0, 1100.0)},
    "hba1c": {"%": (2.0, 25.0), "mmol/mol": (10.0, 240.0)},
    "hemoglobin": {"g/dL": (2.0, 25.0), "g/L": (20.0, 250.0)},
    "systolic_bp": {"mmHg": (40.0, 300.0)},
    "diastolic_bp": {"mmHg": (20.0, 200.0)},
    "creatinine": {"mg/dL": (0.1, 30.0), "umol/L": (10.0, 2650.0)},
    "cholesterol": {"mmol/L": (1.0, 25.0), "mg/dL": (40.0, 1000.0)},
    "wbc": {"10^9/L": (0.1, 300.0), "K/uL": (0.1, 300.0)},
    "platelets": {"10^9/L": (5.0, 2000.0), "K/uL": (5.0, 2000.0)},
    "potassium": {"mmol/L": (1.5, 10.0), "mEq/L": (1.5, 10.0)},
    "sodium": {"mmol/L": (90.0, 190.0), "mEq/L": (90.0, 190.0)},
}

_UNIT_CANONICAL: dict[str, str] = {
    "mmol/l": "mmol/L",
    "mg/dl": "mg/dL",
    "%": "%",
    "mmol/mol": "mmol/mol",
    "g/dl": "g/dL",
    "g/l": "g/L",
    "mmhg": "mmHg",
    "umol/l": "umol/L",
    "µmol/l": "umol/L",
    "μmol/l": "umol/L",
    "10^9/l": "10^9/L",
    "k/ul": "K/uL",
    "meq/l": "mEq/L",
}

_BP_PATTERN = re.compile(r"^\s*(\d+(?:\.\d+)?)\s*/\s*(\d+(?:\.\d+)?)\s*$")
_DOSE_UNITS = frozenset(
    {
        "mg",
        "mcg",
        "ug",
        "µg",
        "μg",
        "g",
        "ml",
        "iu",
        "u",
        "unit",
        "units",
        "tablet",
        "tablets",
        "tab",
        "tabs",
        "capsule",
        "capsules",
        "cap",
        "caps",
        "drop",
        "drops",
        "puff",
        "puffs",
        "viên",
        "gói",
        "ống",
    }
)
_DOSE_STRING_RE = re.compile(r"^\s*(\d+(?:[.,]\d+)?)\s*([A-Za-zµμ%]+|viên|gói|ống)\b", re.IGNORECASE)
_URGENCY_VALUES = frozenset({"routine", "urgent", "emergency"})


@dataclass(frozen=True)
class ExtractedField:
    name: str
    value: Any
    unit: str | None
    confidence: float
    page: int = 1
    bbox: list[int | float] | None = None
    valid: bool = True
    validation_error: str | None = None

    def to_dict(self) -> dict[str, Any]:
        out: dict[str, Any] = {
            "name": self.name,
            "value": self.value,
            "unit": self.unit,
            "confidence": round(self.confidence, 4),
            "page": self.page,
            "bbox": self.bbox,
        }
        if not self.valid and self.validation_error:
            out["validationError"] = self.validation_error
        return out


@dataclass(frozen=True)
class ValidationResult:
    doc_type: str
    category: str
    fields: list[ExtractedField] = field(default_factory=list)
    overall_confidence: float = 0.0
    suggested_accept: bool = False
    errors: list[str] = field(default_factory=list)


def _canonical_unit(unit: str | None) -> str | None:
    if unit is None:
        return None
    stripped = unit.strip()
    if not stripped:
        return None
    return _UNIT_CANONICAL.get(stripped.lower(), stripped)


def _parse_number(value: Any) -> float | None:
    if isinstance(value, bool):
        return None
    if isinstance(value, (int, float)):
        num = float(value)
        return num if math.isfinite(num) else None
    if isinstance(value, str):
        try:
            num = float(value.strip().replace(",", "."))
            return num if math.isfinite(num) else None
        except ValueError:
            return None
    return None


def _parse_bbox(raw: Any) -> list[int | float] | None:
    if raw is None:
        return None
    if isinstance(raw, (list, tuple)) and len(raw) == 4:
        nums: list[float] = []
        has_float = False
        for item in raw:
            if isinstance(item, bool) or not isinstance(item, (int, float)):
                return None
            fval = float(item)
            if not math.isfinite(fval) or fval < 0.0:
                return None
            if isinstance(item, float) and not fval.is_integer():
                has_float = True
            nums.append(fval)
        if nums[2] <= 0.0 or nums[3] <= 0.0:
            return None
        if has_float and all(v <= 1.0 for v in nums):
            return [round(v, 4) for v in nums]
        ints: list[int | float] = [int(round(v)) for v in nums]
        if ints[2] <= 0 or ints[3] <= 0:
            return None
        return ints
    return None


def _parse_confidence(raw: Any) -> float | None:
    num = _parse_number(raw)
    if num is None or num < 0.0 or num > 1.0:
        return None
    return num


def _parse_page(raw: Any) -> int:
    if isinstance(raw, bool) or not isinstance(raw, int):
        return 1
    return raw if raw >= 1 else 1


def _validate_lab_field(name: str, value: Any, unit: str | None) -> tuple[Any, str | None, str | None]:
    norm_unit = _canonical_unit(unit)
    if name == "blood_pressure":
        if norm_unit is not None and norm_unit != "mmHg":
            return value, norm_unit, f"blood_pressure unit must be mmHg, got {norm_unit}"
        if not isinstance(value, str):
            return value, norm_unit or "mmHg", "blood_pressure must be formatted as systolic/diastolic"
        m = _BP_PATTERN.match(value)
        if not m:
            return value, norm_unit or "mmHg", "blood_pressure must be formatted as systolic/diastolic"
        sys_val, dia_val = float(m.group(1)), float(m.group(2))
        if not (40.0 <= sys_val <= 300.0 and 20.0 <= dia_val <= 200.0 and sys_val > dia_val):
            return value, norm_unit or "mmHg", f"blood_pressure {value} out of plausible range"
        return f"{int(round(sys_val))}/{int(round(dia_val))}", "mmHg", None

    if name in ("wbc", "platelets") and norm_unit == "g/L":
        # Vietnamese lab reports write "G/L" (giga per liter) which equals 10^9/L.
        norm_unit = "10^9/L"

    if name not in LAB_RANGES:
        num = _parse_number(value)
        if num is None:
            return value, norm_unit, f"lab field {name} requires a numeric value"
        return num, norm_unit, None

    allowed = LAB_RANGES[name]
    if norm_unit is None or norm_unit not in allowed:
        expected = ", ".join(sorted(allowed))
        return value, norm_unit, f"{name} unit must be one of [{expected}], got {norm_unit!r}"

    num = _parse_number(value)
    if num is None:
        return value, norm_unit, f"{name} value must be numeric"

    lo, hi = allowed[norm_unit]
    if not (lo <= num <= hi):
        return num, norm_unit, f"{name} value {num} {norm_unit} outside plausible range [{lo}, {hi}]"
    return num, norm_unit, None


def _validate_prescription_field(name: str, value: Any, unit: str | None) -> tuple[Any, str | None, str | None]:
    if name == "medication_name":
        if not isinstance(value, str) or not (2 <= len(value.strip()) <= 200):
            return value, None, "medication_name must be a non-empty string (2-200 chars)"
        return value.strip(), None, None

    if name == "dosage":
        num = _parse_number(value)
        if num is not None:
            if num <= 0 or num > 100_000:
                return num, unit, f"dosage value {num} outside plausible range"
            if not unit or unit.strip().lower() not in _DOSE_UNITS:
                return num, unit, f"dosage unit {unit!r} is not a recognized dose unit"
            return num, unit.strip(), None
        if isinstance(value, str):
            text = value.strip()
            m = _DOSE_STRING_RE.match(text)
            if not m:
                return value, unit, "dosage must include a positive numeric amount and unit"
            amt = float(m.group(1).replace(",", "."))
            dose_unit_raw = m.group(2)
            dose_unit = dose_unit_raw.lower()
            if amt <= 0 or amt > 100_000 or dose_unit not in _DOSE_UNITS:
                return value, unit, f"dosage {text!r} outside plausible range or unknown unit"
            norm_unit = unit.strip() if isinstance(unit, str) and unit.strip() else dose_unit_raw
            return amt, norm_unit, None
        return value, unit, "dosage must be a positive dose string or number with unit"

    if name == "frequency":
        if not isinstance(value, str) or not (2 <= len(value.strip()) <= 100):
            return value, None, "frequency must be a non-empty string"
        return value.strip(), None, None

    if name == "duration":
        if not isinstance(value, str) or not (2 <= len(value.strip()) <= 100):
            return value, None, "duration must be a non-empty string"
        return value.strip(), None, None

    if isinstance(value, str):
        return value.strip(), unit, None
    return value, unit, None


def _validate_referral_field(name: str, value: Any, unit: str | None) -> tuple[Any, str | None, str | None]:
    if name == "specialty":
        if not isinstance(value, str) or not (2 <= len(value.strip()) <= 100):
            return value, None, "specialty must be a non-empty string (2-100 chars)"
        return value.strip(), None, None

    if name == "reason":
        if not isinstance(value, str) or not (3 <= len(value.strip()) <= 500):
            return value, None, "reason must be a non-empty string (3-500 chars)"
        return value.strip(), None, None

    if name == "urgency":
        if not isinstance(value, str) or value.strip().lower() not in _URGENCY_VALUES:
            return value, None, "urgency must be one of routine, urgent, emergency"
        return value.strip().lower(), None, None

    if isinstance(value, str):
        return value.strip(), unit, None
    return value, unit, None


def validate_field(doc_type: str, raw: dict[str, Any]) -> ExtractedField:
    """Validate and normalize a single extracted field against the docType's plausibility rules."""
    canonical_type = normalize_doc_type(doc_type)
    if canonical_type is None:
        raise ValueError(f"unsupported docType: {doc_type}")

    raw_name = raw.get("name")
    name = raw_name.strip().lower() if isinstance(raw_name, str) else ""
    raw_value = raw.get("value")
    raw_unit = raw.get("unit") if isinstance(raw.get("unit"), str) else None
    conf = _parse_confidence(raw.get("confidence"))
    page = _parse_page(raw.get("page"))
    bbox = _parse_bbox(raw.get("bbox"))

    if not name:
        return ExtractedField(
            name="",
            value=raw_value,
            unit=raw_unit,
            confidence=0.0,
            page=page,
            bbox=bbox,
            valid=False,
            validation_error="field name is required",
        )
    if conf is None:
        return ExtractedField(
            name=name,
            value=raw_value,
            unit=raw_unit,
            confidence=0.0,
            page=page,
            bbox=bbox,
            valid=False,
            validation_error=f"{name}: confidence must be in [0.0, 1.0]",
        )

    if canonical_type == DOC_TYPE_LAB_RESULT:
        norm_val, norm_unit, err = _validate_lab_field(name, raw_value, raw_unit)
    elif canonical_type == DOC_TYPE_PRESCRIPTION:
        norm_val, norm_unit, err = _validate_prescription_field(name, raw_value, raw_unit)
    else:
        norm_val, norm_unit, err = _validate_referral_field(name, raw_value, raw_unit)

    return ExtractedField(
        name=name,
        value=norm_val,
        unit=norm_unit,
        confidence=conf,
        page=page,
        bbox=bbox,
        valid=err is None,
        validation_error=err,
    )


def _normalized_value_key(f: ExtractedField) -> tuple[str, str | None]:
    val: Any = f.value.strip().lower() if isinstance(f.value, str) else f.value
    return json.dumps(val, sort_keys=True, default=str), f.unit


def _merge_blood_pressure_fields(raw_fields: list[dict[str, Any]]) -> list[dict[str, Any]]:
    """Combine a systolic_bp + diastolic_bp pair into a single canonical blood_pressure field when both appear."""
    names = [str(item.get("name") or "").strip().lower() for item in raw_fields if isinstance(item, dict)]
    if "blood_pressure" in names or "systolic_bp" not in names or "diastolic_bp" not in names:
        return raw_fields

    sys_indices = [
        idx
        for idx, item in enumerate(raw_fields)
        if isinstance(item, dict) and str(item.get("name") or "").strip().lower() == "systolic_bp"
    ]
    dia_indices = [
        idx
        for idx, item in enumerate(raw_fields)
        if isinstance(item, dict) and str(item.get("name") or "").strip().lower() == "diastolic_bp"
    ]
    if len(sys_indices) != 1 or len(dia_indices) != 1:
        return raw_fields

    sys_item = raw_fields[sys_indices[0]]
    dia_item = raw_fields[dia_indices[0]]
    sys_val = _parse_number(sys_item.get("value"))
    dia_val = _parse_number(dia_item.get("value"))
    sys_conf = _parse_confidence(sys_item.get("confidence"))
    dia_conf = _parse_confidence(dia_item.get("confidence"))
    if sys_val is None or dia_val is None or sys_conf is None or dia_conf is None:
        return raw_fields

    merged: dict[str, Any] = {
        "name": "blood_pressure",
        "value": f"{int(round(sys_val))}/{int(round(dia_val))}",
        "unit": "mmHg",
        "confidence": min(sys_conf, dia_conf),
        "page": _parse_page(sys_item.get("page")),
        "bbox": sys_item.get("bbox"),
    }
    first_idx = min(sys_indices[0], dia_indices[0])
    drop = {sys_indices[0], dia_indices[0]}
    out: list[dict[str, Any]] = []
    for idx, item in enumerate(raw_fields):
        if idx == first_idx:
            out.append(merged)
        if idx not in drop:
            out.append(item)
    return out


def validate_extraction(doc_type: str, raw_fields: list[dict[str, Any]]) -> ValidationResult:
    """Validate all extracted fields, compute `overallConfidence = min(required)`, and set `suggestedAccept`."""
    canonical_type = normalize_doc_type(doc_type)
    if canonical_type is None:
        raise ValueError(f"unsupported docType: {doc_type}")

    category = DOC_TYPE_TO_CATEGORY[canonical_type]
    normalized_raw = _merge_blood_pressure_fields(raw_fields) if canonical_type == DOC_TYPE_LAB_RESULT else raw_fields
    validated = [validate_field(canonical_type, item) for item in normalized_raw if isinstance(item, dict)]
    errors = [f.validation_error for f in validated if not f.valid and f.validation_error]

    by_name: dict[str, list[ExtractedField]] = {}
    for f in validated:
        by_name.setdefault(f.name, []).append(f)

    required_names = REQUIRED_FIELDS[canonical_type]
    if canonical_type == DOC_TYPE_LAB_RESULT:
        has_conflict = False
        for name, matches in by_name.items():
            if len(matches) > 1 and len({_normalized_value_key(m) for m in matches}) > 1:
                has_conflict = True
                errors.append(f"conflicting duplicate field: {name}")
        if not validated:
            errors.append("no lab measurements extracted")
            overall = 0.0
        elif has_conflict or any(not f.valid for f in validated):
            overall = 0.0
        else:
            overall = min(f.confidence for f in validated)
    else:
        req_confidences: list[float] = []
        missing_or_invalid = False
        for req in required_names:
            matches = by_name.get(req, [])
            if not matches:
                missing_or_invalid = True
                errors.append(f"missing required field: {req}")
                continue
            if any(not m.valid for m in matches):
                missing_or_invalid = True
            if len(matches) > 1 and len({_normalized_value_key(m) for m in matches}) > 1:
                missing_or_invalid = True
                errors.append(f"conflicting duplicate required field: {req}")
            req_confidences.append(min(m.confidence for m in matches))

        if missing_or_invalid or not req_confidences:
            overall = 0.0
        else:
            overall = min(req_confidences)

    overall = round(overall, 4)
    return ValidationResult(
        doc_type=canonical_type,
        category=category,
        fields=validated,
        overall_confidence=overall,
        suggested_accept=overall >= SUGGEST_ACCEPT_THRESHOLD,
        errors=errors,
    )
