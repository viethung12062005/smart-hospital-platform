"""Known person names in outgoing LLM text: Vietnamese spelling variants, whole-name matching, lossless restore, one
numbering for all messages of a call."""

import json
import unicodedata

import pytest

from shp_platform.llm import ChatMessage, FakeProvider, ToolCall
from shp_platform.llm.router import ChainStep, Router, RouterResult, StreamDelta, TaskConfig
from shp_platform.pii import redact

NAME = "Nguyễn Thị Hoà"
KNOWN = {"PERSON": [NAME]}


def router(fake: FakeProvider) -> Router:
    return Router([fake], {"t": TaskConfig([ChainStep(fake.name, "m")], "none")})


@pytest.mark.parametrize(
    "written",
    [
        "Nguyễn Thị Hoà",
        "Nguyễn Thị Hòa",  # the other accepted tone position
        "nguyễn thị hoà",
        "NGUYỄN THỊ HOÀ",
        "Nguyen Thi Hoa",
        "nguyen thi hoa",
        "Nguyễn Thi Hoà",  # accents partly typed
        "Nguyễn  Thị\nHoà",
        "Nguyen-Thi-Hoa",
        "nguyenthihoa",
        unicodedata.normalize("NFD", "Nguyễn Thị Hoà"),
    ],
)
def test_spelling_variants_are_masked_and_restored_as_written(written: str) -> None:
    text = f"Bệnh nhân {written}, đau ngực"
    r = redact(text, KNOWN)
    assert r.text == "Bệnh nhân [PERSON_1], đau ngực"
    assert r.restore(r.text) == text


def test_d_with_stroke_and_plain_d_are_the_same_letter() -> None:
    assert redact("dang van duc và Đặng Văn Đức", {"PERSON": ["Đặng Văn Đức"]}).text == "[PERSON_1] và [PERSON_2]"


def test_title_and_synthetic_suffix_are_not_needed_in_the_text() -> None:
    known = {"PERSON": ["BS. Trần Văn Bình (test)"]}
    assert redact("gặp Trần Văn Bình hôm nay", known).text == "gặp [PERSON_1] hôm nay"
    assert redact("gặp BS. Trần Văn Bình (test) hôm nay", known).text == "gặp BS. [PERSON_1] hôm nay"


@pytest.mark.parametrize(
    ("name", "text"),
    [
        ("Đỗ Bình", "nồng độ bình thường, nhiệt độ bình thường"),
        ("Nguyễn Văn An", "Bệnh nhân an thần, ăn uống được, văn bản hướng dẫn an toàn"),
        ("Lê Thị Hoa", "viêm da dị ứng phấn hoa, thị lực giảm"),
        ("An", "an thần, ăn uống, thuốc Ant"),
        ("Hà Anh", "phù thành anh"),
    ],
)
def test_medical_text_is_not_destroyed(name: str, text: str) -> None:
    assert redact(text, {"PERSON": [name]}).text == text


def test_email_containing_the_name_stays_one_email_token() -> None:
    r = redact("gửi nguyen.thi.hoa.90@example.com", KNOWN)
    assert r.text == "gửi [EMAIL_1]"


def test_all_messages_of_a_call_share_one_numbering() -> None:
    fake = FakeProvider("ds", reply=lambda m: "[PERSON_1] [PERSON_2] [PHONE_1] [PHONE_2]")
    messages = [
        ChatMessage("user", "Trần Văn Bình 0912345678"),
        ChatMessage("assistant", "vâng"),
        ChatMessage("user", "Nguyễn Thị Hoà 0987654321, Trần Văn Bình"),
    ]
    res = router(fake).complete("t", messages, {"PERSON": [NAME, "Trần Văn Bình"]})
    assert fake.received[0][2].content == "[PERSON_2] [PHONE_2], [PERSON_1]"
    assert res.text == "Trần Văn Bình Nguyễn Thị Hoà 0912345678 0987654321"


@pytest.mark.parametrize("size", [1, 2, 3, 7])
def test_name_token_split_across_stream_chunks(size: int) -> None:
    fake = FakeProvider("ds", reply=lambda m: "Chào [PERSON_1] nhé", chunk_size=size)
    events = list(router(fake).stream("t", [ChatMessage("user", f"tôi là {NAME}")], KNOWN))
    assert "".join(e.text for e in events if isinstance(e, StreamDelta)) == f"Chào {NAME} nhé"


def test_result_restores_tool_arguments_and_does_not_show_names_in_repr() -> None:
    call = ToolCall("c1", "book", json.dumps({"comment": "[PERSON_1] đau ngực"}))
    fake = FakeProvider("ds", tool_reply=lambda m: (call,))
    res = router(fake).complete("t", [ChatMessage("user", f"đặt cho {NAME}")], KNOWN, tools=[])
    assert res.restore(json.loads(res.tool_calls[0].arguments)["comment"]) == f"{NAME} đau ngực"
    assert NAME not in repr(res)
    assert RouterResult(True).restore("[PERSON_1]") == "[PERSON_1]"
