"""AI5 `GET /api/v1/ai/extractions`, AI5-2 `GET /api/v1/ai/extractions/{id}`,
AI6 `POST /api/v1/ai/extractions/{id}/review`, and Admin retry `POST /api/v1/ai/extractions/{id}/retry`
(AI-25, AI-26; 12 §4, US-059, US-060).
"""

import base64
import hashlib
import json
import math
import re
import uuid
from collections.abc import Callable
from datetime import UTC, datetime
from typing import Annotated, Any, Literal

import httpx
from fastapi import APIRouter, Depends, FastAPI, Header, Query, Request
from fastapi.responses import JSONResponse
from pydantic import BaseModel, Field
from pymongo import DESCENDING

from shp_ai import main
from shp_ai.deps import Deps, audit_failure, failures_audited, record_audit, safe_audit
from shp_ai.extraction.jobs import (
    COLLECTION,
    DOC_TYPE_PRESCRIPTION,
    DOC_TYPE_REFERRAL,
    Doc,
    InvalidStateTransitionError,
    JobNotFoundError,
    JobStatus,
    acquire_review_lock,
    get_job,
    normalize_doc_type,
    record_created_observation,
    release_review_lock,
    reset_for_retry,
    transition_status,
    utc_now,
)
from shp_platform import audit
from shp_platform.errors import ErrorInfo, ShpError, error_info, problem_response
from shp_platform.idempotency import Idempotency, request_hash
from shp_platform.security import Authenticator, Principal

CLINICAL_ROLES = frozenset({"doctor", "nurse", "patient"})

IDEM_SCOPE = "extraction-review"
VALID_STATUSES: frozenset[str] = frozenset(s.value for s in JobStatus)

_CATEGORY_SYSTEM = "http://terminology.hl7.org/CodeSystem/observation-category"
_LOINC_SYSTEM = "http://loinc.org"
_UCUM_SYSTEM = "http://unitsofmeasure.org"
_BP_PANEL_LOINC = "85354-9"
_BP_SYSTOLIC_LOINC = "8480-6"
_BP_DIASTOLIC_LOINC = "8462-4"
_BP_VALUE_RE = re.compile(
    r"^\s*(\d+(?:\.\d+)?)\s*/\s*(\d+(?:\.\d+)?)(?:\s*(?:mmhg|mm\[hg\]))?\s*$",
    re.IGNORECASE,
)

# Vital signs matching org.shp.clinical.app.VitalSigns: (LOINC, display, exact UCUM code, default display unit)
_VITAL_SPECS: dict[str, tuple[str, str, str, str]] = {
    "systolic_bp": (_BP_SYSTOLIC_LOINC, "Systolic blood pressure", "mm[Hg]", "mmHg"),
    "diastolic_bp": (_BP_DIASTOLIC_LOINC, "Diastolic blood pressure", "mm[Hg]", "mmHg"),
    "heart_rate": ("8867-4", "Heart rate", "/min", "/min"),
    "pulse": ("8867-4", "Heart rate", "/min", "/min"),
    "temperature": ("8310-5", "Body temperature", "Cel", "°C"),
    "body_temperature": ("8310-5", "Body temperature", "Cel", "°C"),
    "respiratory_rate": ("9279-1", "Respiratory rate", "/min", "/min"),
    "spo2": ("59408-5", "Oxygen saturation", "%", "%"),
    "weight": ("29463-7", "Body weight", "kg", "kg"),
    "body_weight": ("29463-7", "Body weight", "kg", "kg"),
    "height": ("8302-2", "Body height", "cm", "cm"),
    "body_height": ("8302-2", "Body height", "cm", "cm"),
    "bmi": ("39156-5", "Body mass index", "kg/m2", "kg/m2"),
}

# Numeric laboratory fields: (LOINC, display, default UCUM code)
_LAB_SPECS: dict[str, tuple[str, str, str]] = {
    "glucose": ("2345-7", "Glucose", "mmol/L"),
    "hba1c": ("4548-4", "Hemoglobin A1c", "%"),
    "hemoglobin": ("718-7", "Hemoglobin", "g/dL"),
    "creatinine": ("2160-0", "Creatinine", "mg/dL"),
    "cholesterol": ("2093-3", "Cholesterol", "mmol/L"),
    "wbc": ("6690-2", "Leukocytes", "10*9/L"),
    "platelets": ("777-3", "Platelets", "10*9/L"),
    "potassium": ("2823-3", "Potassium", "mmol/L"),
    "sodium": ("2951-2", "Sodium", "mmol/L"),
    "triglyceride": ("2571-8", "Triglyceride", "mmol/L"),
    "triglycerides": ("2571-8", "Triglyceride", "mmol/L"),
    "hdl": ("2085-9", "HDL Cholesterol", "mmol/L"),
    "ldl": ("13457-7", "LDL Cholesterol", "mmol/L"),
    "egfr": ("33914-3", "Glomerular filtration rate", "mL/min/{1.73_m2}"),
    "urea": ("3094-0", "Urea nitrogen", "mmol/L"),
    "bun": ("3094-0", "Urea nitrogen", "mg/dL"),
    "uric_acid": ("3084-1", "Urate", "umol/L"),
    "ast": ("1920-8", "Aspartate aminotransferase", "U/L"),
    "alt": ("1742-6", "Alanine aminotransferase", "U/L"),
    "platelet": ("777-3", "Platelets", "10*9/L"),
    "plt": ("777-3", "Platelets", "10*9/L"),
    "rbc": ("789-8", "Erythrocytes", "10*12/L"),
    "hematocrit": ("4544-3", "Hematocrit", "%"),
    "hct": ("4544-3", "Hematocrit", "%"),
}

# Explicit non-Observation text fields allowed per document type (recorded in review.acceptedFields only).
_PRESCRIPTION_FIELDS: frozenset[str] = frozenset(
    {"medication_name", "dosage", "frequency", "duration", "route", "instructions", "notes"}
)
_REFERRAL_FIELDS: frozenset[str] = frozenset(
    {"specialty", "department", "facility", "reason", "urgency", "destination", "diagnosis", "notes"}
)

_UCUM_NORMALIZE: dict[str, str] = {
    "mmol/l": "mmol/L",
    "mg/dl": "mg/dL",
    "%": "%",
    "mmol/mol": "mmol/mol",
    "g/dl": "g/dL",
    "g/l": "g/L",
    "mmhg": "mm[Hg]",
    "mm[hg]": "mm[Hg]",
    "umol/l": "umol/L",
    "µmol/l": "umol/L",
    "μmol/l": "umol/L",
    "10^9/l": "10*9/L",
    "10*9/l": "10*9/L",
    "10^12/l": "10*12/L",
    "10*12/l": "10*12/L",
    "t/l": "10*12/L",
    "k/ul": "10*3/uL",
    "10*3/ul": "10*3/uL",
    "meq/l": "meq/L",
    "u/l": "U/L",
    "iu/l": "[iU]/L",
    "ml/min": "mL/min",
    "ml/min/1.73m2": "mL/min/{1.73_m2}",
    "ml/min/1.73 m2": "mL/min/{1.73_m2}",
    "ml/min/1.73m^2": "mL/min/{1.73_m2}",
    "ml/min/{1.73_m2}": "mL/min/{1.73_m2}",
    "/min": "/min",
    "bpm": "/min",
    "cel": "Cel",
    "°c": "Cel",
    "℃": "Cel",
    "c": "Cel",
    "kg": "kg",
    "cm": "cm",
    "kg/m2": "kg/m2",
    "kg/m^2": "kg/m2",
}


class ReviewField(BaseModel):
    name: str = Field(min_length=1, max_length=100)
    value: Any
    unit: str | None = Field(default=None, max_length=50)


class ReviewBody(BaseModel):
    decision: Literal["accepted", "rejected"]
    fields: list[ReviewField] = Field(default_factory=list)
    encounterId: str | None = Field(default=None, max_length=64)  # noqa: N815 - per API contract


class _FieldValidationError(Exception):
    def __init__(self, detail: str) -> None:
        self.detail = detail
        super().__init__(detail)


def _known_reason(code: str) -> str:
    """An upstream error code enters the audit record only when it is one of our catalogue codes."""
    if code == "value-out-of-range":  # clinical's observation refusal (07 §4); not raised by the Python services
        return code
    try:
        return error_info(code).code
    except ValueError:
        return "upstream-error"


class _ClinicalUnprocessableError(Exception):
    def __init__(self, code: str, detail: str) -> None:
        self.code = code
        self.detail = detail
        super().__init__(code)


def _iso(dt: object) -> str | None:
    if dt is None:
        return None
    if isinstance(dt, datetime):
        aware = dt.replace(tzinfo=UTC) if dt.tzinfo is None else dt
        return aware.astimezone(UTC).isoformat(timespec="seconds").replace("+00:00", "Z")
    return str(dt)


def _uuid_or_none(raw: str | None) -> str | None:
    if not raw:
        return None
    try:
        return str(uuid.UUID(raw))
    except ValueError:
        return None


def _encode_cursor(created_at: datetime, job_id: str) -> str:
    dt = created_at if created_at.tzinfo is not None else created_at.replace(tzinfo=UTC)
    payload = json.dumps({"t": dt.astimezone(UTC).isoformat(), "id": job_id}, separators=(",", ":")).encode("utf-8")
    return base64.urlsafe_b64encode(payload).decode("ascii")


def _decode_cursor(cursor: str) -> tuple[datetime, str]:
    try:
        raw = base64.urlsafe_b64decode(cursor.encode("ascii"))
        obj = json.loads(raw.decode("utf-8"))
        dt = datetime.fromisoformat(str(obj["t"]))
        if dt.tzinfo is None:
            dt = dt.replace(tzinfo=UTC)
        job_id = str(obj["id"])
        if not job_id:
            raise ValueError("empty id")
        return dt, job_id
    except Exception as exc:  # noqa: BLE001
        raise ShpError("validation-failed", "Invalid cursor.") from exc


def _doc_type_of(job: Doc) -> str | None:
    cls = job.get("classification")
    if isinstance(cls, dict) and cls.get("docType"):
        return str(cls["docType"])
    src = job.get("sourceDocType")
    return str(src) if src else None


def _overall_confidence(job: Doc) -> float | None:
    """The measured score, or None when there is none (the stored 0.0 of a job that read nothing is not a score)."""
    raw = job.get("overallConfidence")
    if raw is None or job.get("fallback") or not job.get("fields"):
        return None
    return float(raw)


def _format_summary(job: Doc) -> dict[str, Any]:
    return {
        "id": str(job["_id"]),
        "documentId": str(job["documentId"]),
        "patientId": str(job["patientId"]),
        "status": str(job["status"]),
        "docType": _doc_type_of(job),
        "overallConfidence": _overall_confidence(job),
        "suggestedAccept": bool(job.get("suggestedAccept", False)),
        "createdAt": _iso(job.get("createdAt")),
    }


def _format_review(review: Any) -> dict[str, Any] | None:
    if not isinstance(review, dict):
        return None
    return {
        "reviewedBy": review.get("reviewedBy"),
        "reviewedAt": _iso(review.get("reviewedAt")),
        "decision": review.get("decision"),
        "editedFields": list(review.get("editedFields") or []),
        "acceptedFields": list(review.get("acceptedFields") or []),
        "createdObservationIds": list(review.get("createdObservationIds") or []),
    }


def _format_detail(job: Doc) -> dict[str, Any]:
    raw_ocr = job.get("ocr")
    ocr_meta: dict[str, Any] | None = None
    if isinstance(raw_ocr, dict):
        # Never expose raw OCR text in API responses; metadata only.
        ocr_meta = {
            "engine": raw_ocr.get("engine"),
            "pages": raw_ocr.get("pages"),
        }
    fields = [
        {
            "name": f.get("name"),
            "value": f.get("value"),
            "unit": f.get("unit"),
            "confidence": f.get("confidence", 0.0),
            "page": f.get("page", 1),
            "bbox": f.get("bbox"),
        }
        for f in (job.get("fields") or [])
        if isinstance(f, dict)
    ]
    out = _format_summary(job)
    out.update(
        {
            "fields": fields,
            "ocr": ocr_meta,
            "review": _format_review(job.get("review")),
        }
    )
    if job.get("encounterId"):
        out["encounterId"] = str(job["encounterId"])
    return out


def _compute_edited_fields(original: list[dict[str, Any]], submitted: list[ReviewField]) -> list[str]:
    by_name: dict[str, dict[str, Any]] = {}
    for f in original:
        if isinstance(f, dict) and isinstance(f.get("name"), str):
            by_name.setdefault(f["name"].strip().lower(), f)

    edited: list[str] = []
    seen: set[str] = set()
    for item in submitted:
        key = item.name.strip().lower()
        orig = by_name.get(key)
        if orig is None or orig.get("value") != item.value or orig.get("unit") != item.unit:
            if item.name not in seen:
                edited.append(item.name)
                seen.add(item.name)
    return edited


def _find_duplicate_field_names(fields: list[ReviewField]) -> list[str]:
    seen: set[str] = set()
    dupes: list[str] = []
    for item in fields:
        key = item.name.strip().lower()
        if key in seen:
            if key not in dupes:
                dupes.append(key)
        else:
            seen.add(key)
    return dupes


def _field_fingerprint(field: ReviewField) -> tuple[str, str, str]:
    """Return `(norm_name, hash8, key)` for `(field.name, normalized_value, normalized_unit)`."""
    norm_name = field.name.strip().lower()
    val = field.value
    if isinstance(val, bool):
        norm_value = "true" if val else "false"
    elif isinstance(val, (int, float)):
        num = float(val)
        norm_value = str(int(num)) if num.is_integer() else repr(num)
    elif isinstance(val, str):
        norm_value = val.strip()
    else:
        norm_value = json.dumps(val, sort_keys=True, separators=(",", ":"))
    norm_unit = (field.unit or "").strip().lower()
    canonical = json.dumps([norm_name, norm_value, norm_unit], separators=(",", ":"), ensure_ascii=True)
    hash8 = hashlib.sha256(canonical.encode("utf-8")).hexdigest()[:8]
    return norm_name, hash8, f"{norm_name}:{hash8}"


def _parse_numeric(value: Any) -> int | float | None:
    if isinstance(value, bool):
        return None
    if isinstance(value, int):
        return value
    if isinstance(value, float):
        return value if math.isfinite(value) else None
    if isinstance(value, str):
        stripped = value.strip()
        if not stripped:
            return None
        try:
            num = float(stripped)
        except ValueError:
            return None
        if not math.isfinite(num):
            return None
        return int(num) if num.is_integer() and "." not in stripped else num
    return None


def _parse_bp_value(value: Any) -> tuple[int | float, int | float] | None:
    if not isinstance(value, str):
        return None
    match = _BP_VALUE_RE.match(value)
    if not match:
        return None
    sys_f, dia_f = float(match.group(1)), float(match.group(2))
    if not (math.isfinite(sys_f) and math.isfinite(dia_f)):
        return None
    sys_v: int | float = int(sys_f) if sys_f.is_integer() and "." not in match.group(1) else sys_f
    dia_v: int | float = int(dia_f) if dia_f.is_integer() and "." not in match.group(2) else dia_f
    return sys_v, dia_v


def _validate_vital_unit(field: ReviewField, expected_ucum: str, default_unit: str) -> str:
    raw_unit = (field.unit or "").strip()
    if not raw_unit:
        return default_unit
    normalized = _UCUM_NORMALIZE.get(raw_unit.lower())
    if normalized != expected_ucum:
        raise _FieldValidationError(
            f"Unsupported unit '{raw_unit}' for vital sign '{field.name}'; expected '{default_unit}' ({expected_ucum})."
        )
    return raw_unit


def _build_observation(
    patient_id: str,
    document_id: str,
    encounter_id: str | None,
    field: ReviewField,
    effective: datetime,
    *,
    doc_type: str | None = None,
) -> dict[str, Any] | None:
    """Build a Clinical-profile-compliant FHIR R4 Observation, or None for allowed non-Observation fields."""
    norm_name = field.name.strip().lower()

    if norm_name == "blood_pressure":
        _validate_vital_unit(field, "mm[Hg]", "mmHg")
        bp = _parse_bp_value(field.value)
        if bp is None:
            raise _FieldValidationError(
                f"Field '{field.name}' requires a valid 'systolic/diastolic' blood pressure value."
            )
        sys_val, dia_val = bp
        obs: dict[str, Any] = {
            "resourceType": "Observation",
            "status": "final",
            "category": [{"coding": [{"system": _CATEGORY_SYSTEM, "code": "vital-signs"}]}],
            "code": {
                "coding": [{"system": _LOINC_SYSTEM, "code": _BP_PANEL_LOINC, "display": "Blood pressure panel"}],
            },
            "subject": {"reference": f"Patient/{patient_id}"},
            "effectiveDateTime": _iso(effective),
            "derivedFrom": [{"reference": f"DocumentReference/{document_id}"}],
            "component": [
                {
                    "code": {
                        "coding": [
                            {
                                "system": _LOINC_SYSTEM,
                                "code": _BP_SYSTOLIC_LOINC,
                                "display": "Systolic blood pressure",
                            }
                        ]
                    },
                    "valueQuantity": {
                        "value": sys_val,
                        "unit": "mmHg",
                        "system": _UCUM_SYSTEM,
                        "code": "mm[Hg]",
                    },
                },
                {
                    "code": {
                        "coding": [
                            {
                                "system": _LOINC_SYSTEM,
                                "code": _BP_DIASTOLIC_LOINC,
                                "display": "Diastolic blood pressure",
                            }
                        ]
                    },
                    "valueQuantity": {
                        "value": dia_val,
                        "unit": "mmHg",
                        "system": _UCUM_SYSTEM,
                        "code": "mm[Hg]",
                    },
                },
            ],
        }
        if encounter_id:
            obs["encounter"] = {"reference": f"Encounter/{encounter_id}"}
        return obs

    if norm_name in _VITAL_SPECS:
        loinc, display, ucum_code, default_unit = _VITAL_SPECS[norm_name]
        unit_display = _validate_vital_unit(field, ucum_code, default_unit)
        num = _parse_numeric(field.value)
        if num is None:
            raise _FieldValidationError(f"Field '{field.name}' requires a valid numeric value.")
        obs = {
            "resourceType": "Observation",
            "status": "final",
            "category": [{"coding": [{"system": _CATEGORY_SYSTEM, "code": "vital-signs"}]}],
            "code": {
                "coding": [{"system": _LOINC_SYSTEM, "code": loinc, "display": display}],
            },
            "subject": {"reference": f"Patient/{patient_id}"},
            "effectiveDateTime": _iso(effective),
            "derivedFrom": [{"reference": f"DocumentReference/{document_id}"}],
            "valueQuantity": {
                "value": num,
                "unit": unit_display,
                "system": _UCUM_SYSTEM,
                "code": ucum_code,
            },
        }
        if encounter_id:
            obs["encounter"] = {"reference": f"Encounter/{encounter_id}"}
        return obs

    if norm_name in _LAB_SPECS:
        num = _parse_numeric(field.value)
        if num is None:
            raise _FieldValidationError(f"Field '{field.name}' requires a valid numeric value.")
        loinc, display, default_ucum = _LAB_SPECS[norm_name]
        raw_unit = (field.unit or "").strip()
        ucum_code = _UCUM_NORMALIZE.get(raw_unit.lower(), raw_unit) if raw_unit else default_ucum
        unit_display = raw_unit or ucum_code
        obs = {
            "resourceType": "Observation",
            "status": "final",
            "category": [{"coding": [{"system": _CATEGORY_SYSTEM, "code": "laboratory"}]}],
            "code": {
                "coding": [{"system": _LOINC_SYSTEM, "code": loinc, "display": display}],
            },
            "subject": {"reference": f"Patient/{patient_id}"},
            "effectiveDateTime": _iso(effective),
            "derivedFrom": [{"reference": f"DocumentReference/{document_id}"}],
            "valueQuantity": {
                "value": num,
                "unit": unit_display,
                "system": _UCUM_SYSTEM,
                "code": ucum_code,
            },
        }
        if encounter_id:
            obs["encounter"] = {"reference": f"Encounter/{encounter_id}"}
        return obs

    canonical_doc_type = normalize_doc_type(doc_type)
    if canonical_doc_type == DOC_TYPE_PRESCRIPTION and norm_name in _PRESCRIPTION_FIELDS:
        return None
    if canonical_doc_type == DOC_TYPE_REFERRAL and norm_name in _REFERRAL_FIELDS:
        return None

    raise _FieldValidationError(f"Unsupported field '{field.name}' for document type '{doc_type or 'unknown'}'.")


def _quantity_matches(actual: Any, expected: dict[str, Any]) -> bool:
    if not isinstance(actual, dict):
        return False
    act_val = _parse_numeric(actual.get("value"))
    exp_val = _parse_numeric(expected.get("value"))
    if act_val is None or exp_val is None or float(act_val) != float(exp_val):
        return False
    exp_code = str(expected.get("code") or "").strip()
    act_code = str(actual.get("code") or "").strip()
    if act_code and exp_code:
        return act_code == exp_code
    exp_unit = str(expected.get("unit") or "").strip().lower()
    act_unit = str(actual.get("unit") or "").strip().lower()
    return act_unit == exp_unit


def _observation_matches(
    resource: dict[str, Any],
    *,
    document_id: str,
    code: str,
    expected_payload: dict[str, Any] | None,
) -> bool:
    expected_ref = f"DocumentReference/{document_id}"
    derived = resource.get("derivedFrom")
    if not isinstance(derived, list) or not any(
        isinstance(item, dict) and item.get("reference") == expected_ref for item in derived
    ):
        return False

    code_obj = resource.get("code")
    codings = code_obj.get("coding") if isinstance(code_obj, dict) else None
    if isinstance(codings, list) and codings:
        if not any(isinstance(c, dict) and c.get("code") == code for c in codings):
            return False

    if expected_payload is None:
        return True

    if "valueQuantity" in expected_payload:
        return _quantity_matches(resource.get("valueQuantity"), expected_payload["valueQuantity"])

    if "component" in expected_payload:
        actual_components = resource.get("component")
        if not isinstance(actual_components, list):
            return False
        actual_by_code: dict[str, dict[str, Any]] = {}
        for comp in actual_components:
            if not isinstance(comp, dict):
                continue
            comp_codings = comp.get("code", {}).get("coding") if isinstance(comp.get("code"), dict) else None
            if isinstance(comp_codings, list) and comp_codings and isinstance(comp_codings[0], dict):
                comp_code = comp_codings[0].get("code")
                if isinstance(comp_code, str):
                    actual_by_code[comp_code] = comp
        for exp_comp in expected_payload["component"]:
            exp_code = exp_comp["code"]["coding"][0]["code"]
            act_comp = actual_by_code.get(exp_code)
            if act_comp is None or not _quantity_matches(act_comp.get("valueQuantity"), exp_comp["valueQuantity"]):
                return False
        return True

    return True


def find_existing_observation(
    client: httpx.Client,
    base_url: str,
    *,
    patient_id: str,
    document_id: str,
    code: str,
    token: str,
    expected_payload: dict[str, Any] | None = None,
) -> str | None:
    """Search Clinical for an existing Observation derived from `document_id` with matching code and value/unit."""
    try:
        res = client.get(
            f"{base_url.rstrip('/')}/fhir/Observation",
            params={"patient": patient_id, "code": code},
            headers={"Authorization": f"Bearer {token}"},
        )
    except httpx.HTTPError as exc:
        raise ShpError("dependency-unavailable") from exc

    if res.status_code == 404:
        return None
    if res.status_code in (401, 403):
        err_code, _ = _extract_error_code(res)
        raise ShpError(err_code if err_code in ("no-care-relationship", "break-glass-required") else "forbidden")
    if res.status_code != 200:
        raise ShpError("dependency-unavailable")

    try:
        bundle = res.json()
    except ValueError:
        return None
    if not isinstance(bundle, dict):
        return None

    entries = bundle.get("entry")
    if not isinstance(entries, list):
        return None

    for entry in entries:
        resource = entry.get("resource") if isinstance(entry, dict) else None
        if not isinstance(resource, dict):
            continue
        if _observation_matches(
            resource,
            document_id=document_id,
            code=code,
            expected_payload=expected_payload,
        ):
            obs_id = resource.get("id")
            if obs_id:
                return str(obs_id)
    return None


def _extract_error_code(res: httpx.Response, *, default_code: str = "validation-failed") -> tuple[str, str]:
    code = default_code
    detail = "Clinical rejected the observation."
    try:
        body = res.json()
        if isinstance(body, dict):
            if isinstance(body.get("code"), str) and body["code"]:
                code = body["code"]
            elif isinstance(body.get("issue"), list) and body["issue"]:
                coding = body["issue"][0].get("details", {}).get("coding", [])
                if coding and isinstance(coding[0].get("code"), str) and coding[0]["code"]:
                    code = coding[0]["code"]
                diag = body["issue"][0].get("diagnostics")
                if isinstance(diag, str) and diag:
                    detail = diag
            if isinstance(body.get("detail"), str) and body["detail"]:
                detail = body["detail"]
    except ValueError:
        pass
    return code, detail


def _create_clinical_observations(
    deps: Deps,
    principal: Principal,
    *,
    job_id: str,
    patient_id: str,
    document_id: str,
    encounter_id: str | None,
    fields: list[ReviewField],
    effective: datetime,
    doc_type: str | None = None,
    existing_by_field: dict[str, str] | None = None,
    check_existing: bool = False,
    on_created: Callable[[dict[str, str]], None] | None = None,
) -> list[str]:
    if not fields:
        return []
    planned: list[tuple[str, str, str, dict[str, Any]]] = []
    for item in fields:
        payload = _build_observation(patient_id, document_id, encounter_id, item, effective, doc_type=doc_type)
        if payload is None:
            continue
        norm_name, hash8, fp_key = _field_fingerprint(item)
        planned.append((norm_name, hash8, fp_key, payload))

    if not planned:
        return []

    created_map: dict[str, str] = dict(existing_by_field or {})
    pending = [entry for entry in planned if entry[2] not in created_map]
    if not pending:
        return [created_map[fp_key] for _, _, fp_key, _ in planned if fp_key in created_map]

    exchanger = deps.extras.get("exchanger")
    if exchanger is None:
        raise ShpError("dependency-unavailable")
    obo_token: str = exchanger.exchange(principal.token, "clinical")
    base = deps.settings.clinical_url.rstrip("/")
    http_client: httpx.Client | None = deps.extras.get("clinical_http")
    owns_client = http_client is None
    client = http_client or httpx.Client(timeout=10.0)
    created_ids: list[str] = []
    try:
        for norm_name, hash8, fp_key, payload in planned:
            existing_id = created_map.get(fp_key)
            if existing_id is not None:
                created_ids.append(existing_id)
                continue

            if check_existing:
                loinc_code = str(payload["code"]["coding"][0]["code"])
                found_id = find_existing_observation(
                    client,
                    base,
                    patient_id=patient_id,
                    document_id=document_id,
                    code=loinc_code,
                    token=obo_token,
                    expected_payload=payload,
                )
                if found_id is not None:
                    created_map[fp_key] = found_id
                    created_ids.append(found_id)
                    if on_created is not None:
                        on_created(created_map)
                    continue

            try:
                res = client.post(
                    f"{base}/fhir/Observation",
                    json=payload,
                    headers={
                        "Authorization": f"Bearer {obo_token}",
                        "Content-Type": "application/fhir+json",
                        "Idempotency-Key": f"ai6:{job_id}:{norm_name}:{hash8}",
                    },
                )
            except httpx.HTTPError as exc:
                raise ShpError("dependency-unavailable") from exc

            if res.status_code in (200, 201):
                obs_id: str | None = None
                try:
                    data = res.json()
                    if isinstance(data, dict) and data.get("id"):
                        obs_id = str(data["id"])
                except ValueError:
                    pass
                if not obs_id:
                    loc = res.headers.get("location", "")
                    if "/Observation/" in loc:
                        obs_id = loc.split("/Observation/", 1)[1].split("/", 1)[0]
                if obs_id:
                    created_map[fp_key] = obs_id
                    created_ids.append(obs_id)
                    if on_created is not None:
                        on_created(created_map)
                continue

            if res.status_code == 422:
                code, detail = _extract_error_code(res, default_code="value-out-of-range")
                raise _ClinicalUnprocessableError(code, detail)

            if res.status_code == 409:
                code, _ = _extract_error_code(res, default_code="invalid-state-transition")
                raise ShpError(
                    code
                    if code
                    in (
                        "invalid-state-transition",
                        "already-registered",
                        "slot-unavailable",
                        "slot-has-appointment",
                    )
                    else "invalid-state-transition"
                )

            if res.status_code in (401, 403, 404):
                default_auth_code = "not-found" if res.status_code == 404 else "forbidden"
                code, _ = _extract_error_code(res, default_code=default_auth_code)
                raise ShpError(
                    code
                    if code in ("forbidden", "no-care-relationship", "break-glass-required", "not-found")
                    else default_auth_code
                )
            if res.status_code == 400:
                code, _ = _extract_error_code(res, default_code="validation-failed")
                raise ShpError(code if code in ("validation-failed", "unsupported-parameter") else "validation-failed")
            raise ShpError("dependency-unavailable")
    finally:
        if owns_client:
            client.close()
    return created_ids


def _job_resource(extraction_id: str) -> str:
    """Audit resource for a job id taken from the path. A malformed id is never copied into the audit record."""
    return audit.path_resource("ExtractionJob", extraction_id)


def _require_roles_audited(
    d: Deps,
    p: Principal,
    request: Request,
    allowed: tuple[str, ...],
    *,
    action: str,
    resource: str,
) -> None:
    """An admin or dpo account that also holds a clinical role is refused on extraction routes.
    The bar comes from `contracts/authz/matrix.yaml` (header, line 30: admin/dpo may never touch clinical data)
    and `docs/03-architecture/detailed-design/15-authorization.md` §2 (deny by default). Refusing a combined role
    is this service's reading of that rule, not a rule the Java engine is known to share.
    Each refusal is audited (NFR-SEC5). A bare admin on the admin-only retry route follows the matrix."""
    barred = p.is_clinically_barred and bool(p.roles & CLINICAL_ROLES)
    if not p.has_any(allowed) or barred:
        safe_audit(
            d,
            p,
            request,
            action=action,
            resource=resource,
            outcome="denied",
            reason="clinical-role-barred" if barred else "forbidden-role",
        )
        raise ShpError("forbidden")


def _require_care_if_doctor(
    d: Deps,
    p: Principal,
    request: Request,
    patient_id: str,
    *,
    action: str,
    resource: str,
    allow_break_glass: bool = True,
) -> str:
    """Enforce Care relationship for doctors (nurses are allowed by role). Returns audit purposeOfUse."""
    if "nurse" in p.roles:
        return "TREAT"
    via = d.directory.care_via(p, patient_id)
    if via is None:
        safe_audit(
            d,
            p,
            request,
            action=action,
            resource=resource,
            outcome="denied",
            patient_id=_uuid_or_none(patient_id),
            purpose="TREAT",
            reason="no-care-relationship",
        )
        raise ShpError("no-care-relationship")
    if via == "break-glass" and not allow_break_glass:
        safe_audit(
            d,
            p,
            request,
            action=action,
            resource=resource,
            outcome="denied",
            patient_id=_uuid_or_none(patient_id),
            purpose="ETREAT",
            reason="break-glass-read-only",
        )
        raise ShpError("forbidden")
    return "ETREAT" if via == "break-glass" else "TREAT"


def register(app: FastAPI, deps: Callable[[], Deps], auth: Authenticator) -> None:
    r = APIRouter(prefix="/api/v1/ai")

    @r.get("/extractions")
    @failures_audited(deps, "search", "ExtractionJob", skip=("validation-failed",))
    def list_extractions(
        request: Request,
        p: Annotated[Principal, Depends(auth.principal)],
        status: str = Query(default=JobStatus.NEEDS_REVIEW.value),
        patient: str | None = Query(default=None),
        limit: int = Query(default=20, ge=1, le=100),
        cursor: str | None = Query(default=None),
    ) -> dict[str, Any]:
        d = deps()
        _require_roles_audited(
            d,
            p,
            request,
            ("doctor", "nurse"),
            action="search",
            resource="ExtractionJob",
        )
        if status not in VALID_STATUSES:
            raise ShpError("validation-failed", f"Invalid status: {status}")

        # A malformed patient id is refused before any access decision (contract: 400), so it is never sent to the
        # clinical care check or into an audit record, and a nurse gets the same answer as a doctor.
        patient_uuid: uuid.UUID | None = None
        if patient:
            try:
                patient_uuid = uuid.UUID(patient)
                # uuid.UUID also reads 31 digits plus a space or "_" as a number, which would name another patient.
                if not patient.lower().replace("-", "").rstrip("}").endswith(patient_uuid.hex):
                    raise ValueError(patient)
            except ValueError:
                raise ShpError("validation-failed", "Invalid patient: expected a UUID.") from None

        query: dict[str, Any] = {"status": status}
        is_nurse = "nurse" in p.roles
        # a bad cursor is a pure input error: refuse it before anything looks at a patient
        position = _decode_cursor(cursor) if cursor else None

        if patient_uuid is not None:
            if not is_nurse:
                _require_care_if_doctor(
                    d,
                    p,
                    request,
                    str(patient_uuid),
                    action="search",
                    resource=f"Patient/{patient_uuid}",
                )
            query["patientId"] = str(patient_uuid)

        if position:
            c_dt, c_id = position
            query["$or"] = [
                {"createdAt": {"$lt": c_dt}},
                {"createdAt": c_dt, "_id": {"$lt": c_id}},
            ]

        mongo_cursor = d.db[COLLECTION].find(query).sort([("createdAt", DESCENDING), ("_id", DESCENDING)])
        if is_nurse or patient:
            rows = list(mongo_cursor.limit(limit + 1))
        else:
            # Doctor without patient filter: fail closed and return only jobs for patients with Care access.
            care_cache: dict[str, bool] = {}
            rows = []
            for doc in mongo_cursor:
                pid = str(doc["patientId"])
                allowed = care_cache.get(pid)
                if allowed is None:
                    allowed = d.directory.care_via(p, pid) is not None
                    care_cache[pid] = allowed
                if allowed:
                    rows.append(doc)
                    if len(rows) > limit:
                        break

        has_more = len(rows) > limit
        page_rows = rows[:limit]
        next_cursor = (
            _encode_cursor(page_rows[-1]["createdAt"], str(page_rows[-1]["_id"])) if has_more and page_rows else None
        )
        items = [_format_summary(doc) for doc in page_rows]
        record_audit(
            d,
            p,
            request,
            action="search",
            resource="ExtractionJob",
            patient_id=_uuid_or_none(patient),
            reason=f"status={status} returned={len(page_rows)}"[:200],
        )
        return {
            "items": items,
            "nextCursor": next_cursor,
        }

    @r.get("/extractions/{extraction_id}")
    @failures_audited(deps, "read", lambda kw: _job_resource(kw["extraction_id"]))
    def get_extraction(
        request: Request,
        extraction_id: str,
        p: Annotated[Principal, Depends(auth.principal)],
    ) -> dict[str, Any]:
        d = deps()
        _require_roles_audited(
            d,
            p,
            request,
            ("doctor", "nurse"),
            action="read",
            resource=_job_resource(extraction_id),
        )
        job = get_job(d.db, extraction_id)
        if job is None:
            safe_audit(
                d,
                p,
                request,
                action="read",
                resource=_job_resource(extraction_id),
                outcome="denied",
                reason="not-found",
            )
            raise ShpError("not-found")
        request.state.patient_id = _uuid_or_none(str(job["patientId"]))
        purpose = _require_care_if_doctor(
            d,
            p,
            request,
            str(job["patientId"]),
            action="read",
            resource=_job_resource(extraction_id),
        )
        request.state.purpose = purpose
        out = _format_detail(job)
        record_audit(
            d,
            p,
            request,
            action="read",
            resource=_job_resource(extraction_id),
            patient_id=_uuid_or_none(str(job["patientId"])),
            purpose=purpose,
        )
        return out

    @r.post("/extractions/{extraction_id}/review", response_model=None)
    @failures_audited(deps, "update", lambda kw: _job_resource(kw["extraction_id"]))
    def review_extraction(
        request: Request,
        extraction_id: str,
        body: ReviewBody,
        p: Annotated[Principal, Depends(auth.principal)],
        idempotency_key: Annotated[str | None, Header()] = None,
    ) -> dict[str, Any] | JSONResponse:
        d = deps()
        _require_roles_audited(
            d,
            p,
            request,
            ("doctor", "nurse"),
            action="update",
            resource=_job_resource(extraction_id),
        )
        job = get_job(d.db, extraction_id)
        if job is None:
            safe_audit(
                d,
                p,
                request,
                action="update",
                resource=_job_resource(extraction_id),
                outcome="denied",
                reason="not-found",
            )
            raise ShpError("not-found")

        request.state.patient_id = _uuid_or_none(str(job["patientId"]))
        # Permission check MUST run before header validation or cached idempotency replay (06 §5.1).
        # Break-glass sessions are strictly read-only, so POST /review rejects break-glass with 403 forbidden.
        purpose = _require_care_if_doctor(
            d,
            p,
            request,
            str(job["patientId"]),
            action="update",
            resource=_job_resource(extraction_id),
            allow_break_glass=False,
        )

        patient_uuid = _uuid_or_none(str(job["patientId"]))
        request.state.purpose = purpose

        def refused(reason: str) -> None:
            """A refusal after the role and care checks (409, 422, 500) is still a decision on patient data: audited."""
            safe_audit(
                d,
                p,
                request,
                action="update",
                resource=_job_resource(extraction_id),
                outcome="error",
                patient_id=patient_uuid,
                purpose=purpose,
                reason=reason,
            )

        if not idempotency_key:
            refused("idempotency-key-required")
            raise ShpError("idempotency-key-required")

        dupes = _find_duplicate_field_names(body.fields)
        if dupes:
            detail = f"Duplicate field names are not allowed: {', '.join(dupes)}."
            info = ErrorInfo("validation-error", 422, "invalid", "Tên trường bị trùng lặp.", detail)
            refused("validation-error")
            return problem_response(request, info, detail)

        job_doc_type = _doc_type_of(job)
        if body.decision == "accepted":
            try:
                pre_enc = body.encounterId or (str(job["encounterId"]) if job.get("encounterId") else None)
                pre_now = utc_now()
                for item in body.fields:
                    _build_observation(
                        str(job["patientId"]),
                        str(job["documentId"]),
                        pre_enc,
                        item,
                        pre_now,
                        doc_type=job_doc_type,
                    )
            except _FieldValidationError as exc:
                info = ErrorInfo("validation-error", 422, "invalid", "Dữ liệu trường không hợp lệ.", exc.detail)
                refused("validation-error")
                return problem_response(request, info, exc.detail)

        idem = Idempotency(d.db)
        body_hash = request_hash(
            {
                "id": extraction_id,
                "decision": body.decision,
                "fields": [f.model_dump() for f in body.fields],
                "encounterId": body.encounterId,
            }
        )
        replay = idem.begin(p.subject, IDEM_SCOPE, idempotency_key, body_hash)
        if replay is not None:
            cached = dict(replay["body"])  # built before the record: a damaged entry is an error, not a success
            record_audit(
                d,
                p,
                request,
                action="update",
                resource=_job_resource(extraction_id),
                patient_id=patient_uuid,
                purpose=purpose,
                reason="idempotent-replay",
            )
            return cached

        lock_acquired = False
        lock_token: str | None = None
        try:
            now = utc_now()
            locked_job, has_prior_attempt = acquire_review_lock(d.db, extraction_id, reviewer=p.subject, now=now)
            lock_acquired = True
            lock_info = locked_job.get("reviewLock")
            if isinstance(lock_info, dict) and lock_info.get("token"):
                lock_token = str(lock_info["token"])
            if body.decision == "rejected":
                review_doc: dict[str, Any] = {
                    "reviewedBy": p.subject,
                    "reviewedAt": now,
                    "decision": "rejected",
                    "editedFields": [],
                    "acceptedFields": [],
                    "createdObservationIds": [],
                }
                updated = transition_status(
                    d.db,
                    extraction_id,
                    JobStatus.REVIEWING,
                    JobStatus.REJECTED,
                    set_fields={"review": review_doc, "reviewLock": None},
                    review_lock_token=lock_token,
                    now=now,
                )
                lock_acquired = False
            else:
                edited_fields = _compute_edited_fields(locked_job.get("fields") or [], body.fields)
                encounter_id = body.encounterId or locked_job.get("encounterId")
                raw_existing = locked_job.get("createdObservationsByField")
                existing_obs: dict[str, str] = (
                    {str(k): str(v) for k, v in raw_existing.items()} if isinstance(raw_existing, dict) else {}
                )
                created_obs_ids = _create_clinical_observations(
                    d,
                    p,
                    job_id=extraction_id,
                    patient_id=str(locked_job["patientId"]),
                    document_id=str(locked_job["documentId"]),
                    encounter_id=str(encounter_id) if encounter_id else None,
                    fields=body.fields,
                    effective=now,
                    doc_type=_doc_type_of(locked_job),
                    existing_by_field=existing_obs,
                    check_existing=has_prior_attempt,
                    on_created=lambda m: record_created_observation(d.db, extraction_id, m, lock_token=lock_token),
                )
                review_doc = {
                    "reviewedBy": p.subject,
                    "reviewedAt": now,
                    "decision": "accepted",
                    "editedFields": edited_fields,
                    "acceptedFields": [{"name": f.name, "value": f.value, "unit": f.unit} for f in body.fields],
                    "createdObservationIds": created_obs_ids,
                }
                updated = transition_status(
                    d.db,
                    extraction_id,
                    JobStatus.REVIEWING,
                    JobStatus.ACCEPTED,
                    set_fields={"review": review_doc, "reviewLock": None},
                    review_lock_token=lock_token,
                    now=now,
                )
                lock_acquired = False
            out = _format_detail(updated)
        except _ClinicalUnprocessableError as exc:
            if lock_acquired:
                release_review_lock(d.db, extraction_id, lock_token=lock_token)
            idem.abandon(p.subject, IDEM_SCOPE, idempotency_key)
            refused(_known_reason(exc.code))
            info = ErrorInfo(exc.code, 422, "business-rule", exc.detail, exc.detail)
            return problem_response(request, info, exc.detail)
        except InvalidStateTransitionError as exc:
            if lock_acquired:
                release_review_lock(d.db, extraction_id, lock_token=lock_token)
            idem.abandon(p.subject, IDEM_SCOPE, idempotency_key)
            refused("invalid-state-transition")
            raise ShpError("invalid-state-transition") from exc
        except Exception as exc:
            if lock_acquired:
                release_review_lock(d.db, extraction_id, lock_token=lock_token)
            idem.abandon(p.subject, IDEM_SCOPE, idempotency_key)
            audit_failure(
                d,
                p,
                request,
                exc,
                fallback="review-failed",
                action="update",
                resource=_job_resource(extraction_id),
                patient_id=patient_uuid,
                purpose=purpose,
            )
            request.state.audited = True
            raise

        idem.finish(p.subject, IDEM_SCOPE, idempotency_key, 200, out)
        record_audit(
            d,
            p,
            request,
            action="update",
            resource=_job_resource(extraction_id),
            patient_id=_uuid_or_none(str(job["patientId"])),
            purpose=purpose,
            reason=(
                f"ai-extraction-review decision={body.decision} edited={len(review_doc['editedFields'])} "
                f"observations={len(review_doc['createdObservationIds'])}"
            ),
        )
        return out

    @r.post("/extractions/{extraction_id}/retry")
    @failures_audited(deps, "update", lambda kw: _job_resource(kw["extraction_id"]))
    def retry_extraction(
        request: Request,
        extraction_id: str,
        p: Annotated[Principal, Depends(auth.principal)],
    ) -> dict[str, Any]:
        d = deps()
        _require_roles_audited(
            d,
            p,
            request,
            ("admin",),
            action="update",
            resource=_job_resource(extraction_id),
        )
        job = get_job(d.db, extraction_id)
        if job is None:
            safe_audit(
                d,
                p,
                request,
                action="update",
                resource=_job_resource(extraction_id),
                outcome="denied",
                reason="not-found",
            )
            raise ShpError("not-found")
        pid = str(job["patientId"])
        request.state.patient_id = _uuid_or_none(pid)
        try:
            consented = d.directory.has_ai_consent(pid)
        except ShpError:
            safe_audit(
                d,
                p,
                request,
                action="update",
                resource=_job_resource(extraction_id),
                outcome="error",
                patient_id=_uuid_or_none(pid),
                reason="consent-check-unavailable",
            )
            raise
        if not consented:
            safe_audit(
                d,
                p,
                request,
                action="update",
                resource=_job_resource(extraction_id),
                outcome="denied",
                patient_id=_uuid_or_none(pid),
                reason="consent-required",
            )
            raise ShpError("consent-required")
        try:
            updated = reset_for_retry(d.db, extraction_id)
        except JobNotFoundError as exc:
            safe_audit(
                d,
                p,
                request,
                action="update",
                resource=_job_resource(extraction_id),
                outcome="denied",
                patient_id=_uuid_or_none(pid),
                reason="not-found",
            )
            raise ShpError("not-found") from exc
        except InvalidStateTransitionError as exc:
            safe_audit(
                d,
                p,
                request,
                action="update",
                resource=_job_resource(extraction_id),
                outcome="error",
                patient_id=_uuid_or_none(pid),
                reason="invalid-state-transition",
            )
            raise ShpError("invalid-state-transition") from exc

        out = _format_summary(updated)
        record_audit(
            d,
            p,
            request,
            action="update",
            resource=_job_resource(extraction_id),
            patient_id=_uuid_or_none(str(updated["patientId"])),
            reason="ai-extraction-retry",
        )
        return out

    app.include_router(r)


main.EXTRA_ROUTERS.append(register)
