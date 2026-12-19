"""Labelled SYNTHETIC document set for extraction evaluation (AI-27; US-061, NFR-AI4).

Every document is generated deterministically from a fixed seed: fake names (marked "giả lập"), fake record numbers
(`SYN-…`), no real patient data. Each document carries the OCR text an engine would return, the gold docType/LOINC
code and the gold fields (`name`, `value`, `unit`, `required`), plus edge-case tags (abnormal values, missing optional
fields, varied Vietnamese units and formatting, low-quality OCR noise).

  python -m shp_ai.eval.extraction_dataset --out tests/data/extraction-dataset.v1.json   # regenerate the JSON
"""

import argparse
import json
import random
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any

VERSION = 1
SEED = 20261219
DEFAULT_PATH = Path(__file__).resolve().parents[3] / "tests" / "data" / "extraction-dataset.v1.json"

LAB_RESULT = "lab_result"
PRESCRIPTION = "prescription"
REFERRAL = "referral"
LOINC_BY_TYPE = {LAB_RESULT: "11502-2", PRESCRIPTION: "57833-6", REFERRAL: "57133-1"}
COUNTS = {LAB_RESULT: 24, PRESCRIPTION: 20, REFERRAL: 16}

FAKE_FAMILY = ("Nguyễn", "Trần", "Lê", "Phạm", "Hoàng", "Vũ", "Đặng", "Bùi")
FAKE_GIVEN = ("Văn Mẫu", "Thị Thử", "Minh Giả", "Thu Lập", "Quốc Demo", "Ngọc Ảo", "Hải Test", "Lan Mô")
FAKE_CLINICS = ("Phòng khám Đa khoa Giả lập A", "Bệnh viện Mô phỏng B", "Trung tâm Y tế Thử nghiệm C")

# name -> (labels, (display unit, canonical unit) variants, normal range, abnormal range, decimals)
LAB_TESTS: dict[
    str, tuple[tuple[str, ...], tuple[tuple[str, str], ...], tuple[float, float], tuple[float, float], int]
] = {
    "glucose": (
        ("Glucose (Đường huyết lúc đói)", "Đường huyết", "GLU"),
        (("mmol/L", "mmol/L"), ("mmol/l", "mmol/L")),
        (4.0, 6.0),
        (7.5, 18.0),
        1,
    ),
    "hba1c": (("HbA1c", "Hemoglobin A1c"), (("%", "%"),), (4.5, 5.9), (6.6, 11.5), 1),
    "hemoglobin": (
        ("Huyết sắc tố (Hemoglobin)", "HGB"),
        (("g/L", "g/L"), ("g/l", "g/L")),
        (120.0, 160.0),
        (70.0, 105.0),
        0,
    ),
    "creatinine": (
        ("Creatinin", "Creatinine máu"),
        (("µmol/L", "umol/L"), ("umol/l", "umol/L"), ("μmol/L", "umol/L")),
        (60.0, 110.0),
        (160.0, 420.0),
        0,
    ),
    "cholesterol": (
        ("Cholesterol toàn phần", "Cholesterol TP"),
        (("mmol/L", "mmol/L"),),
        (3.5, 5.1),
        (6.3, 9.0),
        1,
    ),
    "wbc": (
        ("Bạch cầu (WBC)", "Số lượng bạch cầu"),
        (("10^9/L", "10^9/L"), ("G/L", "10^9/L")),
        (4.0, 10.0),
        (12.5, 24.0),
        1,
    ),
    "platelets": (("Tiểu cầu (PLT)", "Số lượng tiểu cầu"), (("10^9/L", "10^9/L"),), (150.0, 400.0), (40.0, 110.0), 0),
    "potassium": (("Kali (K+)", "Kali máu"), (("mmol/L", "mmol/L"), ("mEq/L", "mEq/L")), (3.5, 5.0), (5.6, 6.8), 1),
    "sodium": (("Natri (Na+)", "Natri máu"), (("mmol/L", "mmol/L"),), (135.0, 145.0), (122.0, 131.0), 0),
}
OPTIONAL_LAB_FIELDS = frozenset({"blood_pressure"})

DRUGS: tuple[tuple[str, float, str], ...] = (
    ("Metformin", 500, "mg"),
    ("Amlodipin", 5, "mg"),
    ("Losartan", 50, "mg"),
    ("Atorvastatin", 20, "mg"),
    ("Paracetamol", 500, "mg"),
    ("Amoxicillin", 500, "mg"),
    ("Omeprazol", 20, "mg"),
    ("Salbutamol", 100, "mcg"),
    ("Insulin glargine", 10, "IU"),
    ("Siro ho Prospan", 5, "ml"),
)
FREQUENCIES = ("1 lần/ngày", "2 lần/ngày", "3 lần/ngày", "mỗi 8 giờ", "sáng 1 viên, tối 1 viên")
DURATIONS = ("7 ngày", "14 ngày", "30 ngày", "3 tháng")

SPECIALTIES = ("Tim mạch", "Nội tiết", "Thận - Tiết niệu", "Thần kinh", "Tiêu hóa", "Hô hấp", "Cơ xương khớp")
REASONS = (
    "Tăng huyết áp kháng trị",
    "Đái tháo đường type 2 kiểm soát kém",
    "Suy thận mạn giai đoạn 3",
    "Đau đầu kéo dài chưa rõ nguyên nhân",
    "Đau thượng vị tái phát",
    "Khó thở khi gắng sức",
    "Đau khớp gối hai bên",
)
URGENCY_LABELS = {
    "routine": ("Thường quy", "routine"),
    "urgent": ("Khẩn", "urgent"),
    "emergency": ("Cấp cứu", "emergency"),
}


@dataclass(frozen=True)
class ExpectedField:
    name: str
    value: Any
    unit: str | None
    required: bool

    def to_dict(self) -> dict[str, Any]:
        return {"name": self.name, "value": self.value, "unit": self.unit, "required": self.required}


@dataclass(frozen=True)
class LabelledDocument:
    id: str
    docType: str  # noqa: N815 - JSON field name
    loincCode: str  # noqa: N815
    ocrText: str  # noqa: N815
    expectedFields: list[ExpectedField]  # noqa: N815
    edgeCases: list[str] = field(default_factory=list)  # noqa: N815

    def to_dict(self) -> dict[str, Any]:
        return {
            "id": self.id,
            "docType": self.docType,
            "loincCode": self.loincCode,
            "ocrText": self.ocrText,
            "expectedFields": [f.to_dict() for f in self.expectedFields],
            "edgeCases": list(self.edgeCases),
        }


def _fmt(value: float, decimals: int, comma: bool) -> str:
    text = f"{value:.{decimals}f}"
    return text.replace(".", ",") if comma else text


def _header(rng: random.Random, title: str, idx: int) -> list[str]:
    name = f"{rng.choice(FAKE_FAMILY)} {rng.choice(FAKE_GIVEN)} (giả lập)"
    return [
        rng.choice(FAKE_CLINICS),
        title,
        f"Họ tên / Name: {name}",
        f"Mã BN / MRN: SYN-{idx:06d}",
        f"Ngày / Date: 2026-{rng.randint(1, 12):02d}-{rng.randint(1, 28):02d}",
    ]


def _noisy(line: str, rng: random.Random) -> str:
    """Mild OCR noise the reader still copes with: doubled spaces, stray punctuation, dot leaders."""
    variants = (
        line.replace(": ", " :  "),
        line.replace(": ", " ..... "),
        "  " + line + " ~",
        line.replace(": ", ":\t"),
    )
    return rng.choice(variants)


def _lab(idx: int, rng: random.Random) -> LabelledDocument:
    edge: list[str] = []
    names = rng.sample(sorted(LAB_TESTS), k=rng.randint(2, 4))
    abnormal = idx % 3 == 0
    comma = idx % 4 == 1
    noisy = idx % 5 == 2
    title = rng.choice(("PHIẾU KẾT QUẢ XÉT NGHIỆM", "KẾT QUẢ XÉT NGHIỆM SINH HÓA / LAB RESULT", "PHIEU XET NGHIEM"))
    lines = _header(rng, title, idx)
    expected: list[ExpectedField] = []
    for n in names:
        labels, units, normal, high, decimals = LAB_TESTS[n]
        lo, hi = high if abnormal else normal
        value = round(rng.uniform(lo, hi), decimals)
        display_unit, canonical = rng.choice(units)
        if display_unit != canonical:
            edge.append("unit-variant")
        line = f"{rng.choice(labels)}: {_fmt(value, decimals, comma)} {display_unit}"
        if abnormal:
            line += " (H)" if hi > normal[1] else " (L)"
        line += f"   CSBT: {_fmt(normal[0], decimals, False)} - {_fmt(normal[1], decimals, False)}"
        lines.append(_noisy(line, rng) if noisy else line)
        expected.append(ExpectedField(n, value, canonical, True))
    if idx % 2 == 0:
        sys_bp, dia_bp = (rng.randint(150, 175), rng.randint(95, 105)) if abnormal else (rng.randint(105, 130), 80)
        lines.append(f"Huyết áp: {sys_bp}/{dia_bp} mmHg")
        expected.append(ExpectedField("blood_pressure", f"{sys_bp}/{dia_bp}", "mmHg", False))
    else:
        edge.append("missing-optional")
    if idx % 8 == 5:
        # Low-quality scan: one optional line garbled beyond recognition; the gold label still lists it.
        lines.append("Hu?y~t  á.p: 1Z0/8O mmHg")
        expected.append(ExpectedField("blood_pressure", "120/80", "mmHg", False))
        edge.append("ocr-garbled-field")
    lines.append("Bác sĩ xét nghiệm: BS. Mẫu Giả Lập")
    if abnormal:
        edge.append("abnormal-values")
    if comma:
        edge.append("decimal-comma")
    if noisy:
        edge.append("ocr-noise")
    if title == "PHIEU XET NGHIEM":
        edge.append("no-diacritics")
    return LabelledDocument(
        f"lab-{idx:03d}", LAB_RESULT, LOINC_BY_TYPE[LAB_RESULT], "\n".join(lines), expected, sorted(set(edge))
    )


def _prescription(idx: int, rng: random.Random) -> LabelledDocument:
    edge: list[str] = []
    drug, dose, unit = DRUGS[idx % len(DRUGS)]
    english = idx % 4 == 3
    noisy = idx % 5 == 1
    lines = _header(rng, "PRESCRIPTION / ĐƠN THUỐC" if english else "ĐƠN THUỐC", idx)
    lines.append("Chẩn đoán: (giả lập) theo dõi ngoại trú")
    freq = rng.choice(FREQUENCIES)
    body = [
        f"{'Drug' if english else 'Tên thuốc'}: {drug}",
        f"{'Dose' if english else 'Liều dùng'}: {_fmt(dose, 0, False)} {unit}",
        f"{'Frequency' if english else 'Số lần'}: {freq}",
    ]
    expected = [
        ExpectedField("medication_name", drug, None, True),
        ExpectedField("dosage", float(dose), unit, True),
        ExpectedField("frequency", freq, None, True),
    ]
    if idx % 3 != 0:
        dur = rng.choice(DURATIONS)
        body.append(f"{'Duration' if english else 'Thời gian dùng'}: {dur}")
        expected.append(ExpectedField("duration", dur, None, False))
    else:
        edge.append("missing-optional")
    lines += [_noisy(b, rng) if noisy else b for b in body]
    lines.append("Bác sĩ kê đơn: BS. Thử Nghiệm (giả lập)")
    if english:
        edge.append("bilingual")
    if noisy:
        edge.append("ocr-noise")
    if unit != "mg":
        edge.append("unit-variant")
    return LabelledDocument(
        f"rx-{idx:03d}", PRESCRIPTION, LOINC_BY_TYPE[PRESCRIPTION], "\n".join(lines), expected, sorted(set(edge))
    )


def _referral(idx: int, rng: random.Random) -> LabelledDocument:
    edge: list[str] = []
    english = idx % 4 == 2
    noisy = idx % 5 == 3
    lines = _header(rng, "REFERRAL LETTER / GIẤY CHUYỂN TUYẾN" if english else "GIẤY CHUYỂN TUYẾN", idx)
    specialty = SPECIALTIES[idx % len(SPECIALTIES)]
    reason = REASONS[(idx * 3) % len(REASONS)]
    body = [
        f"{'Specialty' if english else 'Chuyên khoa'}: {specialty}",
        f"{'Reason' if english else 'Lý do chuyển'}: {reason}",
    ]
    expected = [ExpectedField("specialty", specialty, None, True), ExpectedField("reason", reason, None, True)]
    if idx % 4 != 0:
        urgency = ("routine", "urgent", "emergency")[idx % 3]
        vi_label, en_label = URGENCY_LABELS[urgency]
        body.append(f"{'Urgency' if english else 'Mức độ'}: {en_label if english else vi_label}")
        expected.append(ExpectedField("urgency", urgency, None, False))
        if urgency == "emergency":
            edge.append("abnormal-values")
    else:
        edge.append("missing-optional")
    lines += [_noisy(b, rng) if noisy else b for b in body]
    lines.append("Người chuyển: BS. Mô Phỏng (giả lập)")
    if english:
        edge.append("bilingual")
    if noisy:
        edge.append("ocr-noise")
    return LabelledDocument(
        f"ref-{idx:03d}", REFERRAL, LOINC_BY_TYPE[REFERRAL], "\n".join(lines), expected, sorted(set(edge))
    )


def generate() -> list[LabelledDocument]:
    rng = random.Random(SEED)  # noqa: S311 - deterministic synthetic data, not security-relevant
    docs: list[LabelledDocument] = []
    docs += [_lab(i, rng) for i in range(1, COUNTS[LAB_RESULT] + 1)]
    docs += [_prescription(i, rng) for i in range(1, COUNTS[PRESCRIPTION] + 1)]
    docs += [_referral(i, rng) for i in range(1, COUNTS[REFERRAL] + 1)]
    return docs


def to_json(docs: list[LabelledDocument]) -> str:
    payload = {
        "version": VERSION,
        "description": "SYNTHETIC labelled clinical documents for extraction eval (AI-27). No real patient data.",
        "seed": SEED,
        "documents": [d.to_dict() for d in docs],
    }
    return json.dumps(payload, ensure_ascii=False, indent=2) + "\n"


def load(path: Path = DEFAULT_PATH) -> list[LabelledDocument]:
    data = json.loads(path.read_text(encoding="utf-8"))
    return [
        LabelledDocument(
            id=d["id"],
            docType=d["docType"],
            loincCode=d["loincCode"],
            ocrText=d["ocrText"],
            expectedFields=[
                ExpectedField(f["name"], f["value"], f["unit"], bool(f["required"])) for f in d["expectedFields"]
            ],
            edgeCases=list(d.get("edgeCases", [])),
        )
        for d in data["documents"]
    ]


def main() -> None:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--out", type=Path, default=DEFAULT_PATH)
    a = ap.parse_args()
    a.out.parent.mkdir(parents=True, exist_ok=True)
    a.out.write_text(to_json(generate()), encoding="utf-8")
    print(f"wrote {a.out}")


if __name__ == "__main__":
    main()
