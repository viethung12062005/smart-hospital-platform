"""Generate deterministic fake FHIR DocumentReference resources and PDF files."""

import random
from datetime import datetime, timedelta
from typing import Any

from tools.synthetic.generators.ids import UUID7Generator

DOCUMENT_COUNTS = {
    "small": 100,
    "medium": 5_000,
    "large": 50_000,
}

LOINC_DOCUMENT_SYSTEM = "http://loinc.org"
SYNTHETIC_BANNER = "SYNTHETIC TEST DATA - NOT REAL PATIENT RECORD"
SYNTHETIC_BANNER_VI_ASCII = "DU LIEU GIA - KHONG PHAI HO SO Y TE THAT"

DOCUMENT_TYPES = (
    ("11502-2", "Laboratory report", "Phiếu kết quả xét nghiệm"),
    ("18748-4", "Diagnostic imaging study", "Kết quả chẩn đoán hình ảnh"),
    ("57833-6", "Prescription for medication", "Đơn thuốc mô phỏng"),
    ("57133-1", "Referral note", "Phiếu chuyển tuyến"),
    ("34133-9", "Summarization of episode note", "Tóm tắt lượt khám"),
    ("51851-4", "Administrative note", "Tài liệu hành chính"),
)

CLINICAL_SECTIONS: dict[str, tuple[tuple[str, ...], ...]] = {
    "11502-2": (
        (
            "Section: CLINICAL LABORATORY REPORT (LAB RESULT)",
            "Glucose: 6.4 mmol/L",
            "HbA1c: 6.1 %",
            "Hemoglobin: 13.8 g/dL",
            "Creatinine: 82 umol/L",
            "Note: Synthetic laboratory panel for system verification only.",
        ),
        (
            "Section: CLINICAL LABORATORY REPORT (LAB RESULT)",
            "Glucose: 5.5 mmol/L",
            "HbA1c: 5.7 %",
            "Hemoglobin: 14.4 g/dL",
            "Creatinine: 76 umol/L",
            "Note: Synthetic fasting chemistry and hematology panel.",
        ),
        (
            "Section: CLINICAL LABORATORY REPORT (LAB RESULT)",
            "Glucose: 7.2 mmol/L",
            "HbA1c: 6.5 %",
            "Hemoglobin: 12.9 g/dL",
            "Creatinine: 94 umol/L",
            "Note: Synthetic follow-up metabolic panel.",
        ),
    ),
    "57833-6": (
        (
            "Section: OUTPATIENT PRESCRIPTION",
            "Medication: Amlodipine",
            "Dosage: 5 mg",
            "Frequency: 1 tablet once daily",
            "Duration: 30 days",
            "Note: Synthetic prescription - not valid for dispensing.",
        ),
        (
            "Section: OUTPATIENT PRESCRIPTION",
            "Medication: Metformin",
            "Dosage: 500 mg",
            "Frequency: 1 tablet twice daily",
            "Duration: 30 days",
            "Note: Synthetic prescription - not valid for dispensing.",
        ),
        (
            "Section: OUTPATIENT PRESCRIPTION",
            "Medication: Losartan",
            "Dosage: 50 mg",
            "Frequency: 1 tablet once daily",
            "Duration: 30 days",
            "Note: Synthetic prescription - not valid for dispensing.",
        ),
    ),
    "57133-1": (
        (
            "Section: CLINICAL REFERRAL NOTE",
            "Specialty: Cardiology",
            "Reason: Uncontrolled hypertension evaluation",
            "Urgency: routine",
            "Note: Synthetic outpatient specialty referral.",
        ),
        (
            "Section: CLINICAL REFERRAL NOTE",
            "Specialty: Endocrinology",
            "Reason: Type 2 diabetes glycemic management review",
            "Urgency: routine",
            "Note: Synthetic outpatient specialty referral.",
        ),
        (
            "Section: CLINICAL REFERRAL NOTE",
            "Specialty: Nephrology",
            "Reason: Persistent elevated creatinine assessment",
            "Urgency: urgent",
            "Note: Synthetic outpatient specialty referral.",
        ),
    ),
    "18748-4": (
        (
            "Section: DIAGNOSTIC IMAGING STUDY SUMMARY",
            "Modality: Chest Radiography (PA)",
            "Findings: Cardiomediastinal silhouette within synthetic normal limits; lungs clear.",
            "Impression: No acute cardiopulmonary abnormality on synthetic study.",
        ),
        (
            "Section: DIAGNOSTIC IMAGING STUDY SUMMARY",
            "Modality: Abdominal Ultrasound",
            "Findings: Normal synthetic liver echotexture; no biliary dilatation.",
            "Impression: Unremarkable synthetic abdominal ultrasound.",
        ),
    ),
    "34133-9": (
        (
            "Section: EPISODE OF CARE SUMMARY",
            "Chief Complaint: Routine chronic condition follow-up",
            "Assessment: Stable essential hypertension on synthetic regimen",
            "Plan: Continue outpatient monitoring and follow-up in 4 weeks",
        ),
        (
            "Section: EPISODE OF CARE SUMMARY",
            "Chief Complaint: Fatigue and glycemic check",
            "Assessment: Outpatient metabolic review (synthetic visit)",
            "Plan: Reinforce lifestyle counseling and repeat laboratory panel",
        ),
    ),
    "51851-4": (
        (
            "Section: CLINICAL ADMINISTRATIVE SUMMARY",
            "Category: Outpatient registration verification",
            "Summary: Synthetic administrative record generated for workflow testing.",
            "Status: Verified synthetic fixture",
        ),
    ),
}

DEFAULT_CLINICAL_SECTION: tuple[tuple[str, ...], ...] = (
    (
        "Section: SYNTHETIC CLINICAL SUMMARY",
        "Summary: Synthetic clinical document generated for automated platform testing.",
        f"Notice: {SYNTHETIC_BANNER}",
    ),
)


def _escape_pdf_text(value: str) -> str:
    """Escape ASCII text for a PDF literal string."""
    ascii_safe = value.encode("ascii", errors="replace").decode("ascii")
    return ascii_safe.replace("\\", "\\\\").replace("(", "\\(").replace(")", "\\)")


def _make_pdf(
    *,
    document_id: str,
    code: str,
    display: str,
    patient_id: str,
    practitioner_id: str,
    encounter_id: str,
    uploaded_at: str,
    clinical_lines: tuple[str, ...],
    sequence: int,
) -> bytes:
    """Build a deterministic, single-page %PDF-1.4 document with extractable text."""
    header_lines = (
        SYNTHETIC_BANNER,
        SYNTHETIC_BANNER_VI_ASCII,
    )
    metadata_lines = (
        f"Document Type: {display} (LOINC {code})",
        f"Document ID: {document_id}",
        f"Patient: Patient/{patient_id}",
        f"Author: Practitioner/{practitioner_id}",
        f"Encounter: Encounter/{encounter_id}",
        f"Date: {uploaded_at}",
        f"Synthetic Sequence: {sequence}",
    )

    stream_ops: list[str] = [
        "BT",
        "/F2 14 Tf",
        "48 740 Td",
        "20 TL",
    ]
    for idx, line in enumerate(header_lines):
        if idx > 0:
            stream_ops.append("T*")
        stream_ops.append(f"({_escape_pdf_text(line)}) Tj")

    stream_ops.extend(
        [
            "/F1 11 Tf",
            "16 TL",
            "T*",
            "(------------------------------------------------------------) Tj",
        ]
    )
    for line in metadata_lines:
        stream_ops.append("T*")
        stream_ops.append(f"({_escape_pdf_text(line)}) Tj")

    stream_ops.extend(
        ["T*", "(------------------------------------------------------------) Tj"]
    )
    for line in clinical_lines:
        stream_ops.append("T*")
        stream_ops.append(f"({_escape_pdf_text(line)}) Tj")

    stream_ops.extend(
        [
            "T*",
            "(------------------------------------------------------------) Tj",
            "T*",
            f"({_escape_pdf_text(SYNTHETIC_BANNER)}) Tj",
            "ET",
        ]
    )

    stream_bytes = ("\n".join(stream_ops) + "\n").encode("ascii")

    objects: list[bytes] = [
        b"<< /Type /Catalog /Pages 2 0 R >>",
        b"<< /Type /Pages /Kids [3 0 R] /Count 1 >>",
        (
            b"<< /Type /Page /Parent 2 0 R /MediaBox [0 0 612 792] "
            b"/Resources << /Font << /F1 4 0 R /F2 5 0 R >> >> "
            b"/Contents 6 0 R >>"
        ),
        b"<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>",
        b"<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica-Bold >>",
        (
            f"<< /Length {len(stream_bytes)} >>\nstream\n".encode("ascii")
            + stream_bytes
            + b"endstream"
        ),
    ]

    output = bytearray(b"%PDF-1.4\n")
    offsets: list[int] = [0]
    for obj_number, body in enumerate(objects, start=1):
        offsets.append(len(output))
        output.extend(f"{obj_number} 0 obj\n".encode("ascii"))
        output.extend(body)
        output.extend(b"\nendobj\n")

    xref_offset = len(output)
    total_entries = len(objects) + 1
    output.extend(f"xref\n0 {total_entries}\n".encode("ascii"))
    output.extend(b"0000000000 65535 f \n")
    for offset in offsets[1:]:
        output.extend(f"{offset:010d} 00000 n \n".encode("ascii"))

    output.extend(
        (
            f"trailer\n<< /Size {total_entries} /Root 1 0 R >>\n"
            f"startxref\n{xref_offset}\n%%EOF\n"
        ).encode("ascii")
    )
    return bytes(output)


def generate_documents(
    scale: str,
    seed: int,
    patients: list[dict[str, Any]],
    practitioners: list[dict[str, Any]],
    encounters: list[dict[str, Any]],
) -> tuple[list[dict[str, Any]], dict[str, bytes]]:
    """Generate DocumentReference resources and their synthetic PDF contents.

    Returns:
        A tuple containing:
        - DocumentReference resources.
        - A mapping of relative file paths to binary %PDF-1.4 contents.
    """
    if scale not in DOCUMENT_COUNTS:
        raise ValueError(f"Scale không hợp lệ: {scale}")

    if not patients:
        raise ValueError("Danh sách Patient không được rỗng")

    if not practitioners:
        raise ValueError("Danh sách Practitioner không được rỗng")

    count = DOCUMENT_COUNTS[scale]

    rng = random.Random(seed + 100_000)
    document_ids = UUID7Generator(seed=seed + 100_000)

    patient_by_id = {patient["id"]: patient for patient in patients}

    practitioner_by_id = {
        practitioner["id"]: practitioner for practitioner in practitioners
    }

    # Build valid encounter-to-patient and encounter-to-practitioner links.
    encounter_context: list[tuple[dict[str, Any], str, str]] = []

    for encounter in encounters:
        patient_ref = encounter["subject"]["reference"]
        patient_id = patient_ref.split("/", 1)[1]

        if patient_id not in patient_by_id:
            raise ValueError(
                f"Encounter tham chiếu Patient không tồn tại: {patient_id}"
            )

        participants = encounter.get("participant", [])
        if not participants:
            continue

        practitioner_ref = participants[0]["individual"]["reference"]
        practitioner_id = practitioner_ref.split("/", 1)[1]

        if practitioner_id not in practitioner_by_id:
            raise ValueError(
                f"Encounter tham chiếu Practitioner không tồn tại: {practitioner_id}"
            )

        encounter_context.append((encounter, patient_id, practitioner_id))

    if not encounter_context:
        raise ValueError("Cần ít nhất một Encounter hợp lệ để sinh tài liệu")

    references: list[dict[str, Any]] = []
    files: dict[str, bytes] = {}

    for index in range(count):
        document_id = str(document_ids.next())

        encounter, patient_id, practitioner_id = rng.choice(encounter_context)

        code, display, title = rng.choice(DOCUMENT_TYPES)
        section_variants = CLINICAL_SECTIONS.get(code, DEFAULT_CLINICAL_SECTION)
        clinical_lines = rng.choice(section_variants)

        # Use the encounter start as the simulated upload time.
        encounter_start = datetime.fromisoformat(encounter["period"]["start"])
        uploaded_at = encounter_start + timedelta(minutes=rng.randint(1, 180))

        relative_path = f"documents/{document_id}.pdf"

        pdf_content = _make_pdf(
            document_id=document_id,
            code=code,
            display=display,
            patient_id=patient_id,
            practitioner_id=practitioner_id,
            encounter_id=str(encounter["id"]),
            uploaded_at=uploaded_at.isoformat(),
            clinical_lines=clinical_lines,
            sequence=index + 1,
        )

        content_size = len(pdf_content)
        files[relative_path] = pdf_content

        reference = {
            "resourceType": "DocumentReference",
            "id": document_id,
            "status": "current",
            "docStatus": "final",
            "type": {
                "coding": [
                    {
                        "system": LOINC_DOCUMENT_SYSTEM,
                        "code": code,
                        "display": display,
                    }
                ],
                "text": title,
            },
            "subject": {
                "reference": f"Patient/{patient_id}",
            },
            "date": uploaded_at.isoformat(),
            "author": [
                {
                    "reference": f"Practitioner/{practitioner_id}",
                }
            ],
            "content": [
                {
                    "attachment": {
                        "contentType": "application/pdf",
                        "url": relative_path,
                        "size": content_size,
                        "title": title,
                    }
                }
            ],
            "context": {
                "encounter": [
                    {
                        "reference": f"Encounter/{encounter['id']}",
                    }
                ],
            },
        }

        references.append(reference)

    return references, files
