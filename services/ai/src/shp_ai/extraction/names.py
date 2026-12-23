"""Extract labelled person names from OCR text before calling an LLM provider (AIP-14).

The extraction worker holds only service tokens and must not gain a new clinical read permission, so names are found
locally from form/table labels in the OCR text and handed to `shp_platform.pii.Redactor` (via `Router.complete(...,
known_pii=...)`) to mask the labelled value and every further occurrence of the same full name.

Known limits, sent unmasked: a name without a label in the OCR text; a part of a name ("chị Hoà", or a single word
after a label); a relative or other person mentioned only in free text; a value in lower case after a role label that
does not open with a common surname, which cannot be told from prose.
"""

import re
import unicodedata
from bisect import bisect_left

# Pure name-field labels never open clinical prose, so even a space-separated value (OCR dropped ':') is safe.
_PURE_NAME_LABEL_SRC = (
    r"(?:"
    r"ho(?:\s+va)?\s+ten(?:\s+(?:benh\s+nhan|nguoi\s+benh|bn|bo|me|cha|chong|nguoi\s+nha))?"
    r"(?:\s*\((?:viet\s+)?(?:chu\s+)?in\s+hoa\))?"
    r"|ten\s+(?:benh\s+nhan|nguoi\s+benh|bn)"
    r"|patient(?:'s)?\s+name"
    r"|full\s+name"
    r")"
)

# Role/entity labels can start clinical prose ("Bệnh nhân nam 45 tuổi", "Patient presents with ..."), so they require
# an explicit field delimiter (colon, table column, or end-of-line for next-line value).
_ROLE_LABEL_SRC = (
    r"(?:"
    r"benh\s+nhan"
    r"|nguoi\s+benh"
    r"|bn"
    r"|patient"
    r"|(?:bac\s+si|bs\.?)(?:\s+(?:xet\s+nghiem|ke\s+don|dieu\s+tri|kham(?:\s+benh)?|chi\s+dinh(?:\s+xet\s+nghiem)?|phu\s+trach|thuc\s+hien"
    r"|lam\s+benh\s+an|chuyen\s+khoa|doc\s+(?:ket\s+qua|phim)|chuyen|ket\s+luan|chan\s+doan|sieu\s+am|x\s*-?\s*quang|noi\s+soi|phau\s+thuat|gay\s+me"
    r"|gia\s+dinh|truc))?"
    r"|dieu\s+duong(?:\s+(?:truong|phu\s+trach|tiep\s+nhan|cham\s+soc|thuc\s+hien))?"
    r"|(?:ky|phau|thu)\s+thuat\s+vien|ktv(?:\s+xet\s+nghiem)?|thay\s+thuoc(?:\s+(?:kham\s+benh|dieu\s+tri))?|ho\s+sinh|nu\s+ho\s+sinh|duoc\s+si|y\s+si|y\s+ta"
    r"|truong\s+(?:khoa|phong)(?:\s+(?:xet\s+nghiem|kham\s+benh))?|giam\s+doc(?:\s+benh\s+vien)?"
    r"|nguoi\s+(?:lam\s+xet\s+nghiem|lap(?:\s+(?:phieu|bang))?|thuc\s+hien|lay\s+mau|nhan(?:\s+mau)?|giao|ky|giam\s+ho|dai\s+dien|lien\s+he"
    r"|bao\s+tin|cham\s+soc|cap\s+phat|kham)"
    r"|nurse|technician|pharmacist|radiologist|surgeon"
    r"|nguoi\s+nha(?:\s+(?:benh\s+nhan|nguoi\s+benh|bn))?"
    r"|nguoi\s+than"
    r"|nguoi\s+chuyen"
    r"|(?:(?:attending|ordering|referring)\s+)?(?:doctor|physician)"
    r")"
)

_BILINGUAL_SUFFIX_SRC = r"(?:\s*/\s*(?:full\s+name|patient(?:'s)?\s+name|patient|name|doctor|physician))?"

_ANY_LABEL_SRC = rf"(?:{_PURE_NAME_LABEL_SRC}|{_ROLE_LABEL_SRC}){_BILINGUAL_SUFFIX_SRC}"

_EXACT_LABEL_RE = re.compile(rf"^{_ANY_LABEL_SRC}\s*:?$", re.IGNORECASE)
_PURE_NAME_LABEL_RE = re.compile(_PURE_NAME_LABEL_SRC, re.IGNORECASE)
_COLON_LABEL_RE = re.compile(rf"(?<![a-z0-9]){_ANY_LABEL_SRC}\s*:", re.IGNORECASE)
_PURE_SPACE_LABEL_RE = re.compile(rf"(?<![a-z0-9]){_PURE_NAME_LABEL_SRC}{_BILINGUAL_SUFFIX_SRC}\s+", re.IGNORECASE)
_BS_DOT_RE = re.compile(r"(?<![a-z0-9])bs\.\s+", re.IGNORECASE)

_INLINE_FIELD_RE = re.compile(
    r"\s+(?:so\s+)?(?:"
    r"tuoi|gioi(?:\s+tinh)?|nam\s+sinh|ngay\s+sinh|ma\s+bn|mrn|dob|age|sex|gender"
    r"|sdt|dien\s+thoai|phone|dia\s+chi|address|khoa|phong|chan\s+doan|ngay|date|bhyt|cccd|cmnd|giuong|buong"
    r"|nghe\s+nghiep|dan\s+toc|quoc\s+tich|nhom\s+mau|can\s+nang|ma\s+(?:so|ho\s+so|benh\s+nhan)|ho\s+so"
    r"|ngay\s+(?:vao\s+vien|kham|nhap\s+vien)|email|ngay\s+thang\s+nam\s+sinh|sinh\s+(?:ngay|nam)"
    r"|ma\s+(?:nguoi\s+benh|benh\s+an|y\s+te)|doi\s+tuong|vao\s+vien|luu\s+tru"
    r")\s*:",
    re.IGNORECASE,
)

# The same labels where OCR dropped the colon. Words that can end a name are left out: "Nguyễn Đăng Khoa",
# "Nguyen Nam Sinh".
_BARE_FIELD_RE = re.compile(
    r"\s(?:(?:số|so)\s+)?(?:giới\s+tính|năm\s+sinh|ngày\s+sinh|mã\s+bn|mã\s+bệnh\s+nhân|địa\s+chỉ|chẩn\s+đoán|điện\s+thoại|sđt"
    r"|gioi\s+tinh|ngay\s+sinh|ma\s+bn|dia\s+chi|chan\s+doan|dien\s+thoai|sdt|ma\s+benh\s+nhan|bhyt|cccd|cmnd"
    r"|nghề\s+nghiệp|nghe\s+nghiep|dân\s+tộc|dan\s+toc|quốc\s+tịch|quoc\s+tich|nhóm\s+máu|nhom\s+mau"
    r"|ngày\s+tháng\s+năm\s+sinh|mã\s+(?:người\s+bệnh|bệnh\s+án|y\s+tế)|ngày\s+(?:vào|nhập)\s+viện"
    r"|ngay\s+thang\s+nam\s+sinh|ma\s+(?:nguoi\s+benh|benh\s+an|y\s+te)|ngay\s+(?:vao|nhap)\s+vien"
    r"|đối\s+tượng|doi\s+tuong|giới(?=\s+n(?:am|ữ))|(?:cân\s+nặng|can\s+nang)(?=\s+\d)"
    # "Nguyễn Sinh Nam 45 tuổi" is a name and an age.
    r"|sinh\s+nam(?=\s+\d(?!\d*\s*tu[ổo]i))"
    r"|(?:tuổi|tuoi|nam\s+sinh|sinh\s+ngày|sinh\s+năm|sinh\s+ngay)(?=\s+\d)"
    # "Nguyễn Văn Phong 45 tuổi" is a name and an age, not a room.
    r"|(?:phòng|phong|giường|giuong|buồng|buong)(?=\s+\d(?!\d*\s*tu[ổo]i)))(?!\w)",
    re.IGNORECASE,
)

# "Nguyễn Văn An Khoa Tim mạch": a department after a whole name; "Nguyễn Đăng Khoa" and "Trần Khoa Nam" are names.
# "Trần Minh Khoa chỉ định xét nghiệm" is a name before prose, so a department in lower case must be a known one.
_DEPARTMENT_RE = re.compile(
    r"^\w+(?:\s+\w+){1,4}?(\s+khoa)\s+(?!(?:nam\s+\d+|khoa|nữ|nhập|vào|ra|xuất|chuyển|đến|nhap|vao|xuat|chuyen|den)\b)(\w+)",
    re.IGNORECASE,
)
_DEPARTMENTS: frozenset[str] = frozenset(
    "nội ngoại nhi sản phụ tim mắt răng tai da hô cấp hồi ung truyền xét dược thần "
    "noi ngoai san mat rang ho cap hoi truyen xet duoc".split()
)
# "Nguyễn Văn An Nam 45 tuổi": the sex after a whole name.
_SEX_RE = re.compile(r"\s(nam|nữ|nu)(?=\s+\d+\s*tu[ổo]i)", re.IGNORECASE)
# The verb after a name, for text whose case does not show where the name ends. "Được" and "Hiện" can be names.
_CLAUSE_RE = re.compile(
    r"\s(?:(?:nhập|vào|ra|xuất|chuyển|đến)\s+(?:viện|khoa|tuyến|khám)|tái\s+khám|khám\s+lại|chỉ\s+định|điều\s+trị"
    r"|tử\s+vong|bị|có|đang|đã"
    r"|(?:nhap|vao|ra|xuat|chuyen|den)\s+(?:vien|khoa|tuyen|kham)|tai\s+kham|kham\s+lai|chi\s+dinh|dieu\s+tri"
    r"|tu\s+vong)(?!\w)",
    re.IGNORECASE,
)

# The usual field headings of a form, compared without accents with the whole cell.
_FORM_HEADING_RE = re.compile(
    r"(?:tuoi|gioi(?: tinh)?|(?:ngay|nam)(?: thang nam)? sinh|dia chi|(?:ma|so) (?:bn|benh nhan|ho so|bhyt|hsba)|mrn"
    r"|khoa(?: (?:phong|dieu tri|kham|yeu cau))?|phong|giuong|buong|chan doan(?: .*)?|dien thoai|sdt|bhyt|cccd|cmnd"
    r"|age|sex|gender|dob|date of birth|address|phone|department|ward|diagnosis)\s*:?"
)

_SYNTHETIC_SUFFIX_RE = re.compile(r"\s*(\((?:giả\s+lập|gia\s+lap|test|synthetic)\))\s*$", re.IGNORECASE)

_LEADING_TITLE_RE = re.compile(
    r"^(?:(?:PGS|GS|ThS|TS|BSCK\w*|BS|CK\w*|ĐD|DS|KTV|Dr|Mrs|Mr|Ms|Ông|Bà|Anh|Chị|Cháu|Bé)(?:\.\s*|\s+))+",
    re.IGNORECASE,
)

_ANH_NAME_RE = re.compile(r"anh\s+\w", re.IGNORECASE)

_DISALLOWED_CHARS_RE = re.compile(r"[0-9%/^=<>+μµ°*@#]")
_MAX_VALUE_CHARS = 160
_WORD_RE = re.compile(r"[^\W\d_]+(?:[-'’][^\W\d_]+)*")
_TABLE_SEP_RE = re.compile(r"^[\s|:\-]+$")

# Words of laboratory reports and English clinical prose that are no part of a person name, compared without accents.
_CLINICAL_WORDS: frozenset[str] = frozenset(
    {
        *"acute chronic syndrome disease failure infection breath hypertension diabetes pneumonia fibrillation".split(),
        *"embolism thrombosis shock seizure seizures fracture bleeding pain fever cough stroke sepsis asthma".split(),
        *"edema pulmonary renal cardiac hepatic coronary cerebral respiratory abdominal severe mild moderate".split(),
        *"infarction ulcer tumor tumour carcinoma dyspnea headache dizziness diarrhea dehydration obesity".split(),
        *"obstruction hemorrhage ischemia arrhythmia tachycardia bradycardia hypotension pregnancy".split(),
        *"pregnant dementia epilepsy migraine tuberculosis dengue malaria covid influenza".split(),
        *"anemia cancer injury appendicitis hepatitis gastritis bronchitis arthritis nausea vomiting stable".split(),
        *"cirrhosis liver kidney stones pleural effusion allergic hernia herniation reflux apnea disorder".split(),
        *"depressive depression anxiety bipolar varicose veins hemorrhoids gallbladder diabetic thyroid nodule".split(),
        *"retention stenosis gout atopic bacterial viral peripheral fatty abscess colic aneurysm dissection".split(),
        *"attack zona".split(),
        "glucose",
        "hba1c",
        "hemoglobin",
        "creatinine",
        "creatinin",
        "cholesterol",
        "triglyceride",
        "platelets",
        "wbc",
        "rbc",
        "hgb",
        "hct",
        "mcv",
        "potassium",
        "sodium",
        "natri",
        "kali",
        "calci",
        "bilirubin",
        "albumin",
        "protein",
        "ure",
        "urea",
        "uric",
        "ast",
        "alt",
        "ggt",
        "tsh",
        "crp",
        "esr",
        "inr",
        "aptt",
        "mmol",
        "umol",
        "meq",
        "mmhg",
        "mcg",
        "mg",
        "dl",
        "ml",
        "male",
        "female",
        "normal",
        "abnormal",
        "positive",
        "negative",
        "pending",
        "unknown",
        "none",
        "routine",
        "urgent",
        "emergency",
        "blood",
        "pressure",
        "prescription",
        "referral",
        "diagnosis",
        "history",
        "presents",
        "denies",
        "reports",
        "complains",
        "fever",
        "pain",
        "chest",
        "cough",
        "allergy",
        "allergies",
        "drug",
        "room",
        "department",
        "tablet",
        "capsule",
        "daily",
        "twice",
        "days",
        "weeks",
        "months",
        "years",
        "patient",
        "doctor",
        "physician",
    }
)

# A labelled value is masked unless it is clearly something else: a name that is not found is sent to the provider.
# Vietnamese terms are therefore compared as whole words with their accents ("Triệu Thị Mai", "Nguyễn Chí Sơn" and
# "Trần Kim Tuyến" are names; "triệu chứng", "chỉ số" and "chuyển tuyến" are not).
_CLINICAL_TERMS: tuple[str, ...] = (
    "đường dùng",
    "phạm vi tham chiếu",
    "lý lịch",
    "nội dung",
    "sốt",
    "bệnh",
    "thuốc",
    "huyết",
    "chẩn",
    "đoán",
    "đau",
    "khó",
    "không",
    "chưa",
    "bị",
    "triệu chứng",
    "chuyển tuyến",
    "chuyển viện",
    "chuyển khoa",
    "chỉ định",
    "xét nghiệm",
    "kết quả",
    "điều trị",
    "phòng khám",
    "y tế",
    "đái tháo",
    "tim mạch",
    "hô hấp",
    "nội khoa",
    "ngoại khoa",
    "cấp cứu",
    "bất thường",
    "năm sinh",
    "ngày sinh",
    "giới tính",
    "số lượng",
    "tiểu cầu",
    "hồng cầu",
    "chỉ số",
    "liều dùng",
    "số lần",
    "thời gian",
    "chuyên khoa",
    "mức độ",
    "tiền sử",
    "nhập viện",
    "xuất viện",
    "ngoại trú",
    "nội trú",
    "tái khám",
    "theo dõi",
    "kiểm soát",
    "nước tiểu",
    "địa chỉ",
    "điện thoại",
    "nghề nghiệp",
    "mã số",
    "ghi chú",
    "dị ứng",
    "nhóm máu",
    "chức vụ",
    "phòng ban",
    "hồ sơ",
    "nơi sinh",
    "số phòng",
    "số giường",
    "mã bhyt",
    "số bhyt",
    "quê quán",
    "birth date",
    "phone number",
    "home address",
    "ward number",
    "chief complaint",
    "nguyên quán",
    "dân tộc",
    "quốc tịch",
    "tôn giáo",
    "medical record",
    "date of birth",
    "lab result",
    "test result",
    "test name",
    "blood test",
    "lab test",
)

# These can also end a name ("Nguyễn Trung Tâm", "Lê Dương Tính"), so they count only at the start of the value.
_LEADING_CLINICAL_TERMS: tuple[str, ...] = (
    "trung tâm",
    "viêm",
    "suy",
    "hen",
    "trương lực",
    "bình thường",
    "âm tính",
    "dương tính",
    "bạch cầu",
    "sinh hóa",
    "sinh hoá",
    "đơn vị",
    "lý do",
    "lí do",
    "khám",
    # States of a patient, often in capitals: "Bệnh nhân: HÔN MÊ".
    "hôn mê",
    "sốc",
    "rối loạn",
    "thoái hóa",
    "thoái hoá",
    "thiếu máu",
    "loét",
    "trào ngược",
    "sỏi",
    "phù",
    "vàng da",
    "liệt",
    "sút cân",
    "nhiễm",
    "nữ",
    "cao tuổi",
    "ăn uống",
    "ho (?:có đờm|nhiều|từng cơn|kéo dài)",
    "tăng (?:sinh|áp|tiết)",
    "thai (?:ngoài|chết|lưu)",
    "tăng (?:men|cân|đường|mỡ|kali|natri|bạch cầu|tiểu cầu|nhãn áp)",
    "chảy máu",
    "ngất",
    "mất",
    "lơ mơ",
    "tỉnh",
    "nguy kịch",
    "tử vong",
    "ngừng tim",
    "ngưng tim",
    "ngừng thở",
    "ngưng thở",
    "thở",
    "co giật",
    "đột quỵ",
    "nhồi máu",
    "chấn thương",
    "tai nạn",
    "gãy",
    "ung thư",
    "nôn",
    "buồn nôn",
    "chóng mặt",
    "mệt",
    "tiêu chảy",
    "ho khan",
    "ho ra",
    "ho đờm",
    "ngộ độc",
    "mang thai",
    "phẫu thuật",
    "ổn định",
    "vào viện",
    "ra viện",
    "sinh hiệu",
    "lâm sàng",
    "đang",
    "đã",
    "có",
)

# Headings typed without accents, compared with the whole value: "Le Dieu Tri" may be a person, "Khoa dieu tri" is not.
_UNACCENTED_HEADINGS: frozenset[str] = frozenset(
    {
        "ngay sinh",
        "di ung",
        "nhom mau",
        "chuc vu",
        "phong ban",
        "ho so",
        "benh an",
        "noi sinh",
        "so phong",
        "so giuong",
        "ma bhyt",
        "so bhyt",
        "phan loai",
        "que quan",
        "dan toc",
        "quoc tich",
        "ton giao",
        "nam sinh",
        "gioi tinh",
        "dia chi",
        "dien thoai",
        "nghe nghiep",
        "ma so",
        "ghi chu",
        "duong dung",
        "pham vi tham chieu",
        "ly lich",
        "noi dung",
        "ket qua",
        "chi so",
        "don vi",
        "so luong",
        "xet nghiem",
        "chan doan",
        "chuyen khoa",
        "khoa dieu tri",
    }
)

# Common surnames, with their accents or typed without any: "Đặng" and "Dang" count, "Đang thở oxy" does not.
# Surnames that open clinical sentences without accents ("Ho khan", "Cao huyết áp", "Do té ngã") are left out.
_ACCENTED_SURNAMES: frozenset[str] = frozenset(
    "nguyễn trần lê phạm hoàng huỳnh vũ võ đặng bùi đỗ ngô đinh trịnh đoàn phan dương trương lý đào mai lương phùng "
    "vương châu hồ".split()
)
_PLAIN_SURNAMES: frozenset[str] = frozenset(
    "nguyen tran le pham hoang huynh vu vo dang bui ngo dinh trinh doan phan duong truong ly dao mai luong phung "
    "vuong chau".split()
)

# Further surnames that are also ordinary words ("Tăng", "Từ", "Cao"): they count only when every word is capitalised.
_RARER_SURNAMES: frozenset[str] = frozenset(
    "lâm lam tạ ta tô to hà ha cao lưu luu tăng tang kiều kieu triệu trieu tống tong từ tu chu nghiêm nghiem mạc mac "
    "thạch thach kim ninh khuất khuat lục luc doãn doan phí phi đàm dam cù cu giang thân than quách quach thái thai la "
    "ho đồng dong tôn ton hứa hua".split()
)
_MIDDLE_NAMES: frozenset[str] = frozenset(("văn", "thị", "van", "thi"))
_COMMON_MIDDLE_NAMES: frozenset[str] = _MIDDLE_NAMES | frozenset(
    "hữu đức minh ngọc thanh quốc xuân kim hoàng bảo gia khánh anh thu hồng tuấn đình công quang thành phương như "
    "huu duc quoc xuan hoang bao khanh hong tuan dinh cong nhu ngoc".split()
)
# Surnames that are ordinary words in lower case: "mai ra viện", "đinh nội tủy", "dương vật".
_WORDLIKE_SURNAMES: frozenset[str] = frozenset("mai đinh dinh dương duong".split())

# Clinical text typed without accents that opens with the letters of a surname: "Dang tho oxy" is "Đang thở oxy".
_UNACCENTED_OPENER_RE = re.compile(
    r"(?:dang (?:tho|dieu tri|dung|uong|mang thai|sot|theo doi|dau"
    r"|kho (?:tho|nuot|ngu|chiu)|ho (?:khan|dom|ra|nhieu|tung con)"
    r"|non|co giat|truyen|nam vien|nhap vien|chay (?:mau|dich|mu)|hon me|bi|met moi)"
    r"|duong (?:tinh|huyet|tho|tieu|dung|mau|uong|tiem)|phan (?:ung|ve|biet|loai)|ngo doc|ly do"
    r"|truong luc|vo mach|dinh duong|mai tang)\b"
)
# States of a patient in text typed without accents, at its start: "BENH NHAN: HON ME SAU".
_UNACCENTED_STATE_RE = re.compile(
    r"(?:hon me|mat y thuc|lo mo|co giat|nguy kich|tu vong|dot quy|kho tho|met moi|chong mat|viem|ton thuong"
    r"|ho (?:khan|co dom|dom|ra mau|nhieu|tung con|keo dai)|ha (?:duong huyet|than nhiet|canxi|natri|kali)"
    r"|tang (?:sinh|ap|tiet)|thai (?:ngoai|chet)|dong (?:kinh|mau)|phi dai (?:lanh|tuyen|that|tam)|tu (?:mau|dich)"
    r"|lupus|polyp|tho (?:oxy|may)|tang (?:men|can|duong|mo|kali|bach cau)"
    r"|(?:tang|ha|cao) huyet ap|tinh tao|nhoi mau|ngung (?:tim|tho)|soc (?:phan ve|nhiem)|chay mau"
    r"|suy (?:tim|than|ho hap|gan)|dau (?:nguc|bung|dau)|tran (?:dich|khi)|dai thao duong|sot|khong|chua ghi nhan"
    r"|gay (?:xuong|co)|chan thuong|tieu chay|xuat huyet|di ung|buon non|ngo doc|roi loan|thoai hoa|thieu mau|loet"
    r"|trao nguoc|soi (?:than|mat)|phu (?:chan|hai|phoi|toan)|vang da|liet|sut can|mat ngu"
    r"|nhiem|nu (?:mang|\d)|cao tuoi"
    r"|vao vien|an uong|tai kham|benh|can theo doi|dang (?:dieu tri|theo doi))\b"
)
# A value, not a heading: "45", "BN123", "Nam", "ICU". "HbA1c", "CA125", "CD117" and "Nội dung" are headings.
_ROW_VALUE_RE = re.compile(
    r"\d|(?:bn|mrn|pid|hs|ba|hsba)-?\d|(?:male|female|nam|nữ|nu|icu|(?:nội|ngoại)(?: trú)?|nhi|sản)\s*$",
    re.IGNORECASE,
)
_DIGIT_NEXT_RE = re.compile(r"-?\d")
_CLINICAL_TERM_RE = re.compile(
    rf"(?<!\w)(?:{'|'.join(_CLINICAL_TERMS)})(?!\w)|^(?:{'|'.join(_LEADING_CLINICAL_TERMS)})(?!\w)"
)


def _fold(text: str) -> str:
    decomposed = unicodedata.normalize("NFD", text.casefold()).replace("đ", "d")
    return "".join(c for c in decomposed if not unicodedata.combining(c))


def _fold_with_map(text: str) -> tuple[str, list[int]]:
    """Return `(folded, index_map)` where `index_map[i]` is the index in `text` of `folded[i]`."""
    folded_chars: list[str] = []
    index_map: list[int] = []
    for idx, ch in enumerate(text):
        decomposed = unicodedata.normalize("NFD", ch.casefold()).replace("đ", "d")
        for sub in decomposed:
            if not unicodedata.combining(sub):
                folded_chars.append(sub)
                index_map.append(idx)
    index_map.append(len(text))
    return "".join(folded_chars), index_map


def _is_name_label(label: str) -> bool:
    return bool(_PURE_NAME_LABEL_RE.match(_fold(label).strip()))


def _is_label(text: str) -> bool:
    return bool(_EXACT_LABEL_RE.match(_fold(text).strip()))


# "APPENDICITIS", "PSORIASIS", "NEUROPATHY": the endings of English diagnoses.
_CLINICAL_ENDINGS = ("itis", "osis", "iasis", "pathy", "plasia", "ectomy", "scopy", "rrhea", "rrhoea", "algia", "emia")


def _is_clinical(words: list[str]) -> bool:
    """`words`: a candidate name in NFC."""
    text = " ".join(words).casefold()
    folded = _fold(text)
    return (
        not _CLINICAL_WORDS.isdisjoint(folded.split())
        or any(len(word) >= 6 and word.endswith(_CLINICAL_ENDINGS) for word in folded.split())
        or _CLINICAL_TERM_RE.search(text) is not None
        or _FORM_HEADING_RE.fullmatch(folded) is not None
        or folded == text
        and (text in _UNACCENTED_HEADINGS or _UNACCENTED_STATE_RE.match(text) is not None)
    )


_SPACED_NAME_RE = re.compile(
    r"([^\W\d_]+(?: [^\W\d_]+)?)(?: {2,}|\t+)"
    r"([^\W\d_]+(?: [^\W\d_]+){0,3}(?:(?: {2,}|\t+)[^\W\d_]+)?)(?=$|[\t(]| {2})"
)


def _spaced_name(text: str) -> str:
    """A name that OCR broke after its first or middle word ("Nguyễn  Văn An", "Nguyễn Văn  An"), or ""."""
    m = _SPACED_NAME_RE.match(text)
    if m is None:
        return ""
    head = m.group(1).casefold().split()
    tail = m.group(2).split()
    surname = head[0] in _ACCENTED_SURNAMES | _PLAIN_SURNAMES or (
        head[0] in _RARER_SURNAMES and all(word[0].isupper() for word in [m.group(1), *tail])
    )
    broken = surname and (len(head) == 1 or head[1] in _MIDDLE_NAMES)
    return m.group() if broken and not _is_clinical(tail) and not _is_label(m.group(2)) else ""


def _cut_fields(text: str) -> str:
    """`text` up to the next column, inline metadata label ("Tuổi: 45") or doctor ("BS. ...")."""
    s = re.split(r"\||,|;|/|\s+[–—-]\s+|\s+(?i:bs)\.\s", text, maxsplit=1)[0].strip()
    folded_s, idx_map = _fold_with_map(s)
    if inline_m := _INLINE_FIELD_RE.search(folded_s):
        s = s[: idx_map[inline_m.start()]].strip()
    if bare_m := _BARE_FIELD_RE.search(s):
        s = s[: bare_m.start()].strip()
    department_m = _DEPARTMENT_RE.match(s)
    if department_m and (
        department_m.group(2).casefold() in _DEPARTMENTS or department_m.group(2)[0].isupper() and not s.isupper()
    ):
        s = s[: department_m.start(1)].strip()
    if sex_m := _SEX_RE.search(s):
        before = s[: sex_m.start()].casefold().split()
        # "Nguyễn Văn Nam 45 tuổi" and "Nguyễn Thị Nữ 45 tuổi" are whole names; "Lê Hà Nam" may be one.
        shortest, middle_names = (2, _MIDDLE_NAMES) if sex_m.group(1).casefold() == "nữ" else (3, _COMMON_MIDDLE_NAMES)
        if len(before) >= shortest and before[-1] not in middle_names:
            s = s[: sex_m.start()].strip()
    return _spaced_name(s) or re.split(r"\t| {2,}", s, maxsplit=1)[0].strip()


def _starts_with_surname(words: list[str]) -> bool:
    """Whether text with only its first letter in upper case is a name."""
    text = " ".join(words).casefold()
    surname = text.partition(" ")[0]
    if surname in _ACCENTED_SURNAMES and not text.isascii():
        return True
    return text.isascii() and surname in _PLAIN_SURNAMES and _UNACCENTED_OPENER_RE.match(text) is None


def _is_table_name(words: list[str]) -> bool:
    return _starts_with_surname(words) or (
        all(word[0].isupper() for word in words)
        and (
            words[0].casefold() in _RARER_SURNAMES
            # "Do" is "Đỗ" without accents, or "due to".
            or (words[0].casefold() == "do" and (len(words) == 2 or words[1].casefold() in _COMMON_MIDDLE_NAMES))
        )
    )


def _is_lower_case_name(words: list[str]) -> bool:
    """ "nguyễn văn an" after "Bệnh nhân:"; "mai ra viện" is prose."""
    if not 2 <= len(words) <= 5 or not all(word.islower() for word in words):
        return False
    if words[0] in _RARER_SURNAMES:
        return len(words) >= 3 and words[1] in _COMMON_MIDDLE_NAMES
    if words[0] in _WORDLIKE_SURNAMES:
        return words[1] in _COMMON_MIDDLE_NAMES | _ACCENTED_SURNAMES | _PLAIN_SURNAMES
    return _starts_with_surname(words)


# The shape of a Vietnamese syllable without accents: "NGUC", not "SMITH".
_SYLLABLE_RE = re.compile(
    r"(?:ngh?|gh|gi|kh|ph|th|tr|ch|nh|qu|[bcdghklmnprstvx])?[aeiouy]{1,3}(?:ng|nh|ch|[cmnpt])?", re.IGNORECASE
)
_LONGEST_NAME = 5


def _without_prose(sentence: str, words: list[re.Match[str]]) -> str:
    """`sentence` starts with a surname and its case does not show where the name ends: "bùi văn an nhập viện vì ho"."""
    if len(words) <= _LONGEST_NAME:
        return sentence
    middle = [w.group().casefold() in _COMMON_MIDDLE_NAMES for w in words[1:3]]
    return sentence[: words[3 if all(middle) else 2].end()]


def _cut_prose(value: str) -> str:
    """The name at the start of a value that may be prose: "Nguyễn Văn An nhập viện" -> "Nguyễn Văn An", or ""."""
    sentence = re.split(r"(?<=\w\w)\.\s|:", value, maxsplit=1)[0]
    clause_m = _CLAUSE_RE.search(sentence)
    if clause_m and len(_WORD_RE.findall(sentence[: clause_m.start()])) >= 2:
        sentence = sentence[: clause_m.start()]
    words = list(_WORD_RE.finditer(sentence))
    end = 0
    count = 0
    for word in words:
        if count >= 2 and len(word.group()) > 1 and word.group().isupper() and not words[1].group().isupper():
            break  # "Nguyễn Văn An VIÊM PHỔI"
        if not word.group()[0].isupper() or _DIGIT_NEXT_RE.match(sentence, word.end()):  # "B12", "COVID-19"
            break
        end, count = word.end(), count + 1
    if count >= 2:
        name = sentence[:end]
        texts = [w.group() for w in words[:count]]
        # Capitals say nothing about a name when all is in capitals: "TỨC NGỰC TRÁI". "JOHN SMITH" stays a name.
        if name.isupper():
            if _is_table_name(texts):
                return _without_prose(name, words[:count])
            if count == 2 and _ANH_NAME_RE.match(name):  # "ANH THƯ"
                return name
            if not name.isascii() or all(_SYLLABLE_RE.fullmatch(text) for text in texts):
                return ""
        return name
    # "Nguyễn văn an" is a name, "Viêm phổi cộng đồng" is not.
    texts = [w.group() for w in words]
    if count and _starts_with_surname(texts):
        return _without_prose(sentence, words)
    # Also "Cao thị mai", where only the first word is capitalised.
    if not texts or not _is_lower_case_name([texts[0].casefold(), *texts[1:_LONGEST_NAME]]):
        return ""
    return _without_prose(sentence, words)


def _clean_candidate(raw: str, name_label: bool) -> str | None:
    """The person name in a labelled value, or None. `name_label`: the label asks for a name ("Họ tên"), not only for
    a person ("Bệnh nhân"), so a value typed in lower case is a name too."""
    s = unicodedata.normalize("NFC", raw).strip()
    if not s:
        return None

    s = _cut_fields(s[: 2 * _MAX_VALUE_CHARS])

    # Preserve a trailing synthetic marker like "(giả lập)" or "(test)"; drop any other parenthetical.
    suffix = ""
    syn_m = _SYNTHETIC_SUFFIX_RE.search(s)
    if syn_m:
        suffix = syn_m.group(1)
        s = s[: syn_m.start()].strip()
    elif "(" in s:
        s = s.split("(", 1)[0].strip()

    # Drop trailing age/year/number separated by whitespace (e.g. "Nguyễn Văn An 45 tuổi").
    s = re.split(r"\s+\d", s, maxsplit=1)[0].strip()

    # Strip leading medical titles / honorifics and outer punctuation.
    s = s.strip(":-–—|.,;_ \t")
    untitled = _LEADING_TITLE_RE.sub("", s).strip(":-–—|.,;_ \t")
    if not (_ANH_NAME_RE.match(s) and len(_WORD_RE.findall(untitled)) < 2):  # "Anh Thư" is a whole name
        s = untitled
    if _is_label(s):
        return None
    if not name_label:
        s = _cut_prose(s)
    if not s or _DISALLOWED_CHARS_RE.search(s):
        return None

    words = _WORD_RE.findall(s)
    if not (2 <= len(words) <= 6):
        return None
    if sum(len(w) for w in words) < 3:
        return None
    if _is_clinical(words):
        return None

    return f"{s} {suffix}".strip() if suffix else s


def _split_columns(line: str) -> tuple[str, list[str]] | None:
    if "|" in line:
        raw_cells = [c.strip() for c in line.split("|")]
        if line.strip().startswith("|") and raw_cells:
            raw_cells = raw_cells[1:]
        if line.strip().endswith("|") and raw_cells:
            raw_cells = raw_cells[:-1]
        return ("|", raw_cells) if len(raw_cells) >= 2 else None
    if "\t" in line:
        cells = [c.strip() for c in line.split("\t")]
        return ("\t", cells) if len(cells) >= 2 else None
    if "  " in line:
        cells = [c.strip() for c in re.split(r" {2,}", line.strip()) if c.strip()]
        return ("  ", cells) if len(cells) >= 2 else None
    return None


def _split_with_delim(line: str, delim: str) -> list[str]:
    if delim == "|":
        raw_cells = [c.strip() for c in line.split("|")]
        if line.strip().startswith("|") and raw_cells:
            raw_cells = raw_cells[1:]
        if line.strip().endswith("|") and raw_cells:
            raw_cells = raw_cells[:-1]
        return raw_cells
    if delim == "\t":
        return [c.strip() for c in line.split("\t")]
    return [c.strip() for c in re.split(r" {2,}", line.strip()) if c.strip()]


# The hint under a signature heading: "(Ký, ghi rõ họ tên)".
_SIGN_HINT_RE = re.compile(r"\((?:ky|ghi ro|signature|sign|full name|chu ky)[^()]*\)")


def _next_data_line(lines: list[str], start_idx: int) -> str | None:
    for j in range(start_idx, len(lines)):
        candidate = lines[j].strip()
        if not candidate or _TABLE_SEP_RE.match(candidate):
            continue
        if candidate[0] == "(" and _SIGN_HINT_RE.fullmatch(_fold(candidate[:_MAX_VALUE_CHARS])):
            continue
        return lines[j]
    return None


def _next_line_value(lines: list[str], start_idx: int) -> str:
    """The next data line, or "" when it is another "label: value" field."""
    line = (_next_data_line(lines, start_idx) or "").strip()[: 2 * _MAX_VALUE_CHARS]
    value = _cut_fields(unicodedata.normalize("NFC", line))
    return "" if ":" in value else value


def _is_header_row(lines: list[str], idx: int) -> bool:
    following = next((lines[j].strip() for j in range(idx + 1, len(lines)) if lines[j].strip()), "")
    return "-" in following and _TABLE_SEP_RE.match(following) is not None


def _further_rows(lines: list[str], header_idx: int, delim: str, width: int) -> list[list[str]]:
    """The rows of a list after its first one, up to a blank line, another width or another label."""
    rows: list[list[str]] = []
    for line in lines[header_idx + 1 :]:
        if not line.strip():
            break
        if _TABLE_SEP_RE.match(line):
            continue
        cells = _split_with_delim(unicodedata.normalize("NFC", line), delim)
        if len(cells) != width or any(_is_label(cell) for cell in cells):
            break
        rows.append(cells)
    return rows[1:]


def _table_values(
    beside: str,
    beneath: str,
    name_label: bool,
    *,
    columns: int,
    has_row_value: bool,
    is_header: bool,
    next_label: str = "",
) -> tuple[str, ...]:
    """Which cells hold the name of a label in a row: the one beside it (keys and values in one row), the one beneath it
    (a header row), or both when nothing tells them apart, so that a name is not sent by mistake."""
    first, second = _clean_candidate(beside, name_label), _clean_candidate(beneath, name_label)
    if first is None or second is None:
        return (beside, beneath)
    # "Pham vi" is a rare name, and a common heading.
    heading = is_header and _fold(first) == "pham vi"
    first_is_name = not heading and _is_table_name(_WORD_RE.findall(first))
    second_is_name = _is_table_name(_WORD_RE.findall(second))
    if first_is_name != second_is_name:
        return (beside,) if first_is_name else (beneath,)
    if first_is_name:  # one of them may be a heading such as "Phạm vi tham chiếu"
        return (beside, beneath)
    if columns % 2:  # keys and values come in pairs
        return (beneath,)
    if has_row_value:  # "| Patient Name | John Smith | Age | 45 |"
        return (beside,)
    if columns >= 4 and _FORM_HEADING_RE.fullmatch(_fold(next_label)):
        return (beside,)  # "| Họ tên | John Smith | Chẩn đoán | Viêm phổi |"
    return (beside,) if columns == 2 and not is_header else (beside, beneath)


def extract_labelled_names(text: str) -> tuple[str, ...]:
    """Return deduplicated full person names found after form/table labels in `text`."""
    if not text:
        return ()

    found: list[str] = []
    seen_folded: set[str] = set()

    def _add(raw: str, name_label: bool) -> bool:
        cleaned = _clean_candidate(raw, name_label)
        if not cleaned:
            return False
        names = [cleaned]
        shorter, _, last = cleaned.rpartition(" ")
        # "Lê Hà Nam 45 tuổi": a person "Lê Hà Nam", or a man "Lê Hà". Mask both.
        if last.casefold() == "nam" and " " in shorter and _SEX_RE.search(raw[:_MAX_VALUE_CHARS]):
            if shorter.split()[-1].casefold() not in _MIDDLE_NAMES:
                names.append(shorter)
        for name in names:
            key = name.casefold()  # with accents: "Lê Hà" and "Lê Hạ" are two people
            if key not in seen_folded:
                seen_folded.add(key)
                found.append(name)
        return True

    lines = text.splitlines()
    for idx, raw_line in enumerate(lines):
        line = unicodedata.normalize("NFC", raw_line)
        stripped = line.strip()
        if not stripped:
            continue

        # 1. Table columns (horizontal key|value or vertical header row + next-line value row).
        cols = _split_columns(line)
        if cols is not None:
            delim, cells = cols
            below: list[str] = []
            further: list[list[str]] | None = None
            is_header = has_row_value = False
            if any(_is_label(cell) for cell in cells):
                nxt = _next_data_line(lines, idx + 1)
                below = _split_with_delim(unicodedata.normalize("NFC", nxt), delim) if nxt is not None else []
                is_header = _is_header_row(lines, idx)
                has_row_value = any(_ROW_VALUE_RE.match(cell) for cell in cells[1::2])
            for col_idx, cell in enumerate(cells):
                if not _is_label(cell):
                    continue
                name_label = _is_name_label(cell)
                beside = cells[col_idx + 1] if col_idx + 1 < len(cells) and not _is_label(cells[col_idx + 1]) else ""
                beneath = below[col_idx] if col_idx < len(below) else ""
                for value in _table_values(
                    beside,
                    beneath,
                    name_label,
                    columns=len(cells),
                    has_row_value=has_row_value,
                    is_header=is_header,
                    next_label=cells[col_idx + 2] if col_idx + 2 < len(cells) else "",
                ):
                    _add(value, name_label)
                # A list has one name in each row under its header.
                in_row = _clean_candidate(beside, name_label)
                first_row = _clean_candidate(beneath, name_label)
                if in_row and _is_table_name(_WORD_RE.findall(in_row)):
                    continue
                if is_header:
                    if first_row is None and beneath and in_row:
                        continue
                elif first_row is None or not _is_table_name(_WORD_RE.findall(first_row)):
                    continue
                if further is None:
                    further = _further_rows(lines, idx, delim, len(cells))
                for row in further:
                    name = _clean_candidate(row[col_idx], name_label)
                    if name and (is_header or _is_table_name(_WORD_RE.findall(name))):
                        _add(name, name_label)

        # 2. Colon-delimited `Label: Value` (same line, or next non-empty line if value is blank).
        folded_line, idx_map = _fold_with_map(line)
        colon_matches = list(_COLON_LABEL_RE.finditer(folded_line))
        if colon_matches:
            for m_idx, m in enumerate(colon_matches):
                start_orig = idx_map[m.end()]
                end_orig = idx_map[colon_matches[m_idx + 1].start()] if m_idx + 1 < len(colon_matches) else len(line)
                remainder = line[start_orig:end_orig].strip()
                if remainder:
                    _add(remainder, _is_name_label(m.group()))
                elif m_idx == len(colon_matches) - 1:
                    _add(_next_line_value(lines, idx + 1), _is_name_label(m.group()))

        # 3. Standalone label line without colon -> value on next non-empty line.
        elif _is_label(stripped):
            _add(_next_line_value(lines, idx + 1), _is_name_label(stripped))
            continue

        # 4. Inline "BS. Name" or pure name-field label where OCR dropped the colon.
        colon_starts = [m.start() for m in colon_matches]
        in_colon_label = {i for m in colon_matches for i in range(m.start(), m.end())}
        for pattern, name_label in ((_BS_DOT_RE, False), (_PURE_SPACE_LABEL_RE, True)):
            matches = [m for m in pattern.finditer(folded_line) if m.start() not in in_colon_label]
            stops = sorted([m.start() for m in matches] + colon_starts)
            for m in matches:
                stop_idx = bisect_left(stops, m.end())
                start = idx_map[m.end()]
                end = idx_map[stops[stop_idx]] if stop_idx < len(stops) else len(line)
                _add(line[start : min(end, start + _MAX_VALUE_CHARS)], name_label)

    return tuple(found)
