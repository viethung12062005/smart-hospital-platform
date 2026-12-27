"""Tool results sent to an external model: string values are masked, ids and the JSON shape stay."""

import json
import time
from collections.abc import Sequence

import pytest

from shp_platform.llm import ChainStep, ChatMessage, FakeProvider, Router, StreamDelta, TaskConfig, ToolCall
from shp_platform.pii import Redactor

TASKS = {"booking-agent": TaskConfig(chain=[ChainStep("deepseek", "deepseek-chat")], final_fallback="booking-form")}
NAME = "Nguyễn Thị Hoà"
PHONE = "0912345678"
KNOWN = {"PERSON": [NAME]}
KEPT: dict[str, object] = {
    "appointmentId": "33333333-3333-4333-8333-333333333333",
    "patient": "Patient/123456789",
    "subject": "urn:uuid:44444444-4444-4444-8444-444444444444",
    "day": "2026-01-05",
    "start": "2026-01-05T09:00:00.123456789+07:00",
    "count": 912345678,
    "ratio": 1.5,
    "active": True,
    "none": None,
}


def history(tool_content: str) -> list[ChatMessage]:
    return [
        ChatMessage("user", f"Tôi là {NAME}, lịch của tôi?"),
        ChatMessage("assistant", "", tool_calls=(ToolCall("c1", "list_my_appointments", "{}"),)),
        ChatMessage("tool", tool_content, tool_call_id="c1"),
    ]


def test_tool_result_masks_string_values_and_keeps_everything_else() -> None:
    payload = {**KEPT, "items": [{"note": f"{NAME} gọi {PHONE}"}], PHONE: "key"}
    ds = FakeProvider("deepseek", reply=lambda msgs: "Số [PHONE_1] của [PERSON_1]")
    result = Router([ds], TASKS).complete("booking-agent", history(json.dumps(payload, ensure_ascii=False)), KNOWN)
    user, _, tool = ds.received[0]
    sent = json.loads(tool.content)
    assert user.content == "Tôi là [PERSON_1], lịch của tôi?"
    assert sent["items"] == [{"note": "[PERSON_1] gọi [PHONE_1]"}]  # same value, same placeholder as the user's
    assert {k: sent[k] for k in KEPT} == KEPT
    assert sent[PHONE] == "key"  # keys are the backend's field names, never rewritten
    assert tool.tool_call_id == "c1"
    assert result.text == f"Số {PHONE} của {NAME}"
    assert result.restore('{"comment": "[PERSON_1] [PHONE_1]"}', json_text=True) == json.dumps(
        {"comment": f"{NAME} {PHONE}"}, ensure_ascii=False
    )


def test_tool_call_arguments_with_a_placeholder_from_a_tool_result_are_restored() -> None:
    call = ToolCall("c2", "propose_booking", '{"comment": "gọi [PHONE_1]"}')
    ds = FakeProvider("deepseek", tool_reply=lambda msgs: (call,))
    result = Router([ds], TASKS).complete("booking-agent", history(json.dumps({"phone": PHONE})), KNOWN)
    assert PHONE not in ds.received[0][2].content
    assert result.restore(result.tool_calls[0].arguments, json_text=True) == f'{{"comment": "gọi {PHONE}"}}'


@pytest.mark.parametrize("chunk_size", [1, 4, 9])
def test_stream_restores_a_value_that_came_from_a_tool_result(chunk_size: int) -> None:
    ds = FakeProvider("deepseek", reply=lambda msgs: "Gọi [PHONE_1] nhé [PERSON_1].", chunk_size=chunk_size)
    events = Router([ds], TASKS).stream("booking-agent", history(json.dumps({"phone": PHONE})), KNOWN)
    text = "".join(e.text for e in events if isinstance(e, StreamDelta))
    assert PHONE not in ds.received[0][2].content
    assert text == f"Gọi {PHONE} nhé {NAME}."


def test_tool_result_that_is_not_json_is_masked_as_text_and_keeps_record_ids() -> None:
    content = f"{NAME} {PHONE} lịch {KEPT['appointmentId']}"
    seen: list[ChatMessage] = []

    def capture(msgs: Sequence[ChatMessage]) -> str:
        seen.extend(msgs)
        return "[PERSON_1] [PHONE_1]"

    result = Router([FakeProvider("deepseek", reply=capture)], TASKS).complete("booking-agent", history(content), KNOWN)
    assert seen[2].content == f"[PERSON_1] [PHONE_1] lịch {KEPT['appointmentId']}"
    assert result.text == f"{NAME} {PHONE}"


def test_tool_result_with_nothing_to_mask_is_sent_byte_identical() -> None:
    content = '{"slots":[ {"slotId": "33333333-3333-4333-8333-333333333333", "doctor": "BS. L\\u00ea Minh"} ]}'
    ds = FakeProvider("deepseek")
    Router([ds], TASKS).complete("booking-agent", history(content), KNOWN)
    assert ds.received[0][2].content == content


@pytest.mark.parametrize("key", ["birthDate", "birth_date", "dob", "dateOfBirth", "ngaySinh"])
@pytest.mark.parametrize("born", ["1990-03-05", "05/03/1990", "5 tháng 3 năm 1990"])
def test_a_birth_date_field_is_masked_and_restored(key: str, born: str) -> None:
    ds = FakeProvider("deepseek", reply=lambda msgs: msgs[-1].content)
    content = json.dumps({"patient": [{key: born}]}, ensure_ascii=False)
    result = Router([ds], TASKS).complete("booking-agent", history(content), KNOWN)
    assert born not in ds.received[0][2].content and "[DATE_1]" in ds.received[0][2].content
    assert result.text == content


@pytest.mark.parametrize("born", ["1990-03-05", "05/03/1990"])
def test_a_known_birth_date_is_masked_under_any_field(born: str) -> None:
    ds = FakeProvider("deepseek")
    content = json.dumps({"start": born, "note": f"sinh {born}"})
    Router([ds], TASKS).complete("booking-agent", history(content), {"BIRTH_DATE": [born]})
    assert born not in ds.received[0][2].content


def test_dates_stay_in_a_tool_result_but_not_in_its_error_text_or_the_users_message() -> None:
    ds = FakeProvider("deepseek")
    content = json.dumps({"when": "05/01/2026 lúc 09:00", "error": "not on 05/01/2026"}, ensure_ascii=False)
    messages = [ChatMessage("user", "khám ngày 05/01/2026"), ChatMessage("tool", content, tool_call_id="c1")]
    Router([ds], TASKS).complete("booking-agent", messages, KNOWN)
    user, tool = ds.received[0]
    assert user.content == "khám ngày [DATE_1]"
    assert json.loads(tool.content) == {"when": "05/01/2026 lúc 09:00", "error": "not on [DATE_1]"}


def test_a_tool_result_that_is_not_json_has_its_dates_masked() -> None:
    ds = FakeProvider("deepseek")
    Router([ds], TASKS).complete("booking-agent", history("hẹn 05/01/2026 và 2026-01-05"), KNOWN)
    assert ds.received[0][2].content == "hẹn [DATE_1] và [DATE_2]"


def masked(content: str) -> str:
    ds = FakeProvider("deepseek")
    Router([ds], TASKS).complete("booking-agent", history(content), KNOWN)
    sent = ds.received[0][2].content
    sent.encode()  # whatever goes out can be encoded
    return sent


def test_only_a_fhir_reference_without_a_known_name_is_left_alone() -> None:
    values = {
        "a": f"SDT/{PHONE}",
        "b": "CCCD/079090001234",
        "c": "BN/Nguyen-Thi-Hoa",
        "d": "Patient/Nguyen-Thi-Hoa",
    }
    assert json.loads(masked(json.dumps(values))) == {
        "a": "SDT/[PHONE_1]",
        "b": "CCCD/[NATIONAL_ID_1]",
        "c": "BN/[PERSON_2]",
        "d": "Patient/[PERSON_2]",
    }


def test_a_versioned_reference_is_left_alone() -> None:
    content = json.dumps({"ref": "Patient/123456789/_history/2"})
    assert masked(content) == content


def test_every_duplicate_key_is_masked() -> None:
    assert masked(f'{{"phone": "{PHONE}", "phone": "none"}}') == '{"phone": "[PHONE_1]", "phone": "none"}'
    assert masked(f'{{"id": "1", "id": "2", "p": "{PHONE}"}}') == '{"id": "1", "id": "2", "p": "[PHONE_1]"}'


def test_only_the_masked_strings_change() -> None:
    rest = r'{"ratio":1.50,  "big": 9007199254740993.0, "huge": 1e500, "doc": "L\u00ea \"Minh\"", "s": "\ud800",'
    assert masked(f'{rest}\n "p": "{PHONE}"}}') == f'{rest}\n "p": "[PHONE_1]"}}'


def test_a_lone_surrogate_never_leaves_unencodable() -> None:
    for content in (f'{{"a": "\ud800", "p": "\ud800 {PHONE}"}}', f"\ud800 {PHONE}"):
        assert PHONE not in masked(content)


@pytest.mark.parametrize(
    "content",
    ["[" * 100_000 + f'"{PHONE}"' + "]" * 100_000, f'{{"n": {"7" * 5000}, "p": "{PHONE}"}}'],
    ids=["deep-nesting", "long-integer"],
)
def test_json_the_parser_refuses_is_masked_as_text(content: str) -> None:
    assert masked(content) == content.replace(PHONE, "[PHONE_1]")


@pytest.mark.parametrize("key", ["date_of_birth", "ngay_sinh"])
def test_snake_case_birth_date_fields_are_masked(key: str) -> None:
    assert masked(json.dumps({key: "1990-03-05"})) == json.dumps({key: "[DATE_1]"})


def test_dates_nested_in_a_birth_date_or_error_field_are_masked() -> None:
    payload = {
        "birthDate": ["1990-03-05", {"value": "05/03/1990"}],
        "error": {"message": ["not on 05/01/2026"]},
        "when": "05/01/2026",
    }
    assert json.loads(masked(json.dumps(payload))) == {
        "birthDate": ["[DATE_1]", {"value": "[DATE_2]"}],
        "error": {"message": ["not on [DATE_3]"]},
        "when": "05/01/2026",
    }


def test_a_very_long_integer_does_not_switch_off_the_field_rules() -> None:
    rest = f'"n": {"7" * 5000}, "count": 912345678, "start": "2026-01-05"'
    content = f'{{{rest}, "p": "\\u0030912345678", "birthDate": "5 tháng 3 năm 1990"}}'
    assert masked(content) == f'{{{rest}, "p": "[PHONE_1]", "birthDate": "[DATE_1]"}}'


def test_a_number_in_a_personal_data_field_is_replaced_by_a_string_placeholder() -> None:
    payload = {
        "phone": 84912345678,
        "telecom": [{"value": 912345679, "rank": 1}],
        "cccd": 123456789012,
        "nationalId": [123456789],
        "insuranceNumber": 4012345678901,
        "birthDate": 19900305,
        "count": 912345678,
    }
    assert json.loads(masked(json.dumps(payload))) == {
        "phone": "[PHONE_1]",
        "telecom": [{"value": "[PHONE_2]", "rank": 1}],
        "cccd": "[NATIONAL_ID_1]",
        "nationalId": ["[NATIONAL_ID_2]"],
        "insuranceNumber": "[INSURANCE_1]",
        "birthDate": "[DATE_1]",
        "count": 912345678,
    }


def test_a_date_followed_by_a_time_is_masked_in_error_and_birth_date_fields() -> None:
    payload = {"error": {"message": "bad birthDate 1990-03-05T00:00:00Z"}, "birthDate": "1991-03-05T00:00:00Z"}
    assert json.loads(masked(json.dumps(payload))) == {
        "error": {"message": "bad birthDate [DATE_1]T00:00:00Z"},
        "birthDate": "[DATE_2]",
    }


def test_a_timestamp_with_a_space_and_nine_fraction_digits_stays() -> None:
    content = json.dumps({"start": "2026-01-05 09:00:00.123456789+07:00"})
    assert masked(content) == content


@pytest.mark.parametrize(
    "address",
    [
        "55555555-5555-4555-8555-555555555555@example.com",
        "hoa.55555555-5555-4555-8555-555555555555@example.com",
        "55555555-5555-4555-8555-555555555555.hoa@example.com",
    ],
)
def test_a_uuid_inside_an_email_address_is_not_protected(address: str) -> None:
    content = json.dumps({"note": f"{address} {KEPT['appointmentId']}"})
    assert masked(content) == json.dumps({"note": f"[EMAIL_1] {KEPT['appointmentId']}"})


def test_a_timestamp_with_a_zone_without_a_colon_stays() -> None:
    content = json.dumps({"start": "2026-01-05T09:00:00.123456789+0700"})
    assert masked(content) == content


@pytest.mark.parametrize("number", ["-84912345678", "84912345678.5", "8.4912345678e10"])
def test_a_signed_fraction_or_exponent_phone_number_stays_valid_json_and_is_restored(number: str) -> None:
    call = ToolCall("c2", "propose_booking", '{"comment": "gọi [PHONE_1]"}')
    ds = FakeProvider("deepseek", tool_reply=lambda msgs: (call,))
    result = Router([ds], TASKS).complete("booking-agent", history(f'{{"phone": {number}}}'), KNOWN)
    assert json.loads(ds.received[0][2].content) == {"phone": "[PHONE_1]"}
    assert json.loads(result.restore(result.tool_calls[0].arguments, json_text=True)) == {"comment": f"gọi {number}"}


@pytest.mark.parametrize(
    ("note", "kept"),
    [
        ("2026-01-05T09:00:00.091234-5678", "091234-5678"),
        ("0912-34-56 78:90+0700", "0912-34-56 78"),
        ("2026-99-99T99:99:99.079090123+0700", "079090123"),
    ],
)
def test_a_string_that_only_looks_like_a_time_is_masked(note: str, kept: str) -> None:
    assert kept not in masked(json.dumps({"note": note}))


@pytest.mark.parametrize(
    "note",
    [
        "{id}@",
        "{id}.",
        "{id},",
        "{id}@hoa@example.com",
        "{id} hoa@example.com",
        "hoa@example.com,{id}",
    ],
)
def test_a_uuid_next_to_punctuation_or_an_address_stays(note: str) -> None:
    content = json.dumps({"note": note.format(id=KEPT["appointmentId"])})
    expected = content.replace("hoa@example.com", "[EMAIL_1]")
    assert masked(content) == expected
    assert Redactor().redact_json(content).text == expected


def test_masking_stays_linear_with_many_addresses_and_record_ids() -> None:
    text = " ".join(["a@example.com"] * 10_000 + [str(KEPT["appointmentId"])] * 10_000)
    started = time.perf_counter()
    assert Redactor().redact_tool_result(text).text.startswith("[EMAIL_1] ")
    assert time.perf_counter() - started < 2.0


UUID_A, UUID_B = "55555555-5555-4555-8555-555555555555", "66666666-6666-4666-8666-666666666666"


def both(note: str) -> tuple[str, str]:
    """`note` masked as a tool result and as tool call arguments."""
    content = json.dumps({"note": note})
    return json.loads(masked(content))["note"], json.loads(Redactor().redact_json(content).text)["note"]


@pytest.mark.parametrize(
    ("note", "expected"),
    [
        (f"hoa@example.com...{UUID_A}@example.com", "[EMAIL_1]...[ID_1]@example.com"),
        (f"hoa@example.com+{UUID_A}@example.com", "[EMAIL_1]+[ID_1]@example.com"),
        # a leading quote may belong to an address
        (f"'hoa@example.com'-'{UUID_A}@example.com'", "[EMAIL_1]'-'[ID_1]@example.com'"),
    ],
)
def test_a_uuid_address_directly_behind_another_address_is_masked(note: str, expected: str) -> None:
    assert both(note) == (expected, expected)


@pytest.mark.parametrize(
    ("note", "expected"),
    [
        (f"{UUID_A}.{UUID_B}@example.com {UUID_A}", f"[EMAIL_1] {UUID_A}"),
        (f"{UUID_A}.{UUID_B}.hoa@example.com {UUID_A}", f"[EMAIL_1] {UUID_A}"),
        (f"hoa@example.com+{UUID_A}@hoa.nguyen@example.com", f"[EMAIL_1]+{UUID_A}@[EMAIL_2]"),
        (f"hoa@{UUID_A}.example.com {UUID_B}", f"[EMAIL_1] {UUID_B}"),
        (f"{UUID_A}@hoa.nguyen@example.com", "[EMAIL_1]@example.com"),  # the UUID and "hoa.nguyen" read as an address
    ],
)
def test_uuids_in_and_around_one_address(note: str, expected: str) -> None:
    assert both(note) == (expected, expected)


@pytest.mark.parametrize("value", ["2026-02-29T09:00:00.079090123+07:00", "2026-01-05T24:00:00.079090123+07:00"])
def test_a_time_of_the_right_shape_that_does_not_exist_is_masked(value: str) -> None:
    assert "079090123" not in masked(json.dumps({"note": value}))


def test_masking_stays_linear_with_addresses_and_record_ids_interleaved() -> None:
    text = " ".join([f"a@example.com {UUID_A}"] * 10_000)
    started = time.perf_counter()
    assert Redactor().redact_tool_result(text).text == " ".join([f"[EMAIL_1] {UUID_A}"] * 10_000)
    assert time.perf_counter() - started < 2.0
