"""AIP-14: labelled person names in document extraction are masked before any provider call, restored in output,
and fail closed if masking raises an error."""

import json
import re
import time
import unicodedata
import uuid
from collections.abc import Callable, Sequence
from typing import Any

import pytest

from shp_ai.deps import Deps
from shp_ai.extraction import (
    DOC_TYPE_LAB_RESULT,
    DOC_TYPE_REFERRAL,
    ExtractionPipeline,
    FakeDocumentFetcher,
    FakeOcrEngine,
    JobStatus,
    OcrResult,
    extract_document,
    get_job,
    ingest_document_uploaded,
)
from shp_ai.extraction.names import extract_labelled_names
from shp_ai.llm_config import DEFAULT, build_router
from shp_platform.llm import ChatMessage, FakeProvider, Router
from shp_platform.pii import Redactor

from .conftest import fake_providers
from .test_extraction_pipeline import TRACER, _uploaded_event


def _sent(*providers: FakeProvider) -> str:
    return "\n".join(m.content for p in providers for call in p.received for m in call)


def _extraction_router(*providers: FakeProvider) -> Router:
    return build_router(DEFAULT, list(providers), budget=None)


def _lab_reply(msgs: Sequence[ChatMessage]) -> str:
    return json.dumps(
        {
            "classification": {"docType": DOC_TYPE_LAB_RESULT, "category": "lab_result", "confidence": 0.96},
            "fields": [
                {"name": "glucose", "value": 6.8, "unit": "mmol/L", "confidence": 0.94, "page": 1, "bbox": None}
            ],
        },
        ensure_ascii=False,
    )


def _referral_echo_reply(msgs: Sequence[ChatMessage]) -> str:
    """Return a referral whose reason echoes the masked patient token seen in the prompt."""
    content = msgs[-1].content
    match = re.search(r"Họ và tên:\s*(\[PERSON_\d+\])", content)
    token = match.group(1) if match else "unknown"
    return json.dumps(
        {
            "classification": {"docType": DOC_TYPE_REFERRAL, "category": "referral", "confidence": 0.95},
            "fields": [
                {"name": "specialty", "value": "Tim mạch", "unit": None, "confidence": 0.95, "page": 1, "bbox": None},
                {
                    "name": "reason",
                    "value": f"Chuyển tuyến cho {token} do tăng huyết áp",
                    "unit": None,
                    "confidence": 0.93,
                    "page": 1,
                    "bbox": None,
                },
            ],
        },
        ensure_ascii=False,
    )


@pytest.mark.parametrize(
    ("label", "name"),
    [
        ("Họ tên", "Nguyễn Văn An"),
        ("Họ và tên", "Trần Thị Hoa"),
        ("Tên bệnh nhân", "Lê Minh Quân"),
        ("Bệnh nhân", "Phạm Thị Mai"),
        ("BN", "Hoàng Văn Dũng"),
        ("Patient", "Nguyen Thi Lan"),
        ("Patient name", "Tran Van Binh"),
        ("Full name", "Le Quoc Huy"),
        ("Bác sĩ", "BS. Vũ Ngọc Sơn"),
        ("BS", "Đặng Thu Trang"),
        ("Người nhà", "Bùi Văn Hải"),
        ("Họ tên / Name", "Lê Thu Lập (giả lập)"),
        ("Bác sĩ xét nghiệm", "BS. Mẫu Giả Lập"),
        ("Bác sĩ kê đơn", "BS. Thử Nghiệm (giả lập)"),
        ("Người chuyển", "BS. Mô Phỏng (giả lập)"),
    ],
)
def test_labelled_names_are_extracted_and_masked_before_provider_call(label: str, name: str) -> None:
    ocr_text = f"PHIẾU XÉT NGHIỆM\n{label}: {name}\nGlucose: 6.8 mmol/L\n"
    ds = FakeProvider("deepseek", reply=_lab_reply)
    out = extract_document(_extraction_router(ds), ocr_text, source_doc_type=DOC_TYPE_LAB_RESULT)

    assert out.fallback is None
    assert out.fields[0]["name"] == "glucose"
    assert out.fields[0]["value"] == 6.8
    captured = _sent(ds)
    core = name.removeprefix("BS. ").replace(" (giả lập)", "")
    assert core not in captured
    assert "[PERSON_1]" in captured
    assert "Glucose: 6.8 mmol/L" in captured


@pytest.mark.parametrize(
    "line",
    [
        "Họ tên: Nguyễn Thị Hoà",
        "ho ten: nguyen thi hoa",
        "HỌ VÀ TÊN: NGUYỄN THỊ HÒA",
        "HO VA TEN: NGUYEN THI HOA",
        "ten benh nhan: Nguyen Thi Hoa",
        "BENH NHAN: NGUYEN THI HOA",
        "bac si: Nguyen Thi Hoa",
        "NGUOI NHA: Nguyen Thi Hoa",
        f"Họ tên: {unicodedata.normalize('NFD', 'Nguyễn Thị Hoà')}",
    ],
)
def test_diacritics_and_case_variants_are_masked(line: str) -> None:
    ocr_text = f"PHIẾU XÉT NGHIỆM\n{line}\nGlucose: 6.8 mmol/L"
    ds = FakeProvider("deepseek", reply=_lab_reply)
    extract_document(_extraction_router(ds), ocr_text, source_doc_type=DOC_TYPE_LAB_RESULT)

    captured = _sent(ds)
    assert "nguyen thi hoa" not in captured.lower()
    assert "nguyễn thị hoà" not in unicodedata.normalize("NFC", captured).lower()
    assert "nguyễn thị hòa" not in unicodedata.normalize("NFC", captured).lower()
    assert "[PERSON_1]" in captured
    assert "Glucose: 6.8 mmol/L" in captured


@pytest.mark.parametrize(
    ("ocr_text", "expected_name"),
    [
        ("| Họ tên | Nguyễn Văn An | Tuổi | 45 |\nGlucose: 6.8 mmol/L", "Nguyễn Văn An"),
        ("Patient name\tNguyen Van An\tAge\t45\nGlucose: 6.8 mmol/L", "Nguyen Van An"),
        ("Full name    Trần Văn Bình    Sex    Male\nGlucose: 6.8 mmol/L", "Trần Văn Bình"),
        ("Họ tên | Năm sinh | Giới tính\nNguyễn Văn An | 1980 | Nam\nGlucose: 6.8 mmol/L", "Nguyễn Văn An"),
        ("Họ tên\tTuổi\tGiới tính\nTrần Thị Mai\t45\tNữ\nGlucose: 6.8 mmol/L", "Trần Thị Mai"),
        ("Họ và tên:\nNGUYỄN THỊ HOÀ\nGlucose: 6.8 mmol/L", "NGUYỄN THỊ HOÀ"),
        ("Patient Name\nTran Van Binh\nGlucose: 6.8 mmol/L", "Tran Van Binh"),
        ("Họ tên: Nguyễn Văn An, 45 tuổi, Nam\nGlucose: 6.8 mmol/L", "Nguyễn Văn An"),
        ("Bệnh nhân: Lê Minh Quân - Tuổi: 52\nGlucose: 6.8 mmol/L", "Lê Minh Quân"),
    ],
)
def test_table_columns_and_next_line_values_are_masked(ocr_text: str, expected_name: str) -> None:
    ds = FakeProvider("deepseek", reply=_lab_reply)
    extract_document(_extraction_router(ds), ocr_text, source_doc_type=DOC_TYPE_LAB_RESULT)

    captured = _sent(ds)
    assert expected_name not in captured
    assert "[PERSON_1]" in captured
    assert "Glucose: 6.8 mmol/L" in captured


def test_repeated_full_name_occurrences_are_all_masked() -> None:
    ocr_text = (
        "GIẤY CHUYỂN TUYẾN\n"
        "Họ và tên: Nguyễn Văn An\n"
        "Bác sĩ: BS. Trần Văn Bình\n"
        "Người nhà: Lê Thị Mai\n"
        "Ghi chú: Bệnh nhân Nguyễn Văn An (NGUYEN VAN AN) nhập viện do tăng huyết áp.\n"
        "Bác sĩ Trần Văn Bình đã trao đổi với Lê Thị Mai.\n"
        "Glucose: 6.8 mmol/L\n"
    )
    ds = FakeProvider("deepseek", reply=_referral_echo_reply)
    out = extract_document(_extraction_router(ds), ocr_text, source_doc_type=DOC_TYPE_REFERRAL)

    captured = _sent(ds)
    for forbidden in ("Nguyễn Văn An", "NGUYEN VAN AN", "Trần Văn Bình", "Lê Thị Mai"):
        assert forbidden not in captured
    assert "[PERSON_1]" in captured
    assert "Glucose: 6.8 mmol/L" in captured
    # Output restores the masked name where the router restores placeholders
    reason_field = next(f for f in out.fields if f["name"] == "reason")
    assert "Nguyễn Văn An" in reason_field["value"]
    assert "[PERSON_" not in reason_field["value"]


def test_false_positives_preserve_clinical_content() -> None:
    ocr_text = (
        "PHIẾU XÉT NGHIỆM\n"
        "Bệnh nhân nam 45 tuổi\n"
        "Bệnh nhân: nam 45 tuổi\n"
        "Bệnh nhân đau ngực khi gắng sức, khó thở\n"
        "Patient presents with chest pain and fever\n"
        "Người nhà khai bệnh nhân sốt 2 ngày\n"
        "Họ tên:\n"
        "Mã BN: SYN-0001\n"
        "Glucose: 6.8 mmol/L\n"
        "HbA1c: 7.2 %\n"
        "Hemoglobin: 131 g/L\n"
        "Creatinin: 108 umol/L\n"
        "Cholesterol TP: 5.1 mmol/L\n"
        "Huyết áp: 135/85 mmHg\n"
        "Natri: 138 mEq/L\n"
        "Bạch cầu (WBC): 8.3 10^9/L\n"
        "Tiểu cầu: 264 G/L\n"
    )
    assert extract_labelled_names(ocr_text) == ()

    ds = FakeProvider("deepseek", reply=_lab_reply)
    extract_document(_extraction_router(ds), ocr_text, source_doc_type=DOC_TYPE_LAB_RESULT)
    captured = _sent(ds)
    assert "[PERSON_" not in captured
    for expected in (
        "Bệnh nhân nam 45 tuổi",
        "Bệnh nhân: nam 45 tuổi",
        "Glucose: 6.8 mmol/L",
        "HbA1c: 7.2 %",
        "Hemoglobin: 131 g/L",
        "Creatinin: 108 umol/L",
        "Cholesterol TP: 5.1 mmol/L",
        "Huyết áp: 135/85 mmHg",
        "Natri: 138 mEq/L",
        "Bạch cầu (WBC): 8.3 10^9/L",
        "Tiểu cầu: 264 G/L",
    ):
        assert expected in captured


def test_mixed_labelled_name_and_clinical_prose_keeps_clinical_content() -> None:
    ocr_text = (
        "PHIẾU XÉT NGHIỆM\nHọ tên: Nguyễn Văn An\nBệnh nhân nam 45 tuổi, theo dõi tăng huyết áp\nGlucose: 6.8 mmol/L\n"
    )
    ds = FakeProvider("deepseek", reply=_lab_reply)
    extract_document(_extraction_router(ds), ocr_text, source_doc_type=DOC_TYPE_LAB_RESULT)

    captured = _sent(ds)
    assert "Nguyễn Văn An" not in captured
    assert "[PERSON_1]" in captured
    assert "Bệnh nhân nam 45 tuổi, theo dõi tăng huyết áp" in captured
    assert "Glucose: 6.8 mmol/L" in captured


def test_fallback_provider_also_receives_masked_text() -> None:
    ds = FakeProvider("deepseek", reply=lambda _msgs: "not-json")
    gm = FakeProvider("gemini", reply=_lab_reply)
    ocr_text = "Họ tên: Nguyễn Thị Hoà\nGlucose: 6.8 mmol/L"

    out = extract_document(_extraction_router(ds, gm), ocr_text, source_doc_type=DOC_TYPE_LAB_RESULT)
    assert out.fallback is None
    assert len(ds.received) == 1 and len(gm.received) == 1
    assert "Nguyễn Thị Hoà" not in _sent(ds, gm)
    assert "[PERSON_1]" in _sent(ds) and "[PERSON_1]" in _sent(gm)


def test_masking_error_fails_closed_without_calling_provider(monkeypatch: pytest.MonkeyPatch, make_deps: Any) -> None:
    def boom(_text: str) -> tuple[str, ...]:
        raise RuntimeError("name detector exploded")

    monkeypatch.setattr("shp_ai.extraction.extractor.extract_labelled_names", boom)

    ds = FakeProvider("deepseek", reply=_lab_reply)
    gm = FakeProvider("gemini", reply=_lab_reply)
    ocr_text = "Họ tên: Nguyễn Văn An\nGlucose: 6.8 mmol/L"

    with pytest.raises(RuntimeError, match="name detector exploded"):
        extract_document(_extraction_router(ds, gm), ocr_text, source_doc_type=DOC_TYPE_LAB_RESULT)
    assert ds.received == [] and gm.received == []

    # Through ExtractionPipeline: fails closed at extract stage without calling any provider
    deps: Deps = make_deps(providers=fake_providers(deepseek=ds, gemini=gm))
    doc_id = str(uuid.uuid4())
    raw_evt = _uploaded_event(document_id=doc_id, doc_type=DOC_TYPE_LAB_RESULT)
    _, job_id = ingest_document_uploaded(deps.client, deps.db, "ai", raw_evt, tracer=TRACER)
    assert job_id is not None

    pipeline = ExtractionPipeline(
        deps,
        fetcher=FakeDocumentFetcher({doc_id: (b"img", "image/png")}),
        ocr_engine=FakeOcrEngine(OcrResult(engine="fake-ocr", pages=1, text=ocr_text)),
    )
    failed = pipeline.process_job(job_id)
    assert failed["status"] in (JobStatus.QUEUED.value, JobStatus.FAILED.value)
    saved = get_job(deps.db, job_id)
    assert saved is not None and saved["attempts"] == 1
    assert ds.received == [] and gm.received == []


NAMES_LIKE_CLINICAL_WORDS = [
    "Đoàn Văn Hậu",
    "Nguyễn Chí Sơn",
    "Trần Thành Nhân",
    "Nguyễn Thị Nhàn",
    "Triệu Thị Mai",
    "Nguyễn Đức Chung",
    "Lê Văn Khải",
    "Trần Kim Tuyến",
    "Lê Văn Chuyên",
    "Nguyễn Bích Thuộc",
    "Trần Văn Khám",
    "Lê Văn Tuổi",
    "Nguyễn Trọng Chấn",
    "Lý Đoan Trang",
    "Nguyễn Tâm Tình",
    "Anh Thư",
    "Nguyễn Trung Tâm",
    "Lê Diệu Trí",
]


def _unaccented(text: str) -> str:
    decomposed = unicodedata.normalize("NFD", text.replace("Đ", "D").replace("đ", "d"))
    return "".join(c for c in decomposed if not unicodedata.combining(c))


@pytest.mark.parametrize("name", NAMES_LIKE_CLINICAL_WORDS)
def test_a_labelled_name_that_resembles_a_clinical_word_is_masked(name: str) -> None:
    for written in (name, name.upper(), _unaccented(name), _unaccented(name).upper()):
        for ocr_text in (
            f"Họ tên: {written}\nGlucose: 6.8 mmol/L",
            f"Bệnh nhân: {written}\nGlucose: 6.8 mmol/L",
            f"| Họ tên | {written} | Tuổi | 45 |\nGlucose: 6.8 mmol/L",
            f"HO TEN | NGAY SINH | GIOI TINH\n{written} | 1980 | Nam\nGlucose: 6.8 mmol/L",
        ):
            ds = FakeProvider("deepseek", reply=_lab_reply)
            extract_document(_extraction_router(ds), ocr_text, source_doc_type=DOC_TYPE_LAB_RESULT)
            captured = _sent(ds)
            assert written not in captured, ocr_text
            assert "[PERSON_1]" in captured and "Glucose: 6.8 mmol/L" in captured


@pytest.mark.parametrize(
    "value",
    [
        "Triệu chứng",
        "TRIỆU CHỨNG",
        "Chỉ số",
        "CHỈ SỐ",
        "Chi so",
        "Ngay sinh",
        "Kết quả xét nghiệm",
        "Khoa Điều Trị",
        "Trung tâm Y tế",
        "Tăng huyết áp",
        "Không sốt",
        "Dương tính",
        "Glucose máu",
        "Chest pain",
        "Aspirin 81 mg",
    ],
)
def test_a_clinical_term_after_a_label_is_not_a_name(value: str) -> None:
    for label in ("Bệnh nhân", "Họ tên"):
        assert extract_labelled_names(f"{label}: {value}") == ()
        assert extract_labelled_names(f"| {label} | {value} |") == ()


def test_lower_case_prose_after_a_role_label_is_not_a_name() -> None:
    assert extract_labelled_names("Bệnh nhân: tỉnh táo, tiếp xúc tốt") == ()
    assert extract_labelled_names("Người nhà: chăm sóc tại giường") == ()


@pytest.mark.parametrize(
    ("text", "expected"),
    [
        # Clinical text after a role label stays readable.
        ("Bệnh nhân: Viêm phổi cộng đồng", ()),
        ("Bệnh nhân: Dị ứng Penicillin", ()),
        ("Bệnh nhân: Tỉnh táo, tiếp xúc tốt", ()),
        ("Patient: Acute myocardial infarction", ()),
        # A name followed by prose.
        ("BS. Nguyễn Văn Hùng kê đơn Amlodipine 5mg mỗi sáng.", ("Nguyễn Văn Hùng",)),
        ("Bệnh nhân: Nguyễn Văn An nhập viện vì đau ngực trái.", ("Nguyễn Văn An",)),
        ("BS. Trần Thị Bình đã khám và chỉ định siêu âm tim.", ("Trần Thị Bình",)),
        ("Patient: John Smith presents with chest pain.", ("John Smith",)),
        ("Bệnh nhân: Nguyễn Văn An. Khám lại sau 7 ngày", ("Nguyễn Văn An",)),
        ("Bệnh nhân: Nguyễn văn an", ("Nguyễn văn an",)),
        ("Bệnh nhân: DOAN VAN HAU", ("DOAN VAN HAU",)),
        # Header rows of tables, with and without a separator row.
        ("| Họ và tên | Quê quán | Dân tộc |\n|---|---|---|\n| ĐOÀN VĂN HẬU | Hà Nội | Kinh |", ("ĐOÀN VĂN HẬU",)),
        (
            "| Patient Name | Medical Record | Ward |\n|---|---|---|\n| DOAN VAN HAU | MRN-123 | Cardiology |",
            ("DOAN VAN HAU",),
        ),
        # Two people on one line.
        ("Bệnh nhân: Nguyễn Văn An - BS. Trần Thị Bình", ("Nguyễn Văn An", "Trần Thị Bình")),
        ("Bệnh nhân: Nguyễn Văn An BS. Trần Thị Bình", ("Nguyễn Văn An", "Trần Thị Bình")),
        ("Ngày: 01/01/2026 | Bệnh nhân: Nguyễn Văn An | BS. Trần Thị Bình", ("Nguyễn Văn An", "Trần Thị Bình")),
        # A value on the next line that shares the line with another field, or is another field.
        ("Họ và tên:\nNguyễn Văn An   Tuổi: 45", ("Nguyễn Văn An",)),
        ("Họ và tên\nNguyễn Văn An Tuổi: 45", ("Nguyễn Văn An",)),
        ("Họ và tên:\nQuê quán: Hà Nội", ()),
        ("BS. Nguyễn Văn Hùng kê đơn Vitamin B12 mỗi ngày.", ("Nguyễn Văn Hùng",)),
        ("BS. Trần Thị Bình chỉ định chụp X-quang/CT ngực.", ("Trần Thị Bình",)),
        ("Bệnh nhân: Nguyễn Văn An điều trị COVID-19.", ("Nguyễn Văn An",)),
        ("Patient: John Smith has HbA1c=7.5%.", ("John Smith",)),
        ("Bệnh nhân: Nguyễn Văn An. Kết quả HbA1c tăng.", ("Nguyễn Văn An",)),
        ("Bệnh nhân: Nguyễn Văn An: Viêm phổi cộng đồng", ("Nguyễn Văn An",)),
        ("Bệnh nhân: Vitamin B12 mỗi ngày", ()),
        ("Bệnh nhân: Đang thở oxy", ()),
        ("Bệnh nhân: Trương lực cơ giảm", ()),
        ("Benh nhan: Dang dau nguc trai", ()),
        ("Benh nhan: Dang kho tho nhieu", ()),
        ("Benh nhan: Dang co giat toan than", ()),
        ("Benh nhan: Duong tieu nhiem khuan", ()),
        ("Họ tên: Nguyễn Văn Viêm", ("Nguyễn Văn Viêm",)),
        ("| Họ tên | Nguyễn Văn An |\n|---|---|\n| Suy tim | Độ 2 |", ("Nguyễn Văn An",)),
        ("| Họ tên | Nguyễn Văn An |\n|---|---|\n| Amlodipine Besylate | 5 mg |", ("Nguyễn Văn An",)),
        ("| Họ tên | Hồ Thị Lan |\n|---|---|\n| Hen phế quản | Độ 2 |", ("Hồ Thị Lan",)),
        ("| Họ tên | Ông Nguyễn Văn An |\n|---|---|\n| Nơi sinh | Hà Nội |", ("Nguyễn Văn An",)),
        ("| Patient Name | John Smith |\n|---|---|\n| Phone Number | 555-0100 |", ("John Smith",)),
        ("| Patient Name | John Smith | Age | 45 |\n| Insulin Glargine | 20 IU | Route | SC |", ("John Smith",)),
        ("| Patient Name | John Smith |\n| Insulin Glargine | 20 IU |", ("John Smith",)),
        ("| Patient Name | John Smith |\n|---|---|\n| Insulin Glargine | 20 IU |", ("John Smith", "Insulin Glargine")),
        ("| Patient Name | Birth Date | Sex |\n| John Smith | 1980-01-01 | M |", ("John Smith",)),
        ("| Patient Name | Next Visit | Sex |\n| John Smith | 1980-01-01 | M |", ("John Smith",)),
        ("| Họ và tên | Mã BHYT | Tuyến |\n| ĐOÀN VĂN HẬU | DN401 | Đúng tuyến |", ("ĐOÀN VĂN HẬU",)),
        ("| Ho va ten | Phan loai | Nhom mau |\n|---|---|---|\n| DOAN VAN HAU | Cap cuu | O |", ("DOAN VAN HAU",)),
        ("Bệnh nhân: Dinh dưỡng kém", ()),
        ("Bệnh nhân: Phan ung phan ve do 2", ()),
        ("Bệnh nhân: Ngo doc thuc pham cap", ()),
        ("Bệnh nhân: Dang tho oxy", ()),
        ("Bệnh nhân: Duong huyet tang cao", ()),
        ("| Họ và tên | Dị ứng | Nhóm máu |\n| ĐOÀN VĂN HẬU | Penicillin | O |", ("ĐOÀN VĂN HẬU",)),
        ("| Họ và tên | Dị ứng | Nhóm máu |\n|---|---|---|\n| ĐOÀN VĂN HẬU | Penicillin | O |", ("ĐOÀN VĂN HẬU",)),
        ("| Patient Name | Drug Allergy | Blood Type |\n| John Smith | Penicillin | O+ |", ("John Smith",)),
        ("Họ và tên\tDị ứng\tNhóm máu\nĐOÀN VĂN HẬU\tPenicillin\tO", ("ĐOÀN VĂN HẬU",)),
        ("| Họ và tên | Chức vụ | Phòng ban |\n| ĐOÀN VĂN HẬU | Giám đốc | Nội khoa |", ("ĐOÀN VĂN HẬU",)),
        ("| Họ và tên | Hồ sơ | Khoa |\n| ĐOÀN VĂN HẬU | HS-001 | Nội |", ("ĐOÀN VĂN HẬU",)),
        ("| Patient Name | John Smith |\n|---|---|\n| Drug Allergy | Penicillin |", ("John Smith",)),
        ("| Họ tên | Ông Nguyễn Văn An |\n|---|---|\n| Dị ứng | Penicillin |", ("Nguyễn Văn An",)),
        ("| Họ tên | Hồ Thị Lan |\n|---|---|\n| Viêm phổi | Cấp tính |", ("Hồ Thị Lan",)),
        # A dropped colon next to a label with a colon.
        ("Họ tên Nguyễn Văn An | Bác sĩ: Trần Thị Bình", ("Trần Thị Bình", "Nguyễn Văn An")),
        ("Bác sĩ: Trần Thị Bình | Họ tên Nguyễn Văn An", ("Trần Thị Bình", "Nguyễn Văn An")),
        ("Họ tên Nguyễn Văn An Bác sĩ: Trần Thị Bình", ("Trần Thị Bình", "Nguyễn Văn An")),
        # Tables of keys and values, and tables with a header row.
        ("| Họ tên | Nguyễn Văn An | Tuổi | 45 |\n| Dị ứng | Penicillin | Nhóm máu | O |", ("Nguyễn Văn An",)),
        ("| Patient Name | John Smith | Age | 45 |\n| Drug Allergy | Penicillin | Ward | ICU |", ("John Smith",)),
        ("Họ tên\tNguyễn Văn An\tTuổi\t45\nDị ứng\tPenicillin\tKhoa\tNội", ("Nguyễn Văn An",)),
        ("| Patient | Medical Record | Ward |\n| DOAN VAN HAU | MRN-123 | Cardiology |", ("DOAN VAN HAU",)),
        ("| Họ và tên | Quê quán |\n| ĐOÀN VĂN HẬU | Hà Nội |", ("ĐOÀN VĂN HẬU",)),
        ("| Họ và tên | Quê quán | Dân tộc |\n| ĐOÀN VĂN HẬU | Hà Nội | Kinh |", ("ĐOÀN VĂN HẬU",)),
        ("| Họ tên | Nguyễn Văn An |\n|---|---|\n| Tuổi | 45 |", ("Nguyễn Văn An",)),
        ("| Họ tên | Nguyễn Văn An |\n|---|---|\n| Dị ứng | Penicillin |", ("Nguyễn Văn An",)),
        (
            "| Patient Name | John Smith | Sex | Male |\n| Insulin Glargine | 20 IU | Route | SC |",
            ("John Smith",),
        ),
        (
            "| Họ tên | Lâm Văn Minh | Giới tính | Nam |\n| Amlodipine Besylate | 5 mg | Đường dùng | Uống |",
            ("Lâm Văn Minh",),
        ),
        ("Patient Name\tJohn Smith\tSex\tMale\nInsulin Glargine\t20 IU\tRoute\tSC", ("John Smith",)),
        ("| Patient Name | Next Visit | HbA1c |\n|---|---|---|\n| John Smith | 2026-01-01 | 7.2% |", ("John Smith",)),
        ("| Patient Name | Clinical Note | SpO2 |\n|---|---|---|\n| John Smith | Stable | 98% |", ("John Smith",)),
        ("| Ho va ten | Duong dung | Lieu dung |\n|---|---|---|\n| NGUYEN VAN AN | Uong | 5 mg |", ("NGUYEN VAN AN",)),
        (
            "| Họ và tên | Phạm vi tham chiếu | Kết quả |\n|---|---|---|\n| Nguyễn Văn An | 3.9-6.1 | 6.8 |",
            ("Nguyễn Văn An",),
        ),
        ("| Ho ten | Next Visit |\n| Dang Nam Khanh | 2026-01-01 |", ("Dang Nam Khanh",)),
        ("| Ho ten | Dang Nam Khanh |\n|---|---|\n| Amlodipine Besylate | 5 mg |", ("Dang Nam Khanh",)),
        # Both cells look like names: both are masked.
        ("| Họ tên | Nguyễn Văn An |\n| Trần Thị Bình | 45 |", ("Nguyễn Văn An", "Trần Thị Bình")),
        ("| Họ tên | Nội dung |\n|---|---|\n| Lâm Văn Minh | Theo dõi |", ("Lâm Văn Minh",)),
        ("| Patient Name | Next Visit | Dose | CA125 |\n| John Smith | x | y | z |", ("Next Visit", "John Smith")),
        (
            "| Họ tên | Lâm Văn Minh | Mã BN | BN123 |\n| Amlodipine Besylate | 5 mg | Đường dùng | Uống |",
            ("Lâm Văn Minh",),
        ),
        ("Ho ten: Pham Vi", ("Pham Vi",)),
        (
            "| Họ tên | Lâm Văn Minh | Hình thức | Nội trú |\n| Amlodipine Besylate | 5 mg | Đường dùng | Uống |",
            ("Lâm Văn Minh",),
        ),
        # A name may contain the first words of a heading.
        ("Họ tên: Phạm Vi Anh", ("Phạm Vi Anh",)),
    ],
)
def test_names_and_clinical_text_on_the_same_line(text: str, expected: tuple[str, ...]) -> None:
    assert extract_labelled_names(text) == expected


@pytest.mark.parametrize(
    ("text", "names"),
    [
        (
            "| Họ tên | Lâm Văn Minh | Chẩn đoán | Viêm phổi |\n| Amlodipine Besylate | 5 mg | Đường dùng | Uống |",
            ("Lâm Văn Minh",),
        ),
        (
            "| Họ tên | Tuổi |\n|---|---|\n| Nguyễn Văn An | 45 |\n| Trần Thị Bình | 48 |\n| John Smith | 50 |",
            ("Nguyễn Văn An", "Trần Thị Bình", "John Smith"),
        ),
        ("| Họ tên | Tuổi |\n| Nguyễn Văn An | 45 |\n| Trần Thị Bình | 48 |", ("Nguyễn Văn An", "Trần Thị Bình")),
        ("| Họ tên | Nguyễn Văn An |\n|---|---|\n| Tuổi | 45 |\n| Amlodipine Besylate | 5 mg |", ("Nguyễn Văn An",)),
        ("Bệnh nhân: nguyễn văn an", ("nguyễn văn an",)),
        ("BS. nguyễn văn an", ("nguyễn văn an",)),
        ("Họ tên: Nguyễn  Văn An", ("Nguyễn  Văn An",)),
        ("Họ tên: Nguyễn Văn  An", ("Nguyễn Văn  An",)),
        ("Họ tên: Nguyễn Văn An  Nam", ("Nguyễn Văn An",)),
        ("Họ tên: Lê Hà\nBS. Lê Hạ", ("Lê Hà", "Lê Hạ")),
        (
            "| Họ tên | John Smith | Chẩn đoán | Viêm phổi |\n| Amlodipine Besylate | 5 mg | Đường dùng | Uống |",
            ("John Smith",),
        ),
        ("| Họ tên | Tuổi |\n|---|---|\n| | 45 |\n| Trần Thị Bình | 48 |", ("Trần Thị Bình",)),
        ("Họ tên: Lâm  Văn Minh", ("Lâm  Văn Minh",)),
        ("Họ tên: Nguyễn\tVăn An", ("Nguyễn\tVăn An",)),
        ("BS. cao thị mai", ("cao thị mai",)),
        ("Bệnh nhân: mai hoàng anh", ("mai hoàng anh",)),
        ("Họ tên: Nguyễn Văn An Giới tính Nam", ("Nguyễn Văn An",)),
        ("Bệnh nhân: NGUYEN VAN AN NGAY SINH 01/02/1980", ("NGUYEN VAN AN",)),
        ("Họ tên: Nguyễn Đăng Khoa", ("Nguyễn Đăng Khoa",)),
        ("Họ tên: Nguyễn Khoa Điềm", ("Nguyễn Khoa Điềm",)),
        ("Họ tên: Nguyễn Văn An Khoa Tim mạch", ("Nguyễn Văn An",)),
        ("HO TEN: NGUYEN VAN AN TUOI 45", ("NGUYEN VAN AN",)),
        ("Họ tên: Lê Văn Tuổi", ("Lê Văn Tuổi",)),
        ("Họ tên: Nguyen Nam Sinh", ("Nguyen Nam Sinh",)),
        (
            "| Họ tên | John Smith | Khoa | Tim mạch |\n| Amlodipine Besylate | 5 mg | Đường dùng | Uống |",
            ("John Smith",),
        ),
        (
            "| Họ tên | John Smith | CHẨN ĐOÁN | Viêm phổi |\n|---|---|---|---|\n| Insulin Glargine | 5 mg | a | b |",
            ("John Smith",),
        ),
        ("| Họ tên | Mã BN |\n|---|---|\n| - | BN001 |\n| Trần Thị Bình | BN002 |", ("Trần Thị Bình",)),
        ("| Họ tên | Mã BN | Chẩn đoán | Khoa |\n| John Smith | BN001 | Viêm phổi | Nội |", ("John Smith",)),
        ("Họ tên: Trần  Thị Bình Tuổi: 38", ("Trần  Thị Bình",)),
        ("Họ tên: Nguyễn  Văn An Giới tính Nam", ("Nguyễn  Văn An",)),
        ("Bệnh nhân: Lê  Văn Dũng | Giới tính: Nam", ("Lê  Văn Dũng",)),
        ("Họ tên: Nguyễn  Văn An - Tuổi: 45", ("Nguyễn  Văn An",)),
        ("Họ tên: Nguyễn  Văn  An", ("Nguyễn  Văn  An",)),
        ("BS. Cao thị mai", ("Cao thị mai",)),
        ("Bệnh nhân: Lâm văn minh", ("Lâm văn minh",)),
        ("Bệnh nhân: hồ ngọc hà", ("hồ ngọc hà",)),
        ("Bệnh nhân: mai hoang anh", ("mai hoang anh",)),
    ],
)
def test_common_layouts_of_a_labelled_name_are_found(text: str, names: tuple[str, ...]) -> None:
    assert extract_labelled_names(text) == names


@pytest.mark.parametrize(
    "state",
    [
        "HÔN MÊ",
        "CO GIẬT",
        "Tỉnh Táo",
        "mai ra viện",
        "đinh nội tủy",
        "ho khan",
        "MẤT Ý THỨC",
        "HON ME",
        "HON ME SAU",
        "CO GIAT TOAN THAN",
        "VIEM PHOI",
        "TANG HUYET AP",
        "TINH TAO",
        "SỐC PHẢN VỆ",
    ],
)
def test_the_state_of_a_patient_is_not_a_name(state: str) -> None:
    assert extract_labelled_names(f"Bệnh nhân: {state}") == ()


def test_a_long_run_of_blanks_after_a_label_is_read_in_linear_time() -> None:
    start = time.perf_counter()
    extract_labelled_names("Họ tên:\nNguyễn" + "\u00a0" * 200_000 + "Văn An")
    extract_labelled_names("Họ tên: Nguyễn" + " " * 200_000 + "Văn An")
    assert time.perf_counter() - start < 2


@pytest.mark.parametrize(
    "text",
    [
        "| Họ tên | Khoa yêu cầu | CD34 | CD117 |\n| Lâm Văn Minh | Nội | Dương tính | Âm tính |",
        "| Ho ten | Pham vi |\n|---|---|\n| Lâm Văn Minh | 5-10 |",
        "| Ho ten | Pham vi | Ket qua |\n|---|---|---|\n| Lâm Văn Minh | 5-10 | 7 |",
    ],
)
def test_the_name_beneath_a_header_is_masked_whatever_the_next_heading_is(text: str) -> None:
    assert "Lâm Văn Minh" in extract_labelled_names(text)


@pytest.mark.parametrize(
    "name",
    ["Hoang van dung", "Le thi hoa", "Dang thu trang", "Phan thị mai", "Dương văn nam", "Trương minh quân"]
    + ["Dang nam khanh", "Dang nam anh", "Dang ho minh"],
)
def test_a_name_with_only_its_first_letter_in_upper_case_is_masked(name: str) -> None:
    assert extract_labelled_names(f"Bệnh nhân: {name}") == (name,)


@pytest.mark.parametrize(
    "text",
    ["Duong dung tinh mach", "Duong mau tang cao", "Dang nhap vien cap cuu", "Dang bi sot cao", "Dang ho ra mau"]
    + ["Dang ho tung con", "Dang kho chiu", "Dang chay dich"],
)
def test_clinical_text_without_accents_after_a_role_label_is_kept(text: str) -> None:
    assert extract_labelled_names(f"Benh nhan: {text}") == ()


@pytest.mark.parametrize(
    "text",
    [
        "| Patient Name | John Smith " * 2000 + "|\n" + "| Insulin Glargine | 20 IU " * 2000 + "|",
        "BS. " * 4000 + "x",
        "Họ và tên " * 2000 + "x",
        "| Họ tên " * 800 + "|\n" + "|---|\n" * 8000,
        "Bệnh nhân: " + "Á " * 80000,
        "| Họ tên " * 4000 + "|\n" + "| x " * 4000 + "|",
    ],
)
def test_repeated_labels_take_linear_time(text: str) -> None:
    start = time.monotonic()
    extract_labelled_names(text)
    assert time.monotonic() - start < 5  # 0.3 s on a developer machine; the CI runner also measures coverage


_LAYOUTS = (
    "Họ tên: {n}\nTuổi: 45",
    "Họ và tên: {n} Tuổi: 45 Giới tính: Nam",
    "Họ tên: {n} Giới tính Nam",
    "Họ tên: {n} Khoa Nội",
    "Bệnh nhân: {n}, 45 tuổi",
    "Bác sĩ kê đơn: {n}",
    "BS. {n}",
    "Họ tên:\n{n}\nTuổi: 45",
    "| Họ tên | {n} |\n| Tuổi | 45 |\n| Chẩn đoán | Viêm phổi |",
    "| Họ tên | {n} | Tuổi | 45 |\n| Địa chỉ | Hà Nội | Khoa | Nội |",
    "| STT | Họ tên | Mã BN | Khoa |\n|---|---|---|---|\n| 1 | {n} | BN001 | Nội |",
    "Mã BN\tHọ tên\tGiới tính\nBN001\t{n}\tNam",
    "Họ tên: {n} / Nam / 45 tuổi",
    "Họ tên: {n} BHYT DN4791234567890",
    "Họ tên: {n} Phòng 204",
    "Họ tên: {n} Phòng 204A",
    "Họ tên: {n} Sinh ngày: 12/03/1980",
    "HO TEN: {n} Sinh nam 1980",
    "HO TEN: {n} Ngay thang nam sinh 12/03/1980",
    "HO TEN: {n} MA NGUOI BENH 123",
    "HO TEN: {n} NGAY VAO VIEN 12/03/2026",
    "Họ và tên (In hoa): {n}",
    "Họ tên: {n} Đối tượng: BHYT",
    "Họ tên: {n} Số vào viện: 2600123",
    "Bác sĩ làm bệnh án: {n}",
    "Họ tên: {n} Ngày tháng năm sinh: 12/03/1980",
    "Họ tên: {n} sinh năm 1980",
    "Họ tên: {n} 45 tuổi",
    "Họ tên: {n} Nữ 45 tuổi",
    "Họ tên: {n} CCCD 001080012345",
    "HO TEN: {n} SDT 0912345678",
    "HO TEN: {n} MA BENH NHAN BN001",
    "Họ tên: {n} Số điện thoại: 0912345678",
    "Bác sĩ kết luận: {n}",
    "Bác sĩ siêu âm: {n}",
    "Điều dưỡng: {n}",
    "Kỹ thuật viên: {n}",
    "Trưởng khoa: {n}",
    "Người lập phiếu: {n}",
    "BÁC SĨ ĐIỀU TRỊ\n(Ký, ghi rõ họ tên)\n\n{n}",
)


@pytest.mark.parametrize("layout", _LAYOUTS)
@pytest.mark.parametrize("write", [str, str.upper, str.lower, str.capitalize])
def test_common_names_are_found_in_common_layouts(layout: str, write: Callable[[str], str]) -> None:
    surnames = ("Nguyễn", "Trần", "Lê", "Phạm", "Hồ", "Dương", "Lâm", "Cao", "Hà", "Mai", "Đinh", "Tạ")
    rests = ("Văn An", "Thị Bình", "Minh Hiếu", "Ngọc Khoa", "Hữu Tính", "Xuân Sinh")
    names = [write(f"{surname} {rest}") for surname in surnames for rest in rests]
    assert [n for n in names if extract_labelled_names(layout.format(n=n)) != (n,)] == []


@pytest.mark.parametrize(
    "state",
    ["Rối loạn tiền đình", "Thiếu máu cơ tim", "Gãy xương đùi", "Sốt cao liên tục", "Nữ mang thai", "Suy tim độ III"],
)
def test_conditions_after_a_role_label_stay_readable(state: str) -> None:
    decomposed = unicodedata.normalize("NFD", state.replace("đ", "d").replace("Đ", "D"))
    plain = "".join(c for c in decomposed if not unicodedata.combining(c))
    for text in (state, state.upper(), plain, plain.upper()):
        assert extract_labelled_names(f"Bệnh nhân: {text}") == ()


@pytest.mark.parametrize("write", [str, str.upper, str.lower, str.capitalize])
@pytest.mark.parametrize("prose", ["BS. {n} chỉ định xét nghiệm máu.", "Bệnh nhân: {n} nhập viện vì đau ngực."])
def test_a_name_before_prose_is_found(prose: str, write: Callable[[str], str]) -> None:
    for name in ("Nguyễn Văn An", "Trần Minh Khoa", "Lê Thị Thu Hà"):
        text = write(prose.format(n=name)) if write is not str.capitalize else prose.format(n=name.capitalize())
        text = text.replace("BỆNH NHÂN", "Bệnh nhân")
        found = extract_labelled_names(text)
        assert found and found[0].casefold().startswith(name.casefold()), text


@pytest.mark.parametrize(
    "state",
    [
        "TỨC NGỰC TRÁI",
        "RUNG NHĨ MẠN TÍNH",
        "TUC NGUC TRAI",
        "XO GAN MAT BU",
        "NHIN MO",
        "ACUTE APPENDICITIS",
        "Chronic Kidney Disease",
    ],
)
def test_capitals_alone_do_not_make_a_name(state: str) -> None:
    assert extract_labelled_names(f"Bệnh nhân: {state}") == ()


@pytest.mark.parametrize("name", ["JOHN SMITH", "JOHN PAUL SMITH", "DO VAN AN", "DO HANH", "ANH THƯ"])
def test_names_in_capitals_are_found(name: str) -> None:
    assert extract_labelled_names(f"Bệnh nhân: {name}") == (name,)


@pytest.mark.parametrize(
    ("text", "name"),
    [
        ("Họ tên: Nguyễn Văn Phong 45 tuổi", "Nguyễn Văn Phong"),
        ("Họ tên: Nguyễn Văn Nam 45 tuổi", "Nguyễn Văn Nam"),
        ("Họ tên: Nguyễn Thị Nữ 45 tuổi", "Nguyễn Thị Nữ"),
        ("Họ tên: Nguyễn Văn Khoa Nam 45 tuổi", "Nguyễn Văn Khoa"),
        ("Bệnh nhân: HA DUONG", "HA DUONG"),
        ("Bệnh nhân: JOHN STONE", "JOHN STONE"),
        ("Họ tên: Nguyễn Văn An Nam 45 tuổi", "Nguyễn Văn An"),
        ("BS. Nguyễn Văn Khoa khám lại.", "Nguyễn Văn Khoa"),
        ("BS. Nguyễn Văn Khoa đã khám.", "Nguyễn Văn Khoa"),
        ("Bệnh nhân: Nguyễn Văn Được nhập viện", "Nguyễn Văn Được"),
        ("BỆNH NHÂN: Nguyễn Văn An NHẬP VIỆN VÌ ĐAU NGỰC.", "Nguyễn Văn An"),
        ("BỆNH NHÂN: NGUYỄN VĂN AN NHẬP VIỆN VÌ ĐAU NGỰC.", "NGUYỄN VĂN AN"),
        ("BỆNH NHÂN: Nguyễn Văn An VIÊM PHỔI", "Nguyễn Văn An"),
        ("BỆNH NHÂN: Lý Bảo Khoa NHẬP VIỆN VÌ ĐAU NGỰC.", "Lý Bảo Khoa"),
    ],
)
def test_a_name_ends_before_the_next_words(text: str, name: str) -> None:
    assert extract_labelled_names(text) == (name,)


@pytest.mark.parametrize(
    "state",
    [
        "TON THUONG GAN CAP",
        "TĂNG MEN GAN",
        "PULMONARY EDEMA",
        "LIVER CIRRHOSIS",
        "Kidney Stone",
        "OTITIS MEDIA",
        "HO CÓ ĐỜM",
        "THAI NGOÀI TỬ CUNG",
        "HA DUONG HUYET",
        "DONG KINH TOAN THE",
    ],
)
def test_clinical_states_in_capitals_are_no_names(state: str) -> None:
    assert extract_labelled_names(f"Bệnh nhân: {state}") == ()


def test_a_placeholder_escaped_in_json_is_not_given_out_as_a_token() -> None:
    redactor = Redactor({"PERSON": ["Nguyễn Văn An"]})
    redactor.reserve(r'{"q": "\u005bPERSON_1\u005d"}')
    assert redactor.redact("Nguyễn Văn An").text == "[PERSON_2]"


def test_both_readings_of_a_final_nam_before_an_age_are_masked() -> None:
    assert extract_labelled_names("Họ tên: Lê Hà Nam 45 tuổi") == ("Lê Hà Nam", "Lê Hà")


@pytest.mark.parametrize("name", ["Võ Long", "Vo Ha", "VÕ VĂN AN"])
def test_the_surname_vo_is_not_read_as_a_label(name: str) -> None:
    assert extract_labelled_names(f"Họ tên {name}") == (name,)
