"""AI-23: how the service calls Tesseract, and how the `vie` pass restores Vietnamese accents."""

import subprocess
from typing import Any

import pytest

from shp_ai.extraction.ocr import TesseractOcrEngine

HEADER = "level\tpage_num\tblock_num\tpar_num\tline_num\tword_num\tleft\ttop\twidth\theight\tconf\ttext\n"


def _tsv(*words: tuple[str, int, int]) -> str:
    """A one-line page; each word is `(text, left, confidence)`."""
    return HEADER + "".join(f"5\t1\t1\t1\t1\t{i}\t{x}\t0\t40\t20\t{c}\t{w}\n" for i, (w, x, c) in enumerate(words, 1))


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
    ],
)
def test_the_vie_pass_changes_nothing_else(
    monkeypatch: pytest.MonkeyPatch, first: tuple[str, int, int], vie: tuple[str, int, int]
) -> None:
    _fake_tesseract(monkeypatch, {"vie+eng": _tsv(first), "vie": _tsv(vie)})
    assert TesseractOcrEngine().extract(b"png", "image/png").text == first[0]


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
