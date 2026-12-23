"""PY-06: the PII scrubber against the shapes the synthetic-data spec guarantees (docs/00-synthetic-data.md §3).

The audit found the scrubber covered by a single hand-written sentence. These cases use the exact fake formats the
generators emit (phone range 09000xxxxx, `.test` email, CCCD starting 000, BHYT `TEST` prefix, `(giả)` address), so a
regression in either the generator or the scrubber shows up here.
"""

import pytest

from shp_platform.pii import Redaction, contains_pii, mask_pii, redact

# One realistic free-text note carrying every fake field the generators produce.
NOTE = (
    "Bệnh nhân Nguyễn Văn An (test), SĐT +84900012345, email an.nguyen@example.test, "
    "CCCD 000123456789, BHYT TEST12345678901, địa chỉ (giả) Phường Bến Nghé, Quận 1. "
    "Khám ngày 2026-11-20, mã hồ sơ 0192f8a4-6c1e-7b2a-9f00-1a2b3c4d5e01."
)

KNOWN = {
    "PERSON": ["Nguyễn Văn An (test)"],
    "ADDRESS": ["(giả) Phường Bến Nghé, Quận 1"],
}


def test_every_fake_field_shape_is_removed() -> None:
    out = redact(NOTE, KNOWN).text
    for leaked in [
        "+84900012345",
        "an.nguyen@example.test",
        "000123456789",
        "TEST12345678901",
        "2026-11-20",
        "0192f8a4-6c1e-7b2a-9f00-1a2b3c4d5e01",
        "Nguyễn Văn An",
        "Phường Bến Nghé",
    ]:
        assert leaked not in out, f"{leaked!r} survived redaction: {out}"


def test_tokens_are_stable_and_restorable() -> None:
    first = redact(NOTE, KNOWN)
    second = redact(NOTE, KNOWN)
    assert first.text == second.text
    assert first.restore(first.text) == NOTE


def test_fake_values_produce_the_expected_token_kinds() -> None:
    out = redact(NOTE, KNOWN).text
    for kind in ("PERSON", "ADDRESS", "EMAIL", "PHONE", "NATIONAL_ID", "INSURANCE", "DATE", "ID"):
        assert f"[{kind}_" in out, f"{kind} token missing: {out}"


def test_the_fake_phone_range_is_matched() -> None:
    for phone in ["0900000000", "0900049999", "+84900000001", "0900 000 001"]:
        assert "[PHONE_" in redact(f"gọi {phone}").text, phone


def test_ordinary_clinical_numbers_are_not_treated_as_pii() -> None:
    # Blood pressure, temperature, weight and a dosage must survive: over-redaction hides clinical content.
    text = "Huyết áp 120/80, nhiệt độ 37.2 độ, nặng 65 kg, uống 2 viên mỗi ngày trong 7 ngày."
    assert redact(text).text == text


def test_the_same_value_keeps_the_same_token_across_a_note() -> None:
    r = redact("SĐT 0900012345, gọi lại 0900012345", {})
    assert r.text.count("[PHONE_1]") == 2
    assert "[PHONE_2]" not in r.text


def test_known_values_shorter_than_two_characters_are_ignored() -> None:
    r = redact("A và B", {"PERSON": ["A"]})
    assert r.text == "A và B"


def test_reverse_map_never_appears_in_repr() -> None:
    r = redact(NOTE, KNOWN)
    assert "Nguyễn Văn An" not in repr(r)
    assert isinstance(r, Redaction)


def test_restore_leaves_tokens_the_model_invented_alone() -> None:
    r = redact("gọi 0900012345", {})
    assert r.restore("[PHONE_1] và [PHONE_9]") == "0900012345 và [PHONE_9]"


@pytest.mark.parametrize(
    ("text", "expected"),
    [
        ("email x@example.test", True),
        ("CCCD 000123456789", True),
        ("mã 0192f8a4-6c1e-7b2a-9f00-1a2b3c4d5e01", True),
        ("không có gì nhạy cảm ở đây", False),
        ("huyết áp 120/80", False),
    ],
)
def test_contains_pii_matches_the_same_rules(text: str, expected: bool) -> None:
    assert contains_pii(text) is expected


def test_mask_pii_removes_the_values_it_claims() -> None:
    masked = mask_pii(NOTE)
    assert "an.nguyen@example.test" not in masked
    assert "000123456789" not in masked
    assert "+84900012345" not in masked


@pytest.mark.parametrize(
    "number",
    [
        "079 085 001 234",
        "0790.8500.1234",
        "0790-8500-1234",
        "079.085.001.234",
        "1234 5678 9012",
        "120 130 140 150",
        "2100 1500 1800",
    ],
)
def test_national_id_written_in_groups_is_masked(number: str) -> None:
    # CCCD (12 digits) as people write them; same cases as the Java PiiMaskingConverterTest. Any first digit is
    # matched in 4-4-4 and 3-3-3-3 (see the comment on NATIONAL_ID in shp_platform/pii.py).
    assert mask_pii(f"national id {number} end") == "national id [REDACTED] end"


@pytest.mark.parametrize(
    "text",
    [
        "120 130 140",
        "123.456.789 đ",
        "100.000.000 VND",
        "100 000 000",
        "150.000.000 đ",
        # the 3-3-3 CMND form is not matched in either language (same rule as the Java converter)
        "012 345 678",
    ],
)
def test_three_group_clinical_numbers_stay_readable(text: str) -> None:
    # a 3-3-3 reading or amount in clinical text must reach the LLM readable
    sentence = f"kết quả {text} ghi nhận"
    assert mask_pii(sentence) == sentence
    assert redact(sentence).text == sentence


def test_numbers_that_are_not_identifiers_stay_readable() -> None:
    # timestamps, durations, epoch values, trace and span ids, vitals and grouped numbers that are not an ID;
    # same negatives as the Java PiiMaskingConverterTest
    for text in [
        "started at 10:30:15.123, took 1234 ms",
        "duration 123.456 ms, 12.5 s",
        "epoch 1763630415123 and 1763630415",
        "trace 4bf92f3577b34da6a3ce929d0e0e4736 span 00f067aa0ba902b7",
        "card 1234 5678 9012 3456 is not an ID",
        "huyết áp 120/80 mmHg, nhiệt độ 37.2 độ",
        "tổng 1.234.567 đ, mã 12 34 56",
    ]:
        assert mask_pii(text) == text, text


@pytest.mark.parametrize(
    "address",
    [
        "o'brien@example.org",
        "user%tag@example.org",
        "nguyễn@example.vn",
        "nguyễn.văn@ví-dụ.vn",
    ],
)
def test_whole_email_local_part_is_masked(address: str) -> None:
    assert mask_pii(f"mail {address} now") == "mail [REDACTED] now"
    assert "@" not in redact(f"mail {address} now").text


@pytest.mark.parametrize(
    ("text", "expected"),
    [
        ("mail x@y.com- now", "mail [REDACTED]- now"),
        ("mail a@b.cd- ok", "mail [REDACTED]- ok"),
        ("mail x@y.com. now", "mail [REDACTED]. now"),
        ("mail x@my-host.com now", "mail [REDACTED] now"),
        ("mail x@y.com, now", "mail [REDACTED], now"),
    ],
)
def test_email_domain_ends_at_a_word_character(text: str, expected: str) -> None:
    # a dash or dot after the domain is punctuation, not part of the address
    assert mask_pii(text) == expected


def test_email_pattern_stays_linear_on_long_domain() -> None:
    import time

    text = "x@" + "a.b." * 100_000
    started = time.perf_counter()
    assert mask_pii(text).startswith("[REDACTED]")
    assert time.perf_counter() - started < 2.0


def test_email_pattern_stays_linear_without_at_sign() -> None:
    # Growth, measured: with the lookbehind this input takes about 20 ms at 50_000 repeats (linear). Without it
    # every start position rescans the whole run, x4 per doubling: 5.2 s at 30_000 repeats, about 14 s at
    # 50_000. So the 2 s limit is about 100x above the linear time and about 7x below the quadratic one.
    import time

    text = "a." * 50_000
    started = time.perf_counter()
    assert mask_pii(text) == text
    assert time.perf_counter() - started < 2.0
