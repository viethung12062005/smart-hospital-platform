"""NFR-O4 / TC-SEC-11: logs must not contain PII and must carry a trace-id."""

import json
import logging

import pytest
from opentelemetry.sdk.trace import TracerProvider

from shp_platform.logging import PiiMaskingFormatter
from shp_platform.pii import mask_pii

TEXT = (
    "Patient born 12/03/1980, phone 0912 345 678, email an.nguyen@example.com, "
    "national id 001080012345, insurance card DN4790123456789, record id 550e8400-e29b-41d4-a716-446655440000."
)

SECRETS = [
    "0912 345 678",
    "an.nguyen@example.com",
    "001080012345",
    "DN4790123456789",
    "12/03/1980",
    "550e8400-e29b-41d4-a716-446655440000",
]


def test_mask_pii_removes_all_pattern_pii() -> None:
    out = mask_pii(TEXT)
    for secret in SECRETS:
        assert secret not in out, secret
    assert "[REDACTED]" in out


def test_mask_pii_leaves_ordinary_text_intact() -> None:
    text = "Appointment booked successfully, no sensitive data here."
    assert mask_pii(text) == text


def test_mask_pii_removes_bearer_tokens_and_bare_jwts() -> None:
    # synthetic token: header {"alg":"HS256"}, payload {"sub":"test"}, arbitrary signature
    jwt = "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiJ0ZXN0In0.c3ludGhldGljLXNpZw"
    out = mask_pii(f"Calling API with Authorization: Bearer abc.DEF-ghi_jkl+mno/pqr== and token={jwt} end")
    assert "abc.DEF-ghi_jkl" not in out
    assert jwt not in out
    assert out == "Calling API with Authorization: [REDACTED] and token=[REDACTED] end"
    assert mask_pii("retry with bearer tok123") == "retry with [REDACTED]"


def test_mask_pii_credential_patterns_stay_linear_on_long_input() -> None:
    import time

    adversarial = ["eyJ-" * 50_000, "a." * 50_000, "Bearer" + " " * 100_000 + "!", "Bearer a" * 50_000]
    for text in adversarial:
        started = time.perf_counter()
        mask_pii(text)
        assert time.perf_counter() - started < 2.0


def test_formatter_masks_pii_and_adds_trace_id() -> None:
    formatter = PiiMaskingFormatter("test")
    record = logging.LogRecord("shp.test", logging.INFO, __file__, 1, "email an.nguyen@example.com", (), None)
    out = formatter.format(record)
    assert "an.nguyen@example.com" not in out
    assert "[REDACTED]" in out
    data = json.loads(out)
    assert data["service"] == "test"
    assert data["traceId"] == "" or len(data["traceId"]) == 32


def test_access_and_exception_are_masked_json(
    monkeypatch: pytest.MonkeyPatch, capsys: pytest.CaptureFixture[str]
) -> None:
    from shp_platform.logging import configure_logging

    root = logging.getLogger()
    access = logging.getLogger("uvicorn.access")
    monkeypatch.setattr(root, "handlers", root.handlers[:])
    monkeypatch.setattr(root, "level", root.level)
    monkeypatch.setattr(access, "handlers", [logging.StreamHandler()])
    monkeypatch.setattr(access, "propagate", False)
    for name in ("uvicorn", "uvicorn.error"):
        logger = logging.getLogger(name)
        monkeypatch.setattr(logger, "handlers", logger.handlers[:])
        monkeypatch.setattr(logger, "propagate", logger.propagate)
    configure_logging(service="test")
    with TracerProvider().get_tracer("test").start_as_current_span("request") as span:
        try:
            raise ValueError("synthetic@example.com")
        except ValueError:
            access.exception("access synthetic@example.com")
    lines = capsys.readouterr().err.splitlines()
    assert len(lines) == 1
    record = json.loads(lines[0])
    assert {"timestamp", "level", "service", "logger", "message", "traceId", "spanId", "stackTrace"} <= record.keys()
    assert record["logger"] == "uvicorn.access"
    assert record["traceId"] == record["trace_id"] == f"{span.get_span_context().trace_id:032x}"
    assert record["spanId"] == f"{span.get_span_context().span_id:016x}"
    assert "synthetic@example.com" not in lines[0]
    assert "ValueError" in record["stackTrace"]


def test_line_separators_inside_a_message_are_escaped_in_the_json_line() -> None:
    # U+2028 and U+2029 are not line breaks for JSON, but str.splitlines() treats them as such: a log reader
    # must still see exactly one line per record, and decode the original message
    message = "first\u2028second\u2029third"
    formatter = PiiMaskingFormatter("test")
    record = logging.LogRecord("shp.test", logging.INFO, __file__, 1, message, (), None)
    out = formatter.format(record)
    assert len(out.splitlines()) == 1
    assert json.loads(out)["message"] == message
