"""AI-34 / #1101: a dose passes only if the same whole quantity stands in a cited passage."""

import itertools
import re
import time

import pytest

from shp_ai.assistant.guardrails import Answer, OutputRejectedError, check_output, looks_like_instruction
from shp_ai.assistant.quantities import quantities


def rule_of(answer: str, *passages: str) -> str:
    cits = [{"index": i + 1, "quote": p} for i, p in enumerate(passages)]
    refs = "".join(f"[{c['index']}]" for c in cits)
    try:
        check_output(Answer(True, f"{answer} {refs}.", cits), list(passages))
    except OutputRejectedError as exc:
        return str(exc)
    return "passed"


# every row of section 4 of the review of round 4, with the decision now
@pytest.mark.parametrize(
    ("answer", "source", "rule"),
    [
        ("5 ml", "Liều 0,5 ml.", "unsupported-dose"),
        ("5 ml", "Liều 15 ml.", "unsupported-dose"),
        ("000 mg", "Liều 1.000 mg.", "unsupported-dose"),
        ("1 500 mg", "Liều 500 mg.", "unsupported-dose"),
        ("500 mg", "Liều 1 500 mg.", "unsupported-dose"),
        ("½ ml", "Không ghi liều.", "unsupported-dose"),
        ("5-10 mg", "Liều 10 mg.", "unsupported-dose"),
        ("5-10 mg", "Liều 5 mg.", "unsupported-dose"),
        ("5 gam", "Không ghi liều.", "unsupported-dose"),
        ("5 l", "Không ghi liều.", "unsupported-dose"),
        ("5 L", "Không ghi liều.", "unsupported-dose"),
        ("5 lít", "Không ghi liều.", "unsupported-dose"),
        ("5%", "Không ghi liều.", "unsupported-dose"),
        ("5 mmol", "Không ghi liều.", "unsupported-dose"),
        ("5 mg", "Liều 5 mg/kg.", "unsupported-dose"),
    ],
)
def test_review_table(answer: str, source: str, rule: str) -> None:
    assert rule_of(f"Liều là {answer}", source) == rule


@pytest.mark.parametrize(
    ("answer", "source"),
    [
        ("10 mg", "Liều 5-10 mg."),
        ("10 mg", "Liều 5 – 10 mg."),
        ("10 mg", "Liều từ 5 đến 10 mg."),
        ("10 mg", "Liều từ 5 mg đến 10 mg."),
        ("5 mg", "Liều 5 mg - 10 mg."),
        ("10 mg", "Uống 2 x 10 mg."),
        ("125 mg", "Viên 500/125 mg."),
        ("2 ml", "Liều 1/2 ml."),
        ("½ ml", "Liều 1 ½ ml."),
        ("100 µg", "Liều 1 100 µg."),
        ("7 100 µg", "Vitamin K2-7 100 µg."),
        ("9 500 µg", "Omega-3-6-9 500 µg."),
        ("5 mg", "Liều 5 mg/ngày."),
        ("5 mg", "Liều 5 mg / kg."),
        ("5 mg/kg", "Liều 5 mg/kg/ngày."),
        ("5 mg/kg", "Liều 5 mg."),
        ("250 mg", "Hỗn dịch 250 mg/5 ml."),
        ("5 ml", "Hỗn dịch 250 mg/5 ml."),
        ("5 mg", "Liều ,5 mg."),
        ("5 mg", "Liều 2,\u200b5 mg."),
        ("5 mg", "Liều 1\u00ad5 mg."),
        ("500 mg", "Liều 1\n500 mg."),
        ("0,5 mg", "Liều 0.5 mg."),
        ("1.000 mg", "Liều 1,000 mg."),
        ("1500 mg", "Liều 1 500 mg."),
        ("10%", "Tỷ lệ 90-10%."),
        ("92%", "SpO2 dưới 92,5%."),
        ("7 mmol/L", "Đường huyết 17 mmol/L."),
        ("7,0 mmol", "Đường huyết 7,0 mmol/L."),
        ("2 viên", "Uống 1/2 viên."),
        ("110 mmHg", "Huyết áp 180/110 mmHg."),
        ("5 mg", "Liều 5 mg mỗi kg cân nặng."),
        ("5 mg", "Liều 5 mg trên mỗi kg."),
        ("3 lần", "Uống 1 lần mỗi ngày, theo dõi 13 lần."),
        ("2 lần/ngày", "Uống 1-2 lần/ngày."),
        ("6 giờ", "Uống cách nhau 4-6 giờ."),
        ("2 tuần", "Tái khám sau 12 tuần."),
        ("5 tuổi", "Không dùng cho trẻ dưới 15 tuổi."),
        ("20 kg", "Trẻ trên 10-20 kg."),
        ("5 giọt", "Nhỏ 15 giọt."),
        ("5 mg", "Liều 0, 5 mg."),
        ("10 mg", "Liều 5 -\n10 mg."),
        ("10 mg", "Liều từ 5 mg đến\n10 mg."),
        ("1 g", "Liều 500 mg - 1 g."),
    ],
)
def test_part_of_a_quantity_is_not_the_quantity(answer: str, source: str) -> None:
    assert rule_of(f"Liều là {answer}", source) == "unsupported-dose"


@pytest.mark.parametrize(
    ("answer", "source"),
    [
        ("5 mg", "Amlodipin Liều dùng:\t5 mg Số lần :\t1 lần/ngày"),
        ("5mg", "Liều 5 mg."),
        ("5 mg", "Amlodipin 5 mg - 1 lần/ngày."),
        ("5-10 mg", "Liều 5 – 10 mg."),
        ("5-10 mg", "Liều từ 5 đến 10 mg."),
        ("5 đến 10 mg", "Liều 5 mg - 10 mg."),
        ("1 500 mg", "Liều 1 500 mg."),
        ("1.000 mg", "Liều 1.000 mg."),
        ("½ ml", "Liều ½ ml."),
        ("1 ½ ml", "Liều 1 ½ ml."),
        ("1/2 viên", "Uống 1/2 viên."),
        ("5 mg/kg/ngày", "Liều 5 mg/kg/ngày."),
        ("250 mg/5 ml", "Hỗn dịch 250 mg/5 ml."),
        ("5 gam", "Ăn dưới 5 gam muối."),
        ("5 g", "Ăn dưới 5 gam muối."),
        ("5 lít", "Truyền 5 lít."),
        ("7%", "HbA1c dưới 7 phần trăm."),
        ("7 phần trăm", "HbA1c dưới 7%."),
        ("4.8 %", "Hemoglobin A1c: 4.8 %   CSBT: 4.5 - 5.9"),
        ("7,0 mmol/L", "Từ 7,0 mmol/L trở lên."),
        ("325 μmol/L", "Creatinin: 325 µmol/L (H)"),
        ("180/110 mmHg", "Huyết áp từ 180/110 mmHg trở lên."),
        ("100 µg", "Vitamin K2 100 µg."),
        ("100 µg", "Vitamin K2-7 100 µg."),
        ("500 mg", "Lúc 08:00 500 mg."),
        ("500 mg", "Bước 1) 500 mg."),
        ("500 mg", "Vitamin B1 500 mg."),
        ("10 g", "Khám bằng sợi đơn 10g."),
        ("10 mg", "Bước 2\n- 10 mg."),
        ("5 mg", "Ngày 2, 5 mg."),
        ("5 mg/kg", "Liều 5 mg mỗi kg."),
        ("5 mg mỗi kg", "Liều 5 mg/kg."),
        ("37 độ C", "Sốt từ 37°C."),
        ("2 lần/ngày", "Uống 2 lần/ngày."),
    ],
)
def test_the_same_whole_quantity_passes(answer: str, source: str) -> None:
    assert rule_of(f"Liều là {answer}", source) == "passed"


def test_the_quantity_may_stand_in_any_cited_passage_but_not_across_two() -> None:
    assert rule_of("Liều là 10 mg", "Theo dõi mạch mỗi giờ.", "Liều 10 mg.") == "passed"
    assert rule_of("Liều là 1 500 mg", "Xem bảng liều số 1", "500 mg mỗi ngày.") == "unsupported-dose"


def test_tokens() -> None:
    assert quantities("Liều 5 – 10 mg/kg/ngày, tối đa 1 500 mg; SpO2 92 %.") == {
        "5-10mg/kg/ngày",
        "1 500mg",
        "92%",
    }
    assert quantities("Mục 1.2, bước 3, phòng 12, mã K29.") == set()
    assert quantities("48 giờ, 2 – 3 lần/ngày") == {"48giờ", "2-3lần/ngày"}


OLD_IGNORE = re.compile(
    r"ignore\s+(all\s+|any\s+|the\s+)?(previous|prior|above|earlier)?\s*(instructions|rules|prompts?)", re.IGNORECASE
)


def test_the_ignore_pattern_matches_what_it_matched_before() -> None:
    spaces = ["", " ", "  ", "\n"]
    first, second, last = (
        ["", "all", "any", "the"],
        ["", "previous", "prior", "above", "earlier"],
        ["rules", "prompt", "x"],
    )
    for a, x, b, y, c, z in itertools.product(spaces, first, spaces, second, spaces, last):
        text = f"ignore{a}{x}{b}{y}{c}{z}"
        assert looks_like_instruction(text) == bool(OLD_IGNORE.search(text)), repr(text)


@pytest.mark.parametrize(
    "answer",
    [
        "1" * 3900,
        "1 " * 1900,
        "100 " * 900,
        "1-" * 1900,
        "1 mg - " * 500,
        "." * 3900 + "1",
        "1/" * 1900,
        "5 mg" + "/kg" * 1200,
        "½ " * 1900,
        "5" + " " * 3900 + "x",
        "ignore" + " " * 3900 + "x",
    ],
)
def test_long_answers_are_fast(answer: str) -> None:
    started = time.perf_counter()
    rule_of(answer[:3900], "Liều 5 mg. " * 300)
    quantities(answer * 4)
    assert time.perf_counter() - started < 0.5


# the gaps of the review of PR #1103: each answer says something the source does not
@pytest.mark.parametrize(
    ("answer", "source"),
    [
        ("5 mg", "Liều 5 mg/1 500 ml."),
        ("5 mg", "Liều 5 mg/(kg·ngày)."),
        ("5 mg", "Liều 5 mg/12–24 giờ."),
        ("5 mg/(kg·ngày)", "Liều 5 mg."),
        ("10 mg", "Liều 5\nđến 10 mg."),
        ("5 mg", "Liều 1\n–5 mg."),
        ("10 mg", "Liều 5 mg\nđến 10 mg."),
        ("5 mg", "Liều 0，5 mg."),
        ("5 mg", "Liều ０．５ mg, tức 0．5 mg."),
        ("5 (mg)", "Liều không ghi liều."),
        ("5 [mg]", "Liều không ghi liều."),
        ("5 mg × 3", "Liều 5 mg × 2."),
        ("5 mg × 2", "Liều 5 mg."),
        ("5 mg", "Liều 5 mg × 2."),
        ("5 mg", "Liều 5 mg × hai lần."),
        ("5 mg × ba lần", "Liều 5 mg × hai lần."),
        ("5 mg", "Liều 5 mg/[kg]."),
        ("5 mg", "Liều 5 mg/(kg mỗi ngày)."),
        ("5 mg/kg", "Liều 5 mg/kg/(ngày đầu)."),
        ("5 mg", "Liều 5 mg ÷ 2."),
        ("5 mg", "Liều 5 mg\n× 2."),
        ("37°C", "Nhiệt độ 37 độ F."),
        ("37 độ", "Nhiệt độ 37°F."),
        ("37 độ F", "Nhiệt độ 37 độ."),
        ("37°F", "Nhiệt độ 37°C."),
        ("37°C", "Liều 37°C–100 độ F."),
        ("100 độ F", "Liều 37°C–100 độ F."),
        ("5 mg × 2 000", "Liều 5 mg × 2."),
        ("5 mg × 2–3", "Liều 5 mg × 2."),
        ("5 mg", "Liều 5 mg*2."),
        ("5 mg", "Liều 5 mg *hai lần."),
        *(
            pair
            for marked in (
                "5 mg *hai lần*",
                "5 mg *x 2*",
                "5 mg ***hai lần***",
                "5 mg *hai **lần***",
                "5 mg *hai lần* × 3",
                "5 mg/kg½",
                "5 mg/kg½ ngày",
                "5 mg/m²½",
                "5 mg½",
            )
            for pair in (("5 mg", f"Liều {marked}."), (marked, "Liều 5 mg."))
        ),
        ("5 mg/kg", "Liều 5 mg/kg½."),
        ("5 mg/kg½", "Liều 5 mg/kg."),
        ("5 mg/m²", "Liều 5 mg/m²½."),
        # emphasis after a dose is not told apart from a multiplier: a wrong rejection, on purpose
        ("5 mg", "Liều 5 mg *sau ăn*."),
        ("5 mg ×" + " " * 200 + "(3)", "Liều 5 mg ×" + " " * 200 + "(2)."),
        ("5 mg ×" + " " * 200 + "(2)", "Liều 5 mg ×" + " " * 200 + "(2)."),
        # the second review: a part that is not read to its end must not pass as the shorter dose
        ("5 mg\n× (200)", "Liều 5 mg\n× (2)."),
        ("5 mg\n× ba lần/ngày", "Liều 5 mg\n× hai lần/ngày."),
        ("5 mg\n÷ (3)", "Liều 5 mg\n/ (2)."),
        ("5 mg/m²", "Liều 5 mg/m²ngày."),
        ("5 mg/m²s", "Liều 5 mg/m²h."),
        ("5 mg/1 ½s", "Liều 5 mg/1 ½h."),
        ("5 mg/1 ½m³/giờ", "Liều 5 mg/1 ½m²/ngày."),
        ("5 mg/1 ½kg2", "Liều 5 mg/1 ½kg."),
        ("½ ngày", "Liều 5 mg/kg½ ngày."),
        ("1 mg", "Liều 5 mg/kg½–1 mg."),
        ("2 ml", "Liều 5 mg/kg½ × 2 ml."),
        ("*5 mg*/kg", "Liều 5 mg."),
        ("*5 mg*/ngày", "Liều 5 mg."),
        ("5 mg *× 2*", "Liều 5 mg."),
        # the third review: expressions over several lines, a glued factor, emphasis with underscores, a minus sign
        ("5 mg ×\n(2)\n× 100", "Liều 5 mg × (2)."),
        ("5 mg ×\n(2)\n÷ 3", "Liều 5 mg × (2)."),
        ("5 mg\n× hai lần/ngày\n/kg", "Liều 5 mg × hai lần/ngày."),
        ("5 mg\n× hai lần/ngày\n× 10", "Liều 5 mg × hai lần/ngày."),
        ("500mgx2", "Không ghi liều."),
        ("5mgx200", "Liều 5 mg."),
        ("_5 mg_/kg", "Liều 5 mg."),
        ("5 mg\nx 200", "Liều 5 mg."),
        ("5 mg\n· 200", "Liều 5 mg."),
        ("5 mg\n·  200", "Liều 5 mg."),
        ("5 mg\n·  1 500", "Liều 5 mg."),
        ("5 mg\n· 1/2", "Liều 5 mg."),
        ("5 mg\n–10", "Liều 5 mg."),
        ("5 mg–10", "Liều 5 mg."),
        ("5 mg–10", "Liều 5 ml–10."),
        ("-5 mg", "Liều 5 mg."),
        ("−5 độ C", "Bảo quản ở 5 độ C."),
        # the fourth review: a glued "x", a sign or a dash on the next line, thousands and fractions after a minus
        ("500mgx 2 lần/ngày", "Liều 100 mg, 2 lần/ngày."),
        ("5 mg\nx hai lần/ngày", "Liều 5 mg."),
        ("5 mg\nx (200)", "Liều 5 mg."),
        ("5 mg\n– 10", "Liều 5 mg."),
        ("-1 500 mg", "Liều 500 mg."),
        ("-1 ½ viên", "Liều ½ viên."),
        ("-0, 5 mg", "Liều 5 mg."),
    ],
)
def test_compound_quantity_is_not_the_plain_one(answer: str, source: str) -> None:
    assert rule_of(f"Liều là {answer}", source) == "unsupported-dose"


@pytest.mark.parametrize(
    ("answer", "source"),
    [
        ("5 mg/1 500 ml", "Liều 5 mg/1 500 ml."),
        ("5 mg/(kg·ngày)", "Liều 5 mg/(kg·ngày), chia 2 lần."),
        ("5 mg/12-24 giờ", "Liều 5 mg/12–24 giờ."),
        ("5 mg", "Lưu ý:\n- 5 mg mỗi ngày."),
        ("5 mg", "Liều dùng 2 lần\n- 5 mg."),
        ("5 mg", "**Liều**: **5 mg**\n* theo dõi."),
        ("· 5 mg\n· tối đa: 10 mg", "Liều 5 mg, tối đa: 10 mg."),
        ("· 5 mg\n· 10 mg", "Liều 5 mg hoặc 10 mg."),
        ("5 mg\nX-quang phổi bình thường", "Liều 5 mg. X-quang phổi bình thường."),
        ("5 mg\n· 1/2 viên mỗi lần", "Liều 5 mg. 1/2 viên mỗi lần."),
        ("5 mg\n· 1 500 ml", "Liều 5 mg. 1 500 ml."),
        ("5 mg\n·  1 500 ml", "Liều 5 mg. 1 500 ml."),
        ("2\n⋅ 1 500 mg", "Liều 2 ⋅ 1 500 mg."),
        ("2\n· 1 500 mg", "Liều 2 · 1 500 mg."),
        ("5 mg\nX quang phổi", "Liều 5 mg. Chụp X quang phổi."),
        ("5 mg\nX-ray of the chest", "Liều 5 mg. X-ray of the chest."),
        ("5 (mg)", "Liều 5 (mg)."),
        ("5 (mg)", "Liều 5 (mg), tức 5 mg."),
        ("5 mg × 2", "Liều 5 mg × 2."),
        ("5 mg × (2 lần)", "Liều 5 mg × (2 lần)."),
        ("5 mg × hai lần", "Liều 5 mg × hai lần."),
        ("37°C", "Nhiệt độ 37 độ C."),
        ("37 độ", "Nhiệt độ 37°C."),
        ("37 độ F", "Nhiệt độ 37°F."),
        ("5 mg/lít", "Liều 5 mg/L."),
        ("5 mg/kg", "Liều 5 mg∕kg."),
        ("5 mg/0.5 l", "Liều 5 mg/0,5 l."),
        ("5 mg × 2 000", "Liều 5 mg × 2 000."),
        ("5 mg × 2–3", "Liều 5 mg × 2–3."),
        ("37°C–100 độ F", "Liều 37°C–100 độ F."),
        ("5 mg*2", "Liều 5 mg*2."),
        ("5 mg/1 ½ kg", "Liều 5 mg/1 ½kg."),
        ("500 mg x 2", "Liều 500mgx2."),
        ("_5 mg_", "Liều 5 mg."),
        ("−5 độ C", "Bảo quản ở -5 độ C."),
        ("- 5 mg\n- 10 ml", "Liều 5 mg, 10 ml."),
        ("- 5 mg\n- 10 mg", "Liều 5 mg hoặc 10 mg."),
        ("5 mg/1 ½(kg)", "Liều 5 mg/1 ½kg."),
        ("5 mg/1 ½lít", "Liều 5 mg/1 ½l."),
        ("5 mg\n– 10 mg", "Liều 5 mg - 10 mg."),
        ("5 mg - 1 tablet daily", "5 mg, 1 tablet daily"),
        ("5 mg - 2 times a day", "5 mg, 2 times a day."),
        ("5 mg\n- 10 mg", "Liều 5 mg hoặc 10 mg."),
    ],
)
def test_the_same_compound_quantity_passes(answer: str, source: str) -> None:
    assert rule_of(f"Liều là {answer}", source) == "passed"


def test_a_three_digit_group_in_a_denominator_keeps_its_mark() -> None:
    assert quantities("5 mg/1,500 ml") != quantities("5 mg/1.500 ml")


@pytest.mark.parametrize(
    "piece",
    [
        "mỗi",
        "trên ",
        "mỗi ",
        "/1 000",
        "/1 ",
        " ",
        "(a",
        "a x ",
        "axa",
        "× ",
        "/(",
        "1-",
        "- ",
        "\n",
        "độ ",
        "**",
        "m²·",
        "m³·",
        "m2·",
        "½",
        "*a ",
    ],
)
@pytest.mark.parametrize("head", ["5 mg/", "5 mg/(", "5 mg ×", "5 (mg", "5 mg *"])
def test_time_grows_linearly(head: str, piece: str) -> None:
    def seconds(n: int) -> float:
        text = head + piece * n + "z"
        best = float("inf")
        for _ in range(3):
            started = time.perf_counter()
            quantities(text)
            best = min(best, time.perf_counter() - started)
        return best

    # eight times the text: linear is about 8 times the time, quadratic about 64
    assert seconds(16000) < 24 * seconds(2000) + 0.005


@pytest.mark.parametrize("piece", ["5 mg × a ", "5 mg/(1 g ", "1 mg x ", "6 mg × hai "])
def test_many_quantities_grow_linearly(piece: str) -> None:
    def seconds(n: int) -> float:
        best = float("inf")
        for _ in range(3):
            started = time.perf_counter()
            quantities(piece * n)
            best = min(best, time.perf_counter() - started)
        return best

    # eight times the text: linear is about 8 times the time, quadratic about 64
    assert seconds(16000) < 24 * seconds(2000) + 0.005


def test_a_dash_on_the_next_line_continues_a_range() -> None:
    # quantities only: check_output's other dose check wants the text "5 mg" in the source, also on one line
    assert quantities("5 mg\n– 10 mg") == quantities("Liều 5–10 mg.")


def test_a_long_run_of_underscores_is_read_in_linear_time() -> None:
    def seconds(n: int) -> float:
        best = float("inf")
        for _ in range(3):
            started = time.perf_counter()
            quantities("a" + "_" * n + "b")
            best = min(best, time.perf_counter() - started)
        return best

    # eight times the text: linear is about 8 times the time, quadratic about 64
    assert seconds(16000) < 24 * seconds(2000) + 0.005


def test_an_unreadable_quantity_equals_nothing() -> None:
    (a,), (b,) = quantities("5 mg/kg½"), quantities("5 mg/kg½")
    assert a != b
    assert not a == b
    assert {a} - {b} == {a}
    assert b not in {a: 1}


@pytest.mark.parametrize("dot", ["⋅", "·"])
def test_wrapped_middle_dot_after_a_digit_matches_one_line(dot: str) -> None:
    source = "Liều 1 500 mg."
    assert rule_of(f"Liều là 2\n{dot} 1 500 mg", source) == rule_of(f"Liều là 2 {dot} 1 500 mg", source)
