#!/usr/bin/env python3
"""Generate an OpenAPI 3.1 skeleton for each service from the endpoint tables in detailed-design/08..12.
Usage: python3 -I tools/contracts/gen_openapi.py   (overwrites contracts/openapi/<service>.yaml)

The skeleton has: paths, methods, operationId (= ID in the docs, e.g. S11), summary, permissions (x-roles), use case, standard errors.
It has NO request/response body schemas by default: devs take them from the docs (relevant section) and add them to OPERATIONS below while
implementing the endpoint (the YAML files are overwritten); validate_openapi.py rejects missing/extra endpoints relative to the docs. /internal/* endpoints get x-internal: true (the gateway does not route them).
"""
from __future__ import annotations

import json
import re
import sys
from pathlib import Path

import yaml

ROOT = Path(__file__).resolve().parents[2]
DOCS = ROOT / "docs/03-architecture/detailed-design"
OUT = ROOT / "contracts" / "openapi"

# (doc file, ID prefix) → service. One file may contain several services (11: notification, audit, ml).
SOURCES = [
    ("08-api-scheduling.md", {"S": "scheduling"}),
    ("09-api-clinical.md", {"C": "clinical"}),
    ("10-api-document.md", {"D": "document"}),
    ("11-api-notification-audit-ml.md", {"N": "notification", "A": "audit", "M": "ml"}),
    ("12-api-ai.md", {"AI": "ai"}),
]
ROW = re.compile(r"^\| ([A-Z]+)(\d+) \| (.+?) \| (.+?) \|(?: (.+?) \|)?(?: (.+?) \|)?\s*$")
OP = re.compile(r"`([A-Z]+) ([^`]+)`")

ROLE = {"P": "patient", "D": "doctor", "N": "nurse", "A": "admin", "DPO": "dpo"}
# Fallback for an audit row without a permission cell (section §2 of 11-api-notification-audit-ml.md).
DEFAULT_PERM = {"audit": "DPO, A"}
STD_ERRORS = {"400": "Bad request", "401": "Not authenticated", "403": "Insufficient permission (audited)", "404": "Not found",
              "409": "Conflict (version/idempotency)", "422": "Invalid data", "429": "Rate limit exceeded"}


def parse() -> dict[str, list[dict]]:
    by_service: dict[str, list[dict]] = {}
    for fname, prefixes in SOURCES:
        for line in (DOCS / fname).read_text(encoding="utf-8").splitlines():
            m = ROW.match(line)
            if not m or m.group(1) not in prefixes or not OP.search(m.group(3)):
                continue
            ops = OP.findall(m.group(3))
            for i, (method, path) in enumerate(ops):
                opid = f"{m.group(1)}{m.group(2)}" + (f"-{i + 1}" if len(ops) > 1 else "")
                by_service.setdefault(prefixes[m.group(1)], []).append({
                    "id": opid, "method": method.lower(), "path": path.strip(), "summary": m.group(4).strip(),
                    "perm": (m.group(5) or DEFAULT_PERM.get(prefixes[m.group(1)], "")).strip(), "doc": fname})
    return by_service


def roles_of(perm: str) -> list[str]:
    found = []
    for token in re.split(r"[;,]", perm):
        t = token.strip().split(" ")[0]
        if t in ROLE and ROLE[t] not in found:
            found.append(ROLE[t])
    return found


SCHEMAS = {
    # FHIR R4 OperationOutcome: error shape of every /fhir/** endpoint (07 §5)
    "OperationOutcome": {
        "type": "object",
        "required": ["resourceType", "issue"],
        "properties": {
            "resourceType": {"const": "OperationOutcome"},
            "issue": {
                "type": "array",
                "minItems": 1,
                "items": {
                    "type": "object",
                    "required": ["severity", "code"],
                    "properties": {
                        "severity": {"enum": ["fatal", "error", "warning", "information"]},
                        "code": {"type": "string", "description": "Code in 07 §5, e.g. validation-failed"},
                        "diagnostics": {"type": "string", "description": "vi/en translation, contains no submitted value"},
                        "details": {
                            "type": "object",
                            "properties": {
                                "text": {"type": "string"},
                                "coding": {
                                    "type": "array",
                                    "items": {
                                        "type": "object",
                                        "properties": {
                                            "system": {"type": "string"},
                                            "code": {"type": "string"},
                                            "display": {"type": "string"},
                                        },
                                    },
                                },
                            },
                        },
                    },
                },
            },
        },
    },
    # RFC 9457 Problem Details: error shape of every /api/** endpoint
    "Problem": {
        "type": "object",
        "required": ["type", "title", "status", "code"],
        "properties": {
            "type": {"type": "string", "format": "uri"},
            "title": {"type": "string", "description": "vi/en translation of the error code"},
            "status": {"type": "integer", "minimum": 400, "maximum": 599},
            "code": {"type": "string", "description": "Code in the ErrorCatalog (07 §5)"},
            "detail": {"type": "string"},
            "traceId": {"type": "string", "description": "Trace id for log correlation"},
        },
    },
}


# Parameter and body schemas of implemented endpoints, merged into the skeleton by (service, operationId).
# The action enum of the recorded audit event (E11), so A1 can filter on every action that can be stored.
AUDIT_ACTIONS = json.loads((ROOT / "contracts/events/audit/recorded.v1.json").read_text(encoding="utf-8"))[
    "properties"]["action"]["enum"]
AUDIT_OUTCOMES = ["success", "denied", "error"]
PURPOSES_OF_USE = ["TREAT", "ETREAT", "HOPERAT", "PATRQT"]


def string(**keywords: object) -> dict:
    return {"type": "string", **keywords}


def enum(values: list[str]) -> dict:
    return string(enum=list(values))  # a copy, so the YAML dump writes no anchors


def query_param(name: str, schema: dict, description: str, required: bool = False) -> dict:
    param = {"name": name, "in": "query", "required": required, "description": description, "schema": schema}
    if schema["type"] == "array":  # one comma-separated value; a repeated parameter is rejected
        param |= {"style": "form", "explode": False}
    return param


SERVICE_SCHEMAS = {"audit": {
    # 05-storage-audit-blob §1.1.
    "AuditRecord": {
        "type": "object",
        "required": ["eventId", "occurredAt", "service", "action", "outcome", "actor", "patientId", "resource"],
        "properties": {
            "eventId": string(format="uuid"),
            "occurredAt": string(format="date-time"),
            "service": string(),
            "action": enum(AUDIT_ACTIONS),
            "outcome": enum(AUDIT_OUTCOMES),
            "actor": {
                "type": "object",
                "required": ["subject", "role"],
                "properties": {"subject": string(), "role": enum(["patient", "doctor", "nurse", "admin", "dpo", "system"]),
                               "fhirUser": string()},
            },
            "onBehalfOf": string(pattern="^(Patient|Practitioner)/[A-Za-z0-9-]+$",
                                 description="Person the actor acted for; omitted without delegation"),
            "relationship": enum(["guardian", "proxy"]),
            "patientId": {"type": ["string", "null"], "format": "uuid"},
            "resource": string(),
            "purposeOfUse": enum(PURPOSES_OF_USE),
            "reason": {"type": ["string", "null"], "description": "Returned to dpo only; omitted for admin"},
            "traceId": string(),
            "client": {"type": "object", "properties": {"ip": string(description="Last octet masked"),
                                                        "userAgent": string(description="Shortened")}},
        },
    },
    "AuditEventPage": {
        "type": "object",
        "required": ["items", "nextCursor"],
        "properties": {
            "items": {"type": "array", "maxItems": 200, "items": {"$ref": "#/components/schemas/AuditRecord"}},
            "nextCursor": {"type": ["string", "null"], "description": "Opaque; null on the last page"},
        },
    },
    # 05-storage-audit-blob §1.3, A7 and A8.
    "PatientAccessLogItem": {
        "type": "object",
        "required": ["occurredAt", "actorRole", "actorName", "department", "action", "purposeOfUse", "emergencyAccess",
                     "dpoReviewStatus"],
        "properties": {
            "occurredAt": string(format="date-time"),
            "actorRole": enum(["doctor", "nurse"]),
            "actorName": {"type": ["string", "null"], "description": "Display name; null when it cannot be resolved"},
            "department": {"type": ["string", "null"]},
            "action": enum(AUDIT_ACTIONS),
            "purposeOfUse": enum(PURPOSES_OF_USE),
            "emergencyAccess": {"type": "boolean"},
            "dpoReviewStatus": {"type": ["string", "null"], "enum": ["pending", "reviewed", None],
                                "description": "Null for a row that is not an emergency access"},
        },
    },
    "PatientAccessLogPage": {
        "type": "object",
        "required": ["items", "nextCursor"],
        "properties": {
            "items": {"type": "array", "maxItems": 100, "items": {"$ref": "#/components/schemas/PatientAccessLogItem"}},
            "nextCursor": {"type": ["string", "null"], "description": "Opaque; null on the last page"},
        },
    },
}, "clinical": {
    "BreakGlassSessionList": {
        "type": "object",
        "required": ["items"],
        "properties": {"items": {"type": "array", "items": {
            "type": "object",
            "required": ["patientId", "expiresAt"],
            "properties": {"patientId": string(), "expiresAt": string(format="date-time")},
            "additionalProperties": False,
        }}},
    },
    # Internal lookups (09 §4). The examples are the bodies the consumers' contract tests read.
    "InternalIdentity": {
        "type": "object",
        "required": ["fhirUser", "roles", "disabled", "linkedProfiles"],
        "properties": {
            "fhirUser": string(pattern="^(Patient|Practitioner)/[A-Za-z0-9-]{1,64}$"),
            "roles": {"type": "array", "items": string(), "description": "Empty for a link written before roles were stored"},
            "disabled": {"type": "boolean"},
            "linkedProfiles": {"type": "array", "items": {
                "type": "object",
                "required": ["patientId", "relationship", "scope"],
                "properties": {
                    "patientId": string(),
                    "relationship": enum(["guardian", "proxy"]),
                    "scope": enum(["booking", "records", "full"]),
                    "expiresAt": {"type": ["string", "null"], "format": "date-time"},
                },
            }},
        },
    },
    "CareCheck": {
        "type": "object",
        "required": ["care"],
        "properties": {
            "care": {"type": "boolean"},
            "via": string(enum=["appointment", "encounter", "break-glass"], description="Only when care is true"),
            "validUntil": string(format="date-time", description="Only when care is true"),
        },
        "if": {"properties": {"care": {"const": True}}, "required": ["care"]},
        "then": {"required": ["via", "validUntil"]},
        "else": {"not": {"anyOf": [{"required": ["via"]}, {"required": ["validUntil"]}]}},
        "additionalProperties": False,
    },
    "PractitionerRoleSummary": {
        "type": "object",
        "required": ["id", "specialty", "code", "active"],
        "properties": {
            "id": string(),
            "specialty": {"type": ["string", "null"], "description": "Code of the specialty code system"},
            "code": {"type": ["string", "null"], "description": "Code of the practitioner-role code system"},
            "active": {"type": "boolean"},
        },
        "additionalProperties": False,
    },
    "PatientContact": {
        "type": "object",
        "required": ["phone", "email", "locale"],
        "properties": {
            "phone": {"type": ["string", "null"], "description": "E.164"},
            "email": {"type": ["string", "null"]},
            "locale": enum(["vi", "en"]),
        },
        "additionalProperties": False,
    },
    "PatientAgeBand": {
        "type": "object",
        "required": ["ageBand"],
        "properties": {"ageBand": string(pattern=r"^(\d{1,3}-\d{1,3}|unknown)$", description="unknown without a birth date")},
        "additionalProperties": False,
    },
}}


def ref(name: str) -> dict:
    return {"$ref": f"#/components/schemas/{name}"}


def internal_lookup(description: str, schema: dict, examples: dict[str, object], *, drop: tuple[str, ...] = ("400",),
                    parameters: tuple[dict, ...] = (), audited: bool = False) -> dict:
    """An internal read: no conflict, body or rate-limit errors; the answer is not to be stored by HTTP caches."""
    responses: dict[str, dict] = {"200": {
        "description": description,
        "headers": {"Cache-Control": {"required": True, "schema": {"const": "no-store"}}},
        "content": {"application/json": {
            "schema": schema, "examples": {name: {"value": value} for name, value in examples.items()}}},
    }}
    if not audited:
        responses["403"] = {
            "description": "Insufficient permission",
            "content": {"application/problem+json": {"schema": ref("Problem")}},
        }
    return {
        "parameters": list(parameters),
        "drop_responses": ["409", "422", "429", *drop],
        "responses": responses,
    }


def fhir_id() -> dict:
    return string(pattern="^[A-Za-z0-9-]{1,64}$")  # a new dict each time, so the YAML dump writes no anchors


DOCUMENT_UPLOAD_SESSION_SCHEMA = {
    "type": "object",
    "required": ["uploadId", "documentId", "upload"],
    "properties": {
        "uploadId": string(format="uuid"),
        "documentId": string(format="uuid"),
        "upload": {
            "type": "object",
            "required": ["method", "url", "headers", "expiresAt"],
            "properties": {
                "method": {"const": "PUT"},
                "url": string(format="uri-reference"),
                "headers": {
                    "type": "object",
                    "additionalProperties": string(),
                },
                "expiresAt": string(format="date-time"),
            },
        },
    },
}

OPERATIONS = {
    ("clinical", "C30"): internal_lookup(
        "The account's link, always read from the database", ref("InternalIdentity"),
        {"patient": {"fhirUser": "Patient/0192f8a4-6c1e-7b2a-9f00-1a2b3c4d5e01", "roles": ["patient"], "disabled": False,
                     "linkedProfiles": [{"patientId": "0192f8a4-6c1e-7b2a-9f00-1a2b3c4d5e02", "relationship": "proxy",
                                         "scope": "booking", "expiresAt": "2027-11-01T00:00:00Z"}]}}),
    ("clinical", "C34"): internal_lookup(
        "The patient's current consent for the purpose, read from the database on every call", {
            "type": "object", "required": ["patientId", "purpose", "granted", "version", "termsVersion", "recordedAt"],
            "additionalProperties": False,
            "properties": {"patientId": string(format="uuid"), "purpose": string(minLength=1, maxLength=64),
                           "granted": {"type": "boolean"}, "version": {"type": "integer", "minimum": 0},
                           "termsVersion": {"type": ["string", "null"]},
                           "recordedAt": {"type": ["string", "null"], "format": "date-time"}}},
        {"granted": {"patientId": "0192f8a4-6c1e-7b2a-9f00-1a2b3c4d5e02", "purpose": "ai-processing", "granted": True,
                     "version": 2, "termsVersion": "2026-06", "recordedAt": "2026-11-20T02:15:00Z"},
         "absent": {"patientId": "0192f8a4-6c1e-7b2a-9f00-1a2b3c4d5e02", "purpose": "ai-processing", "granted": False,
                    "version": 0, "termsVersion": None, "recordedAt": None}},
        drop=("404",),  # the handler never returns 404: an unknown patient is granted: false
        parameters=(query_param("purpose", {"type": "string", "enum": ["ai-processing"]},
                                "Processing purpose; ai-processing is the only value", required=True),)),
    ("clinical", "C37"): internal_lookup(
        "Whether the practitioner has care of the patient now", ref("CareCheck"),
        {"care": {"care": True, "via": "appointment", "validUntil": "2026-12-31T00:00:00Z"}, "none": {"care": False}},
        drop=("404",),  # an unknown practitioner or patient is care: false
        parameters=(query_param("practitioner", fhir_id(), "Practitioner id", required=True),
                    query_param("patient", fhir_id(), "Patient id", required=True))),
    ("clinical", "C38"): internal_lookup(
        "The practitioner's roles, inactive ones included; empty when there are none",
        {"type": "array", "items": ref("PractitionerRoleSummary")},
        {"roles": [{"id": "0192f8a4-6c1e-7b2a-9f00-1a2b3c4d5e03", "specialty": "cardiology", "code": "doctor", "active": True},
                   {"id": "0192f8a4-6c1e-7b2a-9f00-1a2b3c4d5e04", "specialty": "dermatology", "code": "doctor", "active": False}],
         "none": []}),
    ("clinical", "C39"): internal_lookup(
        "Contact information; every call is audited", ref("PatientContact"),
        {"contact": {"phone": "+84900000001", "email": "synthetic.patient@example.org", "locale": "vi"},
         "noEmail": {"phone": "+84900000002", "email": None, "locale": "en"}},
        audited=True),
    ("clinical", "C40"): internal_lookup(
        "The ten-year age band, counted in Vietnam time", ref("PatientAgeBand"),
        {"band": {"ageBand": "30-39"}, "unknown": {"ageBand": "unknown"}}),
    ("clinical", "C41"): internal_lookup(
        "The practitioner's display name and primary active department, for the access log", {
            "type": "object", "required": ["displayName", "department"], "additionalProperties": False,
            "properties": {"displayName": string(), "department": string()}},
        {"summary": {"displayName": "BS. Nguyen Minh Anh", "department": "Cardiology"}}),
    ("clinical", "C20"): {
        "drop_responses": ["200"],  # a session is created: 201, never 200
        "responses": {
            "201": {"description": "Break-glass session started",
                    "content": {"application/json": {"schema": {
                        "type": "object", "required": ["expiresAt"],
                        "properties": {"expiresAt": string(format="date-time")}, "additionalProperties": False}}}},
        },
    },
    ("clinical", "C31"): {
        "responses": {
            "200": {"description": "The caller's live break-glass sessions, soonest expiry first",
                    "content": {"application/json": {"schema": {"$ref": "#/components/schemas/BreakGlassSessionList"}}}},
        },
    },
    ("audit", "A1"): {
        "parameters": [
            query_param("from", string(format="date-time"), "Start of the range (inclusive)", required=True),
            query_param("to", string(format="date-time"), "End of the range (inclusive), at most 90 days after from",
                        required=True),
            query_param("patientId", string(format="uuid"), "Allowed for dpo only; 403 for admin"),
            query_param("actor", string(minLength=1, maxLength=256), "Actor subject or fhirUser"),
            query_param("action", {"type": "array", "items": enum(AUDIT_ACTIONS)}, "Comma-separated"),
            query_param("outcome", {"type": "array", "items": enum(AUDIT_OUTCOMES)}, "Comma-separated"),
            query_param("purposeOfUse", {"type": "array", "items": enum(PURPOSES_OF_USE)}, "Comma-separated"),
            query_param("limit", {"type": "integer", "minimum": 1, "maximum": 200, "default": 50}, "Page size"),
            query_param("cursor", string(minLength=1, maxLength=2048), "nextCursor of the previous page, same filters"),
        ],
        "responses": {
            "200": {"description": "Success",
                    "content": {"application/json": {"schema": {"$ref": "#/components/schemas/AuditEventPage"}}}},
            "503": {"description": "Audit query backend unavailable",
                    "content": {"application/problem+json": {"schema": {"$ref": "#/components/schemas/Problem"}}}},
        },
    },

    ("document", "D1"): {
        "success_status": "201",
        "parameters": [{
            "name": "Idempotency-Key",
            "in": "header",
            "required": True,
            "schema": string(minLength=8, maxLength=128, pattern="^[\\x21-\\x7E]{8,128}$"),
            "description": "Stable key for idempotent upload creation and replay: 8-128 printable ASCII "
                           "characters, no whitespace.",
        }],
        "requestBody": {
            "required": True,
            "content": {"application/json": {"schema": {
                "type": "object",
                "required": [
                    "patientId", "type", "fileName",
                    "contentType", "size", "sha256",
                ],
                "properties": {
                    "patientId": string(format="uuid"),
                    # Optional fields may be omitted or null (UploadRequest.text).
                    "encounterId": {"type": ["string", "null"], "format": "uuid"},
                    # LOINC document types accepted by UploadRequest.TYPES.
                    "type": enum(["11502-2", "18748-4", "57833-6", "57133-1", "34133-9", "51851-4"]),
                    "title": {"type": ["string", "null"], "minLength": 1, "maxLength": 200},
                    "description": {"type": ["string", "null"], "minLength": 1, "maxLength": 1000},
                    "fileName": string(minLength=1, maxLength=255),
                    "contentType": enum([
                        "application/pdf",
                        "image/jpeg",
                        "image/png",
                    ]),
                    "size": {
                        "type": "integer",
                        "minimum": 1,
                        "maximum": 20971520,
                    },
                    "sha256": string(
                        pattern="^[0-9a-f]{64}$",
                        description="SHA-256 checksum, 64 lowercase hexadecimal characters",
                    ),
                },
            }}},
        },
        "responses": {
            "201": {
                "description": "New upload session created",
                "content": {"application/json": {"schema": {
                    "$ref": "#/components/schemas/DocumentUploadSession"
                }}},
            },
            "200": {
                "description": "Idempotent replay: same ids, freshly signed upload link",
                "content": {"application/json": {"schema": {
                    "$ref": "#/components/schemas/DocumentUploadSession"
                }}},
            },
            "409": {
                "description": "Key reused with a different body, or invalid-state-transition: the upload session of this key is expired, completed or removed; start again with a new key",
                "content": {"application/problem+json": {"schema": {
                    "$ref": "#/components/schemas/Problem"
                }}},
            },
            "413": {
                "description": "Declared file size outside the allowed range",
                "content": {"application/problem+json": {"schema": {
                    "$ref": "#/components/schemas/Problem"
                }}},
            },
            "415": {
                "description": "Unsupported file content type",
                "content": {"application/problem+json": {"schema": {
                    "$ref": "#/components/schemas/Problem"
                }}},
            },
            "428": {
                "description": "Required Idempotency-Key is missing",
                "content": {"application/problem+json": {"schema": {
                    "$ref": "#/components/schemas/Problem"
                }}},
            },
        },
    },
    ("document", "D2"): {
        "success_status": "202",
        "responses": {
            "202": {"description": "Upload verified; the document is being scanned",
                    "content": {"application/json": {"schema": {
                        "type": "object", "required": ["documentId", "state"],
                        "properties": {"documentId": string(format="uuid"), "state": enum(["scanning"])}}}}},
        },
    },
    ("document", "D11"): {
        "description": (
            "Streams the document bytes when SHP_BLOB_SAME_ORIGIN_PROXY=true. Use the url returned by D5 unchanged: "
            "it is signed for one document and one caller and is valid for 5 minutes. "
            "A missing, altered or expired link, or a link issued to another user, returns 403 forbidden (audited)."
        ),
        "parameters": [
            query_param("exp", {"type": "integer", "format": "int64"}, "Link expiry in epoch milliseconds", required=True),
            query_param("sig", string(minLength=1),
                        "Unpadded base64url HMAC-SHA256 over the document id, the caller subject and exp", required=True),
        ],
    },
    ("audit", "A2"): {
        "description": (
            "Creates an asynchronous CSV export for a range of at most 366 days. "
            "At most three pending or running exports per user are allowed. "
            "A patientId filter requires Audit/read-patient permission. "
            "The export purpose is required and audited."
        ),
        "success_status": "202",
        "requestBody": {
            "required": True,
            "content": {
                "application/json": {
                    "schema": {
                        "type": "object",
                        "additionalProperties": False,
                        "required": ["from", "to", "format", "purpose"],
                        "properties": {
                            "from": string(format="date-time"),
                            "to": string(format="date-time"),
                            "patientId": {
                                "type": ["string", "null"],
                                "format": "uuid",
                            },
                            "format": enum(["csv"]),
                            "purpose": string(minLength=1, maxLength=500),
                        },
                    },
                },
            },
        },
        "responses": {
            "202": {
                "description": "Export accepted for background processing",
                "content": {
                    "application/json": {
                        "schema": {
                            "type": "object",
                            "required": ["exportId"],
                            "properties": {
                                "exportId": string(format="uuid"),
                            },
                        },
                    },
                },
            },
            "503": {
                "description": "Audit dependency unavailable",
                "content": {
                    "application/problem+json": {
                        "schema": {"$ref": "#/components/schemas/Problem"},
                    },
                },
            },
        },
    },
    ("audit", "A3"): {
        "description": (
            "Returns an export owned by the authenticated caller. "
            "A completed, unexpired export receives a read-only SAS link "
            "valid for at most five minutes. Current permissions are checked "
            "again before a link is issued."
        ),
        "responses": {
            "200": {
                "description": "Export status and download link when available",
                "content": {
                    "application/json": {
                        "schema": {
                            "type": "object",
                            "required": ["exportId", "status"],
                            "properties": {
                                "exportId": string(format="uuid"),
                                "status": enum([
                                    "PENDING", "RUNNING", "COMPLETED",
                                    "FAILED", "EXPIRED",
                                ]),
                                "downloadUrl": {
                                    "type": ["string", "null"],
                                    "format": "uri",
                                },
                                "downloadExpiresAt": {
                                    "type": ["string", "null"],
                                    "format": "date-time",
                                },
                                "expiresAt": {
                                    "type": ["string", "null"],
                                    "format": "date-time",
                                },
                                "rowCount": {
                                    "type": ["integer", "null"],
                                    "format": "int64",
                                    "minimum": 0,
                                    "maximum": 100000,
                                },
                                "errorCode": {
                                    "type": ["string", "null"],
                                },
                            },
                        },
                    },
                },
            },
            "503": {
                "description": "Audit dependency unavailable",
                "content": {
                    "application/problem+json": {
                        "schema": {"$ref": "#/components/schemas/Problem"},
                    },
                },
            },
        },
    },
    ("audit", "A5"): {
        "parameters": [query_param("limit", {"type": "integer", "minimum": 1, "maximum": 200, "default": 100}, "Page size")],
        "responses": {
            "200": {"description": "Sessions awaiting review, newest first",
                    "content": {"application/json": {"schema": {
                        "type": "object", "required": ["items"],
                        "properties": {"items": {"type": "array", "maxItems": 200, "items": {
                            "type": "object",
                            "required": ["id", "occurredAt", "status", "version"],
                            "properties": {
                                "id": string(),
                                "patientId": {"type": ["string", "null"]},
                                "actorSubject": {"type": ["string", "null"]},
                                "practitionerRef": {"type": ["string", "null"]},
                                "occurredAt": string(format="date-time"),
                                "status": enum(["new"]),
                                "version": {"type": "integer", "format": "int64"},
                                "reason": {"type": ["string", "null"], "description": "Returned to dpo only; omitted for admin"},
                            },
                        }}}}}}},
        },
    },
    ("audit", "A6"): {
        "parameters": [{"name": "If-Match", "in": "header", "required": True, "schema": string(),
                        "description": "ETag of the version under review"}],
        "requestBody": {"required": True, "content": {"application/json": {"schema": {
            "type": "object", "required": ["decision", "note"],
            "properties": {"decision": enum(["justified", "unjustified"]), "note": string(minLength=1, maxLength=1000)},
        }}}},
        "responses": {
            "200": {"description": "Review recorded",
                    "headers": {"ETag": {"required": True, "schema": string()}},
                    "content": {"application/json": {"schema": {
                        "type": "object",
                        "required": ["id", "status", "version", "decision", "note", "reviewedBy", "reviewedAt"],
                        "properties": {
                            "id": string(),
                            "status": enum(["acknowledged"]),
                            "version": {"type": "integer", "format": "int64"},
                            "decision": enum(["justified", "unjustified"]),
                            "note": string(),
                            "reviewedBy": string(),
                            "reviewedAt": string(format="date-time"),
                        },
                    }}}},
        } | {code: {"description": description, "content": {
            "application/problem+json": {"schema": {"$ref": "#/components/schemas/Problem"}}}}
            for code, description in (("412", "If-Match version conflict"), ("428", "Required precondition missing"))},
    },
} | {
    ("audit", op): {
        "parameters": [
            query_param("limit", {"type": "integer", "minimum": 1, "maximum": 100, "default": 20}, "Page size"),
            query_param("cursor", string(minLength=1, maxLength=2048), "nextCursor of the previous page"),
        ],
        "responses": {
            "200": {"description": "Accesses of the last 12 months, newest first",
                    "content": {"application/json": {"schema": {"$ref": "#/components/schemas/PatientAccessLogPage"}}}},
        },
    }
    for op in ("A7", "A8")
}


def build(service: str, ops: list[dict]) -> dict:
    paths: dict[str, dict] = {}
    for o in ops:
        internal = o["path"].startswith("/internal/")
        path = o["path"].split("?")[0]
        params = [{"name": n, "in": "path", "required": True, "schema": {"type": "string"}} for n in re.findall(r"\{([A-Za-z]+)\}", path)]
        fhir = path.startswith("/fhir/")
        err_ct = "application/fhir+json" if fhir else "application/problem+json"
        err_schema = "#/components/schemas/OperationOutcome" if fhir else "#/components/schemas/Problem"
        entry = {
            "operationId": o["id"], "summary": o["summary"], "tags": [service],
            "x-permission": o["perm"], "x-roles": roles_of(o["perm"]), "x-doc": f"detailed-design/{o['doc']}",
            "responses": {"200": {"description": "Success"}} | {
                code: {"description": d, "content": {err_ct: {"schema": {"$ref": err_schema}}}}
                for code, d in STD_ERRORS.items()},
        }
        extra = OPERATIONS.get((service, o["id"]), {})
        for field in ("description", "requestBody"):
            if field in extra:
                entry[field] = extra[field]
        success_status = extra.get("success_status", "200")
        if success_status != "200":
            entry["responses"].pop("200", None)
            entry["responses"] = {
                success_status: {"description": "Success"},
                **entry["responses"],
            }
        entry["responses"] |= extra.get("responses", {})
        for code in extra.get("drop_responses", []):
            entry["responses"].pop(code, None)
        params += extra.get("parameters", [])
        if params:
            entry["parameters"] = params
        if service == "scheduling" and o["id"] == "S15":
            slot = {"type": "object", "required": ["reference"], "properties": {
                "reference": {"type": "string", "pattern": r"^Slot/[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$"},
                "display": {"type": "string"}}, "additionalProperties": False}
            plain = {"type": "object", "required": ["slot"], "properties": {
                "slot": slot, "comment": {"type": ["string", "null"], "maxLength": 500}},
                "additionalProperties": False}
            parameters = {"type": "object", "required": ["resourceType", "parameter"], "properties": {
                "resourceType": {"const": "Parameters"},
                "parameter": {"type": "array", "minItems": 1, "maxItems": 2,
                    "contains": {"type": "object", "required": ["name"], "properties": {"name": {"const": "slot"}}},
                    "minContains": 1, "maxContains": 1, "items": {"oneOf": [
                    {"type": "object", "required": ["name", "valueReference"], "properties": {
                        "name": {"const": "slot"}, "valueReference": slot}},
                    {"type": "object", "required": ["name", "valueString"], "properties": {
                        "name": {"const": "comment"}, "valueString": {"type": "string", "maxLength": 500}}}]}}}}
            entry["parameters"].extend([
                {"name": name, "in": "header", "required": True, "schema": {"type": "string"}}
                for name in ("Idempotency-Key", "If-Match")])
            entry["requestBody"] = {"required": True, "content": {
                media: {"schema": {"oneOf": [plain, parameters]}}
                for media in ("application/fhir+json", "application/json")}}
            for code, description in (("200", "Idempotent replay returns the original appointment"),
                                      ("201", "New appointment created")):
                entry["responses"][code] = {"description": description,
                    "headers": {name: {"required": True, "schema": {"type": "string"}}
                                for name in ("ETag", "Location")},
                    "content": {"application/fhir+json": {"schema": {"type": "object",
                        "required": ["resourceType"], "properties": {"resourceType": {"const": "Appointment"}},
                        "description": "FHIR R4 Appointment resource"}}}}
            for code, description in (("412", "If-Match version conflict"), ("428", "Required precondition missing")):
                entry["responses"][code] = {"description": description, "content": {
                    err_ct: {"schema": {"$ref": err_schema}}}}
        if internal:
            entry["x-internal"] = True
            entry["security"] = [{"workloadIdentity": []}]
        paths.setdefault(path, {})[o["method"]] = entry
    return {
        "openapi": "3.1.0",
        "info": {"title": f"SHP {service} API", "version": "1.0.0",
                 "description": "Skeleton generated from the design docs; add request/response body schemas when implementing the endpoint task."},
        "servers": [{"url": "https://api.{env}.shp.example.org", "variables": {"env": {"default": "uat"}}}],
        "security": [{"oidc": []}],
        "paths": paths,
        "components": {"schemas": SCHEMAS | (
            SERVICE_SCHEMAS.get(service, {})
            | ({"DocumentUploadSession": DOCUMENT_UPLOAD_SESSION_SCHEMA}
               if service == "document" else {})
        ), "securitySchemes": {
            "oidc": {"type": "openIdConnect", "openIdConnectUrl": "https://login.example.org/.well-known/openid-configuration"},
            "workloadIdentity": {"type": "http", "scheme": "bearer", "description": "Workload identity token of the calling service (internal)"}}},
    }


def main() -> int:
    OUT.mkdir(parents=True, exist_ok=True)
    total = 0
    for service, ops in parse().items():
        (OUT / f"{service}.yaml").write_text(
            "# GENERATED BY tools/contracts/gen_openapi.py from docs/03-architecture/detailed-design/08..12. Add schemas under the operations.\n"
            + yaml.safe_dump(build(service, ops), allow_unicode=True, sort_keys=False, width=140), encoding="utf-8")
        total += len(ops)
        print(f"{service}: {len(ops)} operation")
    print(f"total {total}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
