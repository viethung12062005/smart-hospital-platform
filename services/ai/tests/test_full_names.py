"""Unlabelled full names are masked in assistant questions and passages (AIP-14). Names are synthetic."""

import unicodedata

import pytest

from shp_ai.assistant.service import _known_pii
from shp_ai.extraction.fullnames import extract_full_names
from shp_platform.pii import Redactor


@pytest.mark.parametrize(
    ("text", "name"),
    [
        ("Hướng dẫn cho trường hợp giả lập Nguyễn Văn Mẫu (test), SĐT 0900012345", "Nguyễn Văn Mẫu"),
        ("Ví dụ trong tài liệu: Trần Thị Thử (test), SĐT 0900012346", "Trần Thị Thử"),
        ("Gặp LÊ THỊ MẪU tại quầy", "LÊ THỊ MẪU"),
        ("lich tai kham cua Nguyen Van Mau la khi nao", "Nguyen Van Mau"),
        ("Đã gọi cho Mai Anh hôm qua", "Mai Anh"),
        ("Phạm Thử cần được nhắc lịch", "Phạm Thử"),
        ("gui lich hen cho Nguyen Van Mau", "Nguyen Van Mau"),
        ("Xem cho Trần Thị Thử", "Trần Thị Thử"),
    ],
)
@pytest.mark.parametrize("form", ["NFC", "NFD"])
def test_a_full_name_without_a_label_is_masked(text: str, name: str, form: str) -> None:
    written = unicodedata.normalize(form, text)
    pii = _known_pii(None, [written])
    assert pii is not None and name in pii["PERSON"]
    assert unicodedata.normalize(form, name) not in str(Redactor(pii).redact(written))


@pytest.mark.parametrize(
    "text",
    [
        "Bệnh viện Phạm Ngọc Thạch và BV Lê Văn Thịnh nhận chuyển tuyến",
        "Nhà số 12 đường Nguyễn Văn Cừ, phường Trần Hưng Đạo, quận Lê Chân",
        "Phòng khám nằm tại số 5 Trần Phú",
        "Bệnh viện Bạch Mai và Bệnh viện Từ Dũ",
        "Khoa Nội Tổng Hợp, Khoa Cấp Cứu, Khoa Ngoại Trú",
        "Paracetamol, Amoxicillin và Metformin dùng sau ăn",
        "HỒ SƠ BỆNH ÁN. LÝ DO VÀO VIỆN. TRIỆU CHỨNG LÂM SÀNG.",
        "Hồ Sơ Bệnh Án. Lâm Sàng. Dương Tính. Cao Huyết Áp.",
        "Triệu chứng kéo dài. Tiêu chảy cấp. Từ Thứ Hai đến Thứ Sáu.",
        "Thành phố Hồ Chí Minh, tỉnh Thái Nguyên, Hà Nội",
        "Ho ra máu. Do not use. Le patient.",
    ],
)
def test_places_drugs_departments_and_headings_are_not_names(text: str) -> None:
    assert extract_full_names(text) == ()
