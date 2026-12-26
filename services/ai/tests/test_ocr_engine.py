"""AI-23: how the service calls Tesseract, and how the `vie` pass restores Vietnamese accents."""

import subprocess
import time
import unicodedata
from typing import Any

import pytest

from shp_ai.extraction.ocr import OcrError, TesseractOcrEngine, _restore_accents

HEADER = "level\tpage_num\tblock_num\tpar_num\tline_num\tword_num\tleft\ttop\twidth\theight\tconf\ttext\n"


def _row(
    word: str,
    left: int,
    conf: int | str,
    *,
    page: int = 1,
    word_num: int = 1,
    top: int = 0,
    width: int = 40,
    height: int = 20,
) -> str:
    return f"5\t{page}\t1\t1\t1\t{word_num}\t{left}\t{top}\t{width}\t{height}\t{conf}\t{word}\n"


def _tsv(*words: tuple[str, int, int]) -> str:
    """A one-line page; each word is `(text, left, confidence)`."""
    return HEADER + "".join(_row(w, x, c, word_num=i) for i, (w, x, c) in enumerate(words, 1))


def _fake_tesseract(monkeypatch: pytest.MonkeyPatch, by_lang: dict[str, str]) -> list[list[str]]:
    calls: list[list[str]] = []

    def run(cmd: list[str], **_: Any) -> subprocess.CompletedProcess[str]:
        calls.append(cmd)
        return subprocess.CompletedProcess(cmd, 0, by_lang[cmd[cmd.index("-l") + 1]], "")

    monkeypatch.setattr(subprocess, "run", run)
    return calls


def test_accents_dropped_by_the_first_pass_come_from_the_vie_pass(monkeypatch: pytest.MonkeyPatch) -> None:
    calls = _fake_tesseract(
        monkeypatch,
        {
            "vie+eng": _tsv(("Tim", 0, 96), ("mach", 50, 90), ("lan/ngay", 100, 88)),
            "vie": _tsv(("Tim", 0, 96), ("mạch", 51, 92), ("lần/ngày", 100, 80)),
        },
    )
    result = TesseractOcrEngine().extract(b"png", "image/png")
    assert result.text == "Tim mạch lần/ngày"
    assert [b.text for b in result.boxes] == ["Tim", "mạch", "lần/ngày"]
    assert result.boxes[1].confidence == 0.9
    assert sorted(c[c.index("-l") + 1] for c in calls) == ["vie", "vie+eng"]
    assert {c[c.index("--psm") + 1] for c in calls} == {"6"}


@pytest.mark.parametrize(
    ("first", "vie"),
    [
        (("mL", 0, 90), ("ml.", 0, 95)),  # other characters
        (("SpO2", 0, 90), ("SpỎ2", 0, 95)),  # a code with a digit
        (("THU", 0, 96), ("THỦ", 0, 60)),  # `vie` is much less sure
        (("mach", 0, 90), ("mạch", 200, 95)),  # another place on the page
        (("Khẩn", 0, 80), ("Khan", 0, 95)),  # never remove an accent
        (("má", 0, 80), ("mà", 0, 95)),  # never swap an existing accent
        ((unicodedata.normalize("NFD", "má"), 0, 80), ("mà", 0, 95)),  # never swap an existing NFD accent
        (("mg/dL", 0, 90), ("mg/đL", 0, 90)),  # protected unit
        (("IU", 0, 90), ("IÚ", 0, 90)),  # protected unit / short uppercase code
        (("mmol/L", 0, 90), ("mmôl/L", 0, 90)),  # protected unit
        (("ALT", 0, 90), ("ÁLT", 0, 90)),  # short uppercase code
        (("Glucose", 0, 90), ("Glucôse", 0, 90)),  # foreign / lab name
        (("Metformin", 0, 90), ("Metformín", 0, 90)),  # foreign / drug name
        (("=", 0, 90), ("≠", 0, 90)),  # symbol negation mark
        (("<", 0, 90), ("≮", 0, 90)),  # symbol negation mark
        (("Na", 0, 90), ("Nà", 0, 90)),  # protected clinical code
        (("Ca", 0, 90), ("Cá", 0, 90)),  # protected clinical code
        (("Pa", 0, 90), ("Pà", 0, 90)),  # protected clinical code
        (("Bun", 0, 90), ("Bún", 0, 90)),  # protected clinical code
        (("min", 0, 90), ("mìn", 0, 90)),  # protected unit
        (("Neu", 0, 90), ("Nếu", 0, 90)),  # protected lab code
        (("Leu", 0, 90), ("Lêu", 0, 90)),  # protected lab code
        (("Nit", 0, 90), ("Nịt", 0, 90)),  # protected lab code
        (("Cho", 0, 90), ("Chờ", 0, 90)),  # protected lab code
        (("Vit", 0, 90), ("Vịt", 0, 90)),  # protected lab code
        (("gam", 0, 90), ("gấm", 0, 90)),  # protected unit
        (("ui/ml", 0, 90), ("úi/ml", 0, 90)),  # protected unit
        (("mono", 0, 90), ("mônô", 0, 90)),  # protected lab code
        (("eos", 0, 90), ("éos", 0, 90)),  # protected lab code
        (("ba", 0, 90), ("bà", 0, 90)),  # protected lab code
        (("tri", 0, 90), ("trí", 0, 90)),  # protected lab code
        (("glu", 0, 90), ("glù", 0, 90)),  # protected lab code
        (("ure", 0, 90), ("ùre", 0, 90)),  # protected lab code
    ],
)
def test_the_vie_pass_changes_nothing_else(
    monkeypatch: pytest.MonkeyPatch, first: tuple[str, int, int], vie: tuple[str, int, int]
) -> None:
    _fake_tesseract(monkeypatch, {"vie+eng": _tsv(first), "vie": _tsv(vie)})
    assert TesseractOcrEngine().extract(b"png", "image/png").text == first[0]


@pytest.mark.parametrize(
    ("main_words", "vie_words", "expected"),
    [
        ([("Na", 0, 90), ("140", 50, 90)], [("Nà", 0, 90), ("140", 50, 90)], "Na 140"),
        ([("5", 0, 90), ("min", 50, 90)], [("5", 0, 90), ("mìn", 50, 90)], "5 min"),
        ([("3", 0, 90), ("lan", 50, 90)], [("3", 0, 90), ("lần", 50, 90)], "3 lan"),  # <=3 chars next to digit
        ([("45", 0, 90), ("tuoi", 50, 90)], [("45", 0, 90), ("tuổi", 50, 90)], "45 tuổi"),  # >3 chars next to digit
        (
            [("lan", 0, 90), (":", 40, 90), ("3", 80, 90)],
            [("lần", 0, 90), (":", 40, 90), ("3", 80, 90)],
            "lan : 3",
        ),  # punctuation token skipped
        (
            [("lan", 0, 90), ("|", 40, 90), ("65", 80, 90), ("%", 120, 90)],
            [("lần", 0, 90), ("|", 40, 90), ("65", 80, 90), ("%", 120, 90)],
            "lan | 65 %",
        ),  # pipe separator skipped
        (
            [("Neu", 0, 90), (":", 40, 90), ("65", 80, 90)],
            [("Nếu", 0, 90), (":", 40, 90), ("65", 80, 90)],
            "Neu : 65",
        ),
        (
            [("Neu", 0, 90), ("|", 40, 90), ("65", 80, 90), ("%", 120, 90)],
            [("Nếu", 0, 90), ("|", 40, 90), ("65", 80, 90), ("%", 120, 90)],
            "Neu | 65 %",
        ),
        (
            [("Vit", 0, 90), ("C", 40, 90)],
            [("Vịt", 0, 90), ("C", 40, 90)],
            "Vit C",
        ),
        (
            [("Leu", 0, 90), (":", 40, 90), ("neg", 80, 90)],
            [("Lêu", 0, 90), (":", 40, 90), ("neg", 80, 90)],
            "Leu : neg",
        ),
        (
            [("Ket", 0, 90), (":", 40, 90), ("neg", 80, 90)],
            [("Kết", 0, 90), (":", 40, 90), ("neg", 80, 90)],
            "Ket : neg",
        ),
        (
            [("Lym", 0, 90), (":", 40, 90), ("neg", 80, 90)],
            [("Lým", 0, 90), (":", 40, 90), ("neg", 80, 90)],
            "Lym : neg",
        ),
        (
            [("Mon", 0, 90), (":", 40, 90), ("neg", 80, 90)],
            [("Món", 0, 90), (":", 40, 90), ("neg", 80, 90)],
            "Mon : neg",
        ),
        (
            [("Lac", 0, 90), (":", 40, 90), ("neg", 80, 90)],
            [("Lạc", 0, 90), (":", 40, 90), ("neg", 80, 90)],
            "Lac : neg",
        ),
    ],
)
def test_clinical_neighbour_rule_protects_short_words_only(
    monkeypatch: pytest.MonkeyPatch,
    main_words: list[tuple[str, int, int]],
    vie_words: list[tuple[str, int, int]],
    expected: str,
) -> None:
    _fake_tesseract(monkeypatch, {"vie+eng": _tsv(*main_words), "vie": _tsv(*vie_words)})
    assert TesseractOcrEngine().extract(b"png", "image/png").text == expected


def test_d_to_d_stroke_and_nfd_output_normalized_to_nfc(monkeypatch: pytest.MonkeyPatch) -> None:
    nfd_don = unicodedata.normalize("NFD", "đơn")
    nfd_ma = unicodedata.normalize("NFD", "má")
    _fake_tesseract(
        monkeypatch,
        {
            "vie+eng": _tsv(("don", 0, 90), ("ma", 50, 90)),
            "vie": _tsv((nfd_don, 0, 90), (nfd_ma, 50, 90)),
        },
    )
    result = TesseractOcrEngine().extract(b"png", "image/png")
    assert result.text == "đơn má"
    assert unicodedata.is_normalized("NFC", result.text)


@pytest.mark.parametrize(("vie_conf", "expected"), [(80, "má"), (79, "ma")])
def test_confidence_margin_boundary(monkeypatch: pytest.MonkeyPatch, vie_conf: int, expected: str) -> None:
    _fake_tesseract(monkeypatch, {"vie+eng": _tsv(("ma", 0, 90)), "vie": _tsv(("má", 0, vie_conf))})
    assert TesseractOcrEngine().extract(b"png", "image/png").text == expected


@pytest.mark.parametrize(
    ("vie_left", "expected"),
    [
        (10, "ma"),  # width=30: overlap=20, union=40 -> IoU=0.5 (not strictly above 0.5)
        (9, "má"),  # width=30: overlap=21, union=39 -> IoU=0.538 (> 0.5)
    ],
)
def test_iou_boundary(monkeypatch: pytest.MonkeyPatch, vie_left: int, expected: str) -> None:
    main = HEADER + _row("ma", 0, 90, width=30)
    vie = HEADER + _row("má", vie_left, 90, width=30)
    _fake_tesseract(monkeypatch, {"vie+eng": main, "vie": vie})
    assert TesseractOcrEngine().extract(b"png", "image/png").text == expected


def test_matching_never_crosses_pages(monkeypatch: pytest.MonkeyPatch) -> None:
    main = HEADER + _row("ma", 0, 90, page=1) + _row("ma", 0, 90, page=2)
    vie = HEADER + _row("ma", 0, 90, page=1) + _row("má", 0, 90, page=2)
    _fake_tesseract(monkeypatch, {"vie+eng": main, "vie": vie})
    result = TesseractOcrEngine().extract(b"png", "image/png")
    assert [b.text for b in result.boxes] == ["ma", "má"]


def test_best_overlap_wins_regardless_of_candidate_order(monkeypatch: pytest.MonkeyPatch) -> None:
    main = HEADER + _row("ma", 0, 90)
    vie = HEADER + _row("mà", 12, 80, word_num=1) + _row("má", 0, 99, word_num=2)
    _fake_tesseract(monkeypatch, {"vie+eng": main, "vie": vie})
    assert TesseractOcrEngine().extract(b"png", "image/png").text == "má"


def test_each_vie_candidate_is_used_at_most_once(monkeypatch: pytest.MonkeyPatch) -> None:
    main = HEADER + _row("ma", 10, 90, word_num=1) + _row("ma", 0, 90, word_num=2)
    vie = HEADER + _row("má", 0, 95)
    _fake_tesseract(monkeypatch, {"vie+eng": main, "vie": vie})
    result = TesseractOcrEngine().extract(b"png", "image/png")
    assert [b.text for b in result.boxes] == ["ma", "má"]


def test_ambiguous_equal_overlap_keeps_main_word(monkeypatch: pytest.MonkeyPatch) -> None:
    main = HEADER + _row("ma", 0, 90)
    vie = HEADER + _row("mà", 0, 90, word_num=1) + _row("má", 0, 95, word_num=2)
    _fake_tesseract(monkeypatch, {"vie+eng": main, "vie": vie})
    assert TesseractOcrEngine().extract(b"png", "image/png").text == "ma"


def test_unaccented_best_box_keeps_main_word(monkeypatch: pytest.MonkeyPatch) -> None:
    main = HEADER + _row("ma", 0, 90, width=40)
    vie = HEADER + _row("ma", 0, 90, word_num=1, width=40) + _row("má", 8, 90, word_num=2, width=40)
    _fake_tesseract(monkeypatch, {"vie+eng": main, "vie": vie})
    assert TesseractOcrEngine().extract(b"png", "image/png").text == "ma"


@pytest.mark.parametrize("best_word", ["ma", "mà"])
def test_low_confidence_best_box_is_not_bypassed_by_worse_box(monkeypatch: pytest.MonkeyPatch, best_word: str) -> None:
    main = HEADER + _row("ma", 0, 90, width=40)
    vie = HEADER + _row(best_word, 0, 79, word_num=1, width=40) + _row("má", 8, 90, word_num=2, width=40)
    _fake_tesseract(monkeypatch, {"vie+eng": main, "vie": vie})
    assert TesseractOcrEngine().extract(b"png", "image/png").text == "ma"


def test_candidate_spanning_cell_boundary_is_found(monkeypatch: pytest.MonkeyPatch) -> None:
    # Main box spans cells (0,0), (1,0), (2,0); vie starts in cell (1,0), not (0,0).
    main = HEADER + _row("ma", 50, 90, width=80, height=20)
    vie = HEADER + _row("má", 64, 90, width=66, height=20)
    _fake_tesseract(monkeypatch, {"vie+eng": main, "vie": vie})
    assert TesseractOcrEngine().extract(b"png", "image/png").text == "má"


def test_wide_vie_box_is_matched(monkeypatch: pytest.MonkeyPatch) -> None:
    # Main covers 64 cells (uses grid lookup); vie covers 65 cells (stored in `wide`).
    main = HEADER + _row("ma", 0, 90, width=64 * 64, height=20)
    vie = HEADER + _row("má", 0, 90, width=64 * 65, height=20)
    _fake_tesseract(monkeypatch, {"vie+eng": main, "vie": vie})
    assert TesseractOcrEngine().extract(b"png", "image/png").text == "má"


def test_tie_at_exact_005_iou_boundary_keeps_main_word(monkeypatch: pytest.MonkeyPatch) -> None:
    main = HEADER + _row("ma", 0, 90, width=20, height=20)
    # IoU(má) = 1.0, IoU(mà) = 19/20 = 0.95; 1.0 - 0.95 == 0.050000000000000044 in IEEE 754.
    vie = (
        HEADER + _row("má", 0, 90, word_num=1, width=20, height=20) + _row("mà", 0, 95, word_num=2, width=19, height=20)
    )
    _fake_tesseract(monkeypatch, {"vie+eng": main, "vie": vie})
    assert TesseractOcrEngine().extract(b"png", "image/png").text == "ma"


@pytest.mark.parametrize(
    "vie_mode",
    [
        "error",
        "timeout",
        "bad_conf",
        "nan_conf",
        "over_100_conf",
        "reordered_short",
        "bad_utf8",
        "empty",
        "header_only",
        "os_error",
    ],
)
def test_vie_pass_failure_keeps_main_result(
    monkeypatch: pytest.MonkeyPatch, caplog: pytest.LogCaptureFixture, vie_mode: str
) -> None:
    marker = "VIE_LEAK_MARKER_739"

    def run(cmd: list[str], **kwargs: Any) -> subprocess.CompletedProcess[str]:
        lang = cmd[cmd.index("-l") + 1]
        if lang != "vie":
            return subprocess.CompletedProcess(cmd, 0, _tsv(("ma", 0, 90)), "")
        if vie_mode == "os_error":
            raise OSError(marker)
        if vie_mode == "error":
            return subprocess.CompletedProcess(cmd, 1, marker, marker)
        if vie_mode == "timeout":
            raise subprocess.TimeoutExpired(cmd, 30.0, output=marker, stderr=marker)
        if vie_mode == "bad_conf":
            return subprocess.CompletedProcess(cmd, 0, HEADER + _row("má", 0, "x"), marker)
        if vie_mode == "nan_conf":
            return subprocess.CompletedProcess(cmd, 0, HEADER + _row("má", 0, "nan"), marker)
        if vie_mode == "over_100_conf":
            return subprocess.CompletedProcess(cmd, 0, HEADER + _row("má", 0, "101"), marker)
        if vie_mode == "reordered_short":
            return subprocess.CompletedProcess(cmd, 0, "text\tpage_num\tleft\ttop\twidth\theight\tconf\nmá\n", marker)
        if vie_mode == "bad_utf8":
            assert kwargs.get("errors") == "replace"
            raw = HEADER.encode("utf-8") + b"\xff\xfe\n"
            return subprocess.CompletedProcess(cmd, 0, raw.decode("utf-8", errors="replace"), marker)
        if vie_mode == "empty":
            return subprocess.CompletedProcess(cmd, 0, "", marker)
        return subprocess.CompletedProcess(cmd, 0, HEADER, marker)

    monkeypatch.setattr(subprocess, "run", run)
    with caplog.at_level("WARNING", logger="shp_ai.extraction.ocr"):
        assert TesseractOcrEngine().extract(b"png", "image/png").text == "ma"
    if vie_mode in {"error", "timeout", "os_error"}:
        assert "optional vie accent pass failed" in caplog.text
    assert marker not in caplog.text


def test_main_pass_failure_still_raises(monkeypatch: pytest.MonkeyPatch) -> None:
    calls: list[str] = []

    def run(cmd: list[str], **_: Any) -> subprocess.CompletedProcess[str]:
        lang = cmd[cmd.index("-l") + 1]
        calls.append(lang)
        if lang == "vie":
            return subprocess.CompletedProcess(cmd, 0, _tsv(("má", 0, 90)), "")
        return subprocess.CompletedProcess(cmd, 1, "", "main failed")

    monkeypatch.setattr(subprocess, "run", run)
    with pytest.raises(OcrError, match="main failed"):
        TesseractOcrEngine().extract(b"png", "image/png")
    assert calls == ["vie+eng"]


def test_vie_pass_skipped_when_deadline_nearly_exhausted(monkeypatch: pytest.MonkeyPatch) -> None:
    calls: list[str] = []

    def run(cmd: list[str], **_: Any) -> subprocess.CompletedProcess[str]:
        lang = cmd[cmd.index("-l") + 1]
        calls.append(lang)
        time.sleep(0.12)
        return subprocess.CompletedProcess(cmd, 0, _tsv(("ma", 0, 90)), "")

    monkeypatch.setattr(subprocess, "run", run)
    result = TesseractOcrEngine(timeout_seconds=0.15).extract(b"png", "image/png")
    assert result.text == "ma"
    assert calls == ["vie+eng"]


def test_slow_vie_subprocess_stops_at_shared_deadline(monkeypatch: pytest.MonkeyPatch) -> None:
    real_run = subprocess.run
    timeouts: dict[str, float | None] = {}

    def run(cmd: list[str], **kwargs: Any) -> subprocess.CompletedProcess[str]:
        lang = cmd[cmd.index("-l") + 1]
        timeouts[lang] = kwargs.get("timeout")
        if lang == "vie":
            return real_run(["sleep", "30"], **kwargs)
        time.sleep(0.08)
        return subprocess.CompletedProcess(cmd, 0, _tsv(("ma", 0, 90)), "")

    monkeypatch.setattr(subprocess, "run", run)
    start = time.monotonic()
    result = TesseractOcrEngine(timeout_seconds=1.0).extract(b"png", "image/png")
    elapsed = time.monotonic() - start
    assert result.text == "ma"
    assert timeouts["vie+eng"] == 1.0
    assert timeouts["vie"] is not None and timeouts["vie"] < 1.0
    assert elapsed < 2.0


def test_merge_scales_near_linearly_with_repeated_words() -> None:
    def run_for(n: int) -> float:
        main = HEADER + "".join(_row("ma", i * 50, 90, word_num=i) for i in range(n))
        vie = HEADER + "".join(_row("má", i * 50, 90, word_num=i) for i in range(n))
        start = time.monotonic()
        out = _restore_accents(main, vie)
        elapsed = time.monotonic() - start
        assert out.count("\tmá") == n
        return elapsed

    t_n = run_for(400)
    t_4n = run_for(1600)
    assert t_4n / max(t_n, 1e-6) < 8.0


def test_merge_scales_linearly_with_unmatched_words() -> None:
    n = 2000
    main = HEADER + "".join(_row(f"a{i}", i * 50, 90, word_num=i) for i in range(n))
    vie = HEADER + "".join(_row(f"bá{i}", i * 50, 90, word_num=i) for i in range(n))
    start = time.monotonic()
    out = _restore_accents(main, vie)
    elapsed = time.monotonic() - start
    assert out.rstrip("\n") == main.rstrip("\n")
    assert elapsed < 0.5


@pytest.mark.parametrize("lang", ["eng", "vie"])
def test_a_single_model_needs_no_second_pass(monkeypatch: pytest.MonkeyPatch, lang: str) -> None:
    calls = _fake_tesseract(monkeypatch, {lang: _tsv(("mach", 0, 90))})
    assert TesseractOcrEngine(lang=lang).extract(b"png", "image/png").text == "mach"
    assert len(calls) == 1


@pytest.mark.parametrize(("preset", "expected"), [(None, "1"), ("2", "2")])
def test_tesseract_runs_single_threaded_unless_the_operator_says_otherwise(
    monkeypatch: pytest.MonkeyPatch, preset: str | None, expected: str
) -> None:
    if preset is None:
        monkeypatch.delenv("OMP_THREAD_LIMIT", raising=False)
    else:
        monkeypatch.setenv("OMP_THREAD_LIMIT", preset)
    limits: list[str] = []

    def run(cmd: list[str], **kwargs: Any) -> subprocess.CompletedProcess[str]:
        limits.append(kwargs["env"]["OMP_THREAD_LIMIT"])
        return subprocess.CompletedProcess(cmd, 0, _tsv(("mach", 0, 90)), "")

    monkeypatch.setattr(subprocess, "run", run)
    TesseractOcrEngine().extract(b"png", "image/png")
    assert limits == [expected, expected]
