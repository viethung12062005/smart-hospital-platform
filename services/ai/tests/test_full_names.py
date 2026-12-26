"""Unlabelled full names are masked in assistant questions and passages (AIP-14). Names are synthetic."""

import unicodedata
from typing import Literal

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
        ("Hồ Chí Dũng", "Hồ Chí Dũng"),
        ("Bác sĩ Phạm Hoàng Long khám chiều nay.", "Phạm Hoàng Long"),
        ("Bệnh nhân Vũ Thị Hạnh cần tái khám.", "Vũ Thị Hạnh"),
        ("Liên hệ với Đặng Quốc Bảo để lấy hồ sơ.", "Đặng Quốc Bảo"),
        ("Chuyển ca cho bác sĩ Bùi Minh Tuấn.", "Bùi Minh Tuấn"),
        ("Kết quả của Ngô Thanh Hà đã có.", "Ngô Thanh Hà"),
        ("Gặp Đinh Văn Nam tại tầng 2.", "Đinh Văn Nam"),
        ("Hồ sơ của Trịnh Thị Lan bị thiếu.", "Trịnh Thị Lan"),
        ("Bác sĩ Đoàn Hữu Nghĩa trực đêm.", "Đoàn Hữu Nghĩa"),
        ("Người nhà Phan Thị Mai đã ký cam kết.", "Phan Thị Mai"),
        ("Đã tư vấn cho Trương Văn Khoa sáng nay.", "Trương Văn Khoa"),
        ("Nhờ Phùng Thị Yến gửi bảng kê.", "Phùng Thị Yến"),
        ("Của Hoàng Minh Đức ở bàn số 3.", "Hoàng Minh Đức"),
        ("Khám cho Đỗ Gia Huy lúc 9 giờ.", "Đỗ Gia Huy"),
        ("Gửi giấy hẹn cho Huỳnh Thị Thảo.", "Huỳnh Thị Thảo"),
        ("Phân công Võ Văn Tài theo dõi.", "Võ Văn Tài"),
        ("Trường hợp Dương Minh Châu đã ổn định.", "Dương Minh Châu"),
        ("Mời bác sĩ Hồ Quang Vinh hội chẩn.", "Hồ Quang Vinh"),
        ("Bệnh nhân Lý Thị Ngọc nhập viện.", "Lý Thị Ngọc"),
        ("Chờ anh Cao Thành Đạt xác nhận.", "Cao Thành Đạt"),
        ("Tài khoản cua Nguyen Minh Tri da kich hoat.", "Nguyen Minh Tri"),
        # Regression cases from review (H1-H3, L1, L3) and all 39 reviewer probes
        ("Nguyễn Văn Lực tái khám hôm nay", "Nguyễn Văn Lực"),
        ("Bác sĩ Trần Lực trực đêm", "Trần Lực"),
        ("Lịch hẹn của Nguyễn Thị Em", "Nguyễn Thị Em"),
        ("Hồ sơ của Lê Văn Đến ở đâu", "Lê Văn Đến"),
        ("Hôm qua Lý Thị Ngọc nhập viện", "Lý Thị Ngọc"),
        ("hôm qua Hồ Quang Vinh có đến khám không", "Hồ Quang Vinh"),
        ("Trưởng khoa Nội Lý Thị Ngọc ký giấy", "Lý Thị Ngọc"),
        ("Trưởng khoa Dương Minh Châu đã duyệt", "Dương Minh Châu"),
        ("Bác sĩ khoa nhi Mai Thị Hoa", "Mai Thị Hoa"),
        ("Chuyển hồ sơ đến Cao Thành Đạt", "Cao Thành Đạt"),
        ("Gửi thuốc đến Hà Thị Thu", "Hà Thị Thu"),
        ("Triệu chứng ở Mai Thị Hoa nặng hơn", "Mai Thị Hoa"),
        ("Hỏi thông tin qua Tô Văn Bình", "Tô Văn Bình"),
        ("BỆNH NHÂN MAI THỊ HOA", "MAI THỊ HOA"),
        ("LÝ THỊ NGỌC", "LÝ THỊ NGỌC"),
        ("HỒ QUANG VINH", "HỒ QUANG VINH"),
        ("DƯƠNG MINH CHÂU 45 TUỔI", "DƯƠNG MINH CHÂU"),
        ("NGUYỄN VĂN AN", "NGUYỄN VĂN AN"),
        ("LE THI HOA", "LE THI HOA"),
        ("Tái khám: Tạ Quang Bửu, 60 tuổi", "Tạ Quang Bửu"),
        ("Bệnh nhân Tôn Nữ Thị Ninh", "Tôn Nữ Thị Ninh"),
        ("Xem kết quả của Lê Hoàng Bảo Trân", "Lê Hoàng Bảo Trân"),
        ("Nguyễn Thị Minh Khai bị sốt", "Nguyễn Thị Minh Khai"),
        pytest.param(
            "Hỏi về Nguyễn T. Hoa",
            "Nguyễn T. Hoa",
            marks=pytest.mark.xfail(reason="known limit: abbreviated middle initial", strict=True),
        ),
        pytest.param(
            "nguyễn văn an có lịch chưa",
            "nguyễn văn an",
            marks=pytest.mark.xfail(reason="known limit: lowercase accented name without label", strict=True),
        ),
        ("Bệnh nhân Đỗ Mười", "Đỗ Mười"),
        ("Ket qua duong tinh Nguyen Van Mau", "Nguyen Van Mau"),
        ("benh nhan Le Thi Hoa nhap vien", "Le Thi Hoa"),
        ("chi Vo Thi Sau can thuoc", "Vo Thi Sau"),
        ("hom qua Ly Thi Ngoc nhap vien", "Ly Thi Ngoc"),
        ("Bệnh nhân Đàm Vĩnh Hưng", "Đàm Vĩnh Hưng"),
        ("Bà Thạch Thị Sô Phia", "Thạch Thị Sô Phia"),
        ("Con của Kiều Oanh sốt cao", "Kiều Oanh"),
        ("Trần Văn Khám đến lấy thuốc", "Trần Văn Khám"),
        ("Bác sĩ Phạm Thị Bích Ngọc", "Phạm Thị Bích Ngọc"),
        ("Điều dưỡng Quách Tuấn Du", "Quách Tuấn Du"),
        # Regressions from maskprobe3 review (H-B, H-C, stop words, "ly lam")
        ("TÓM TẮT HỒ SƠ MAI ANH", "MAI ANH"),
        ("Điều dưỡng khoa Hà Thị Thu báo cáo", "Hà Thị Thu"),
        ("Gửi thuốc Mai Thị Hoa trước", "Mai Thị Hoa"),
        ("Bác sĩ chuyên khoa Cao Thành Đạt khám", "Cao Thành Đạt"),
        ("Hôm qua Mai Anh nhập viện", "Mai Anh"),
        ("Chuyển hồ sơ đến Kiều Oanh trước 5 giờ", "Kiều Oanh"),
        ("BN tỉnh Nguyễn Văn An tiếp xúc tốt", "Nguyễn Văn An"),
        ("Bác sĩ đi qua Trần Thị Bình để hỏi", "Trần Thị Bình"),
        ("Trần Áp tái khám", "Trần Áp"),
        ("Lê Thị Về tái khám", "Lê Thị Về"),
        ("Nguyễn Thị Mình tái khám", "Nguyễn Thị Mình"),
        ("Gặp Trần Văn Bạn", "Trần Văn Bạn"),
        ("Lý Lâm Anh tái khám", "Lý Lâm Anh"),
    ],
)
@pytest.mark.parametrize("form", ["NFC", "NFD"])
def test_a_full_name_without_a_label_is_masked(text: str, name: str, form: Literal["NFC", "NFD"]) -> None:
    written = unicodedata.normalize(form, text)
    pii = _known_pii(None, [written])
    assert pii is not None and name in pii["PERSON"]
    assert unicodedata.normalize(form, name) not in str(Redactor(pii).redact(written))


@pytest.mark.parametrize(
    ("text", "name", "kept"),
    [
        ("HỒ QUANG VINH TÁI KHÁM", "HỒ QUANG VINH", "TÁI KHÁM"),
        ("BỆNH NHÂN CAO THÀNH ĐẠT TÁI KHÁM", "CAO THÀNH ĐẠT", "TÁI KHÁM"),
        # "HỘI" cannot be told from a name syllable and is masked; the known word after it stays
        ("BÁC SĨ HỒ QUANG VINH HỘI CHẨN", "HỒ QUANG VINH", "CHẨN"),
        ("BỆNH NHÂN LÂM GIA BẢO SỐT CAO", "LÂM GIA BẢO", "SỐT CAO"),
        ("BỆNH NHÂN TĂNG THANH HÀ NHẬP VIỆN", "TĂNG THANH HÀ", "NHẬP VIỆN"),
    ],
)
@pytest.mark.parametrize("form", ["NFC", "NFD"])
def test_all_caps_line_masks_name_and_keeps_clinical_words(
    text: str, name: str, kept: str, form: Literal["NFC", "NFD"]
) -> None:
    """On an all-caps line every syllable of the name is masked and known clinical words stay readable."""
    written = unicodedata.normalize(form, text)
    pii = _known_pii(None, [written])
    assert pii is not None
    redacted = unicodedata.normalize("NFC", str(Redactor(pii).redact(written)))
    for syllable in name.split():
        assert syllable not in redacted
    assert kept in redacted


@pytest.mark.parametrize(
    ("text", "name"),
    [
        ("Nguyễn\u200b Văn An tái khám", "Nguyễn Văn An"),
        ("Ngu\u200byễn Văn An tái khám", "Nguyễn Văn An"),
        ("VU THI HANH TAI KHAM", "VU THI HANH"),
    ],
)
@pytest.mark.parametrize("form", ["NFC", "NFD"])
def test_extract_full_names_handles_zero_width_and_unaccented_caps(
    text: str, name: str, form: Literal["NFC", "NFD"]
) -> None:
    extracted = extract_full_names(unicodedata.normalize(form, text))
    assert any(name in item for item in extracted)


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
        "TĂNG ÁP LỰC NỘI SỌ",
        "Khoa Tâm Lý Lâm Sàng",
        "Uống Kim Tiền Thảo",
        "Uống Cao Ích Mẫu",
        "tại Hồ Tây",
        "tại Hà Đông",
        "Đến Lâm Đồng",
        "Ngày Mai Tôi Đi Khám",
        "Khoa Ngoại Thần Kinh hoạt động 24/7.",
        "Chuyển về khoa Lâm Sàng Nhi để theo dõi.",
        "Chuyên khoa Tâm Thần Học mở thứ hai.",
        "Khoa Tai Mũi Họng tầng ba.",
        "Chuyên khoa Cao Huyết Áp khám sáng.",
        "Uống Bạch Truật theo đơn bác sĩ.",
        "Thuốc Kim Ngân Hoa có bán tại quầy.",
        "Thuốc Liên Kiều dùng sau bữa ăn.",
        "Uống Đan Sâm kết hợp nước ấm.",
        "Phòng khám ở Hải Phòng.",
        "Bệnh nhân đến Cần Thơ tái khám.",
        "Địa chỉ tại Đà Nẵng.",
        "Nhà thuốc ở quận Hai Bà Trưng.",
        "HƯỚNG DẪN THEO DÕI HUYẾT ÁP",
        "TĂNG NHỊP TIM KỊCH PHÁT",
        "ĐIỀU TRỊ NGOẠI TRÚ HIỆU QUẢ",
        "Chào Anh Tôi Về Trước.",
        "PHÁC ĐỒ CHẨN ĐOÁN VÀ ĐIỀU TRỊ",
    ],
)
def test_places_drugs_departments_and_headings_are_not_names(text: str) -> None:
    assert extract_full_names(text) == ()
