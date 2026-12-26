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
        "TĂNG ÁP LỰC NỘI SỌ",
        "Khoa Tâm Lý Lâm Sàng",
        "Uống Kim Tiền Thảo",
        "Uống Cao Ích Mẫu",
        "tại Hồ Tây",
        "tại Hà Đông",
        "Đến Lâm Đồng",
        "đi qua Trần Hưng Đạo",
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
        "Đi qua Lê Lợi rồi rẽ trái.",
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
