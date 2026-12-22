"""Known person names in outgoing LLM text: Vietnamese spelling variants, whole-name matching, lossless restore, one
numbering for all messages of a call."""

import json
import unicodedata

import pytest

from shp_platform.llm import ChatMessage, FakeProvider, ToolCall
from shp_platform.llm.router import ChainStep, Router, RouterResult, StreamDelta, TaskConfig
from shp_platform.pii import Redactor, redact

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
        "Nguyễn \t   Thị\n\n      Hoà",  # wide gaps from OCR or a line wrap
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


# ---- review findings of the name masking ---------------------------------------------------------------------------


@pytest.mark.parametrize("written", ["Nguyễn  Thị\nHoà", "Nguyễn\tThị Hoà", "Nguyễn\r\nThị Hoà"])
@pytest.mark.parametrize("size", [1, 5, 1000])
def test_a_wrapped_name_restored_into_a_json_reply_keeps_it_valid(written: str, size: int) -> None:
    fake = FakeProvider("ds", reply=lambda m: '{"answer": "Chào [PERSON_1] nhé"}', chunk_size=size)
    messages = [ChatMessage("user", f"tôi là {written}")]
    want = {"answer": f"Chào {written} nhé"}
    assert json.loads(router(fake).complete("t", messages, KNOWN, json_reply=True).text) == want
    stream = router(fake).stream("t", messages, KNOWN, json_reply=True)
    assert json.loads("".join(e.text for e in stream if isinstance(e, StreamDelta))) == want
    assert json.loads(stream.result.text) == want


def test_quotes_and_backslashes_in_a_known_value_do_not_break_a_json_reply() -> None:
    address = 'Số 1 "Nhà \\ Vườn"'
    fake = FakeProvider("ds", reply=lambda m: '{"answer": "[ADDRESS_1]"}')
    res = router(fake).complete("t", [ChatMessage("user", address)], {"ADDRESS": [address]}, json_reply=True)
    assert json.loads(res.text) == {"answer": address}


@pytest.mark.parametrize(
    ("name", "written"),
    [
        ("Đỗ Bình", "Đo Binh"),
        ("Đỗ Bình", "Dỗ Bình"),
        ("Đức Anh", "Đuc Anh"),
        ("Đức Anh", "Dức Anh"),
        ("Đức Anh", "đức anh"),
        ("Đức Anh", "ĐUC ANH"),
        ("Hoà", "Hòa"),
        ("Hòa", "Hoà"),
        ("Hoà", unicodedata.normalize("NFD", "Hòa")),
    ],
)
def test_partly_accented_and_tone_position_variants_of_short_names(name: str, written: str) -> None:
    r = redact(f"gặp {written} hôm nay", {"PERSON": [name]})
    assert r.text == "gặp [PERSON_1] hôm nay"
    assert r.restore(r.text) == f"gặp {written} hôm nay"


@pytest.mark.parametrize(
    ("name", "text"),
    [
        ("Đỗ Bình", "kết quả đo bình thường. Đo bình thường, nồng độ bình thường"),
        ("Đỗ An", "đo an toàn"),
        ("Hoà", "hòa tan thuốc, trung hoà, Hoa, Hoá"),
    ],
)
def test_short_name_variants_do_not_hit_medical_text(name: str, text: str) -> None:
    assert redact(text, {"PERSON": [name]}).text == text


@pytest.mark.parametrize(
    ("name", "written"),
    [("O'Brien", "O&#x27;Brien"), ("Đỗ Bình", "Đỗ&#x27;Bình")],
)
def test_html_escaped_apostrophe_in_a_short_name(name: str, written: str) -> None:
    r = redact(f'title="BS {written}"', {"PERSON": [name]})
    assert r.text == 'title="BS [PERSON_1]"'
    assert r.restore(r.text) == f'title="BS {written}"'


def test_a_literal_placeholder_is_never_replaced_by_a_value() -> None:
    text = f"Tôi là [PERSON_1], [PHONE_1] và tên thật là {NAME}, 0912345678"
    r = redact(text, KNOWN)
    assert r.text == "Tôi là [PERSON_1], [PHONE_1] và tên thật là [PERSON_2], [PHONE_2]"
    assert r.restore(r.text) == text


@pytest.mark.parametrize("role", ["system", "user", "assistant", "tool"])
@pytest.mark.parametrize("literal_first", [True, False])
def test_a_literal_placeholder_in_any_message_of_the_call_is_kept(role: str, literal_first: bool) -> None:
    literal = ChatMessage(role, "mẫu ghi [PERSON_1]")  # type: ignore[arg-type]
    name = ChatMessage("user", f"tôi là {NAME}")
    fake = FakeProvider("ds", reply=lambda m: "[PERSON_1] và [PERSON_2]")
    messages = [literal, name] if literal_first else [name, literal]
    want = f"[PERSON_1] và {NAME}"
    assert router(fake).complete("t", messages, KNOWN).text == want
    assert "".join(e.text for e in router(fake).stream("t", messages, KNOWN) if isinstance(e, StreamDelta)) == want


def test_reserved_placeholders_are_skipped() -> None:
    redactor = Redactor(KNOWN)
    redactor.reserve("[PERSON_1] [PERSON_2]")
    assert redactor.redact(NAME).text == "[PERSON_3]"


UUID_ARG = "00000000-0000-4000-8000-000000000001"  # the last group alone looks like a 12-digit national ID


def test_tool_call_arguments_are_redacted_for_an_external_provider() -> None:
    args = {
        "slotId": UUID_ARG,
        "comment": f"{NAME}, 0912345678, lịch {UUID_ARG}",
        "nested": [{"who": "Nguyễn\nThị Hoà"}],
        "count": 3,
    }
    escaped = json.dumps(args)  # ensure_ascii: the name is only visible after decoding
    assert NAME not in escaped
    call = ToolCall("call-0912345678", "book", escaped)
    messages = [
        ChatMessage("user", f"đặt cho {NAME}"),
        ChatMessage("assistant", "", tool_calls=(call,)),
        ChatMessage("tool", "{}", tool_call_id=call.id),
    ]
    fake = FakeProvider("ds", reply=lambda m: "[PERSON_1] [PERSON_2] [PHONE_1]")
    res = router(fake).complete("t", messages, KNOWN)
    sent = fake.received[0][1].tool_calls
    assert sent is not None and (sent[0].id, sent[0].name) == (call.id, "book")
    assert json.loads(sent[0].arguments) == {
        "slotId": UUID_ARG,
        "comment": f"[PERSON_1], [PHONE_1], lịch {UUID_ARG}",
        "nested": [{"who": "[PERSON_2]"}],
        "count": 3,
    }
    assert res.text == f"{NAME} Nguyễn\nThị Hoà 0912345678"
    assert messages[1].tool_calls == (call,)  # the caller's message is not changed


def test_tool_call_arguments_that_are_not_json_are_redacted_as_text() -> None:
    call = ToolCall("c1", "book", f'{{"comment": "{NAME}')
    fake = FakeProvider("ds")
    router(fake).complete("t", [ChatMessage("assistant", "", tool_calls=(call,)), ChatMessage("user", "x")], KNOWN)
    sent = fake.received[0][0].tool_calls
    assert sent is not None and sent[0].arguments == '{"comment": "[PERSON_1]'


def test_an_internal_provider_without_redaction_gets_the_arguments_as_they_are() -> None:
    call = ToolCall("c1", "book", json.dumps({"comment": NAME}))
    fake = FakeProvider("local", external=False)
    r = Router([fake], {"t": TaskConfig([ChainStep("local", "m", redact_pii=False)], "none")})
    r.complete("t", [ChatMessage("assistant", "", tool_calls=(call,)), ChatMessage("user", "x")], KNOWN)
    assert fake.received[0][0].tool_calls == (call,)


def test_a_streamed_result_can_restore_like_a_complete_one() -> None:
    stream = router(FakeProvider("ds")).stream("t", [ChatMessage("user", NAME)], KNOWN)
    list(stream)
    assert stream.result.restore("[PERSON_1]") == NAME


def test_result_restores_a_whole_json_text() -> None:
    call = ToolCall("c1", "book", json.dumps({"comment": "[PERSON_1] đau ngực"}, ensure_ascii=False))
    fake = FakeProvider("ds", tool_reply=lambda m: (call,))
    res = router(fake).complete("t", [ChatMessage("user", "Nguyễn Thị\nHoà")], KNOWN, tools=[])
    assert json.loads(res.restore(res.tool_calls[0].arguments, json_text=True)) == {
        "comment": "Nguyễn Thị\nHoà đau ngực"
    }


def test_wide_gaps_are_allowed_in_a_name_of_two_syllables() -> None:
    r = redact("Bệnh nhân Đỗ      Bình, đau ngực", {"PERSON": ["Đỗ Bình"]})
    assert r.text == "Bệnh nhân [PERSON_1], đau ngực"
    assert r.restore(r.text) == "Bệnh nhân Đỗ      Bình, đau ngực"
