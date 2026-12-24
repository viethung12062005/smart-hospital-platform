"""AIP-15: a booking turn reads the hospital clock once; the helpers take the day or the instant it passes down."""

from datetime import date, datetime
from types import SimpleNamespace
from typing import Any
from zoneinfo import ZoneInfo

import pytest

from shp_ai.booking import service
from shp_ai.booking.tools import SEARCH_SLOTS

FIXED = datetime(2026, 12, 7, 10, 0, tzinfo=ZoneInfo("Asia/Ho_Chi_Minh"))


@pytest.fixture
def clock_reads(monkeypatch: pytest.MonkeyPatch) -> list[datetime]:
    reads: list[datetime] = []

    def clock() -> datetime:
        reads.append(FIXED)
        return FIXED

    monkeypatch.setattr(service, "hospital_now", clock)
    return reads


def test_normalize_uses_the_day_it_is_given_without_reading_the_clock(clock_reads: list[datetime]) -> None:
    service._normalize_llm_tool_args(
        SEARCH_SLOTS,
        {"specialty": "cardiology", "from": "2026-12-25", "to": "2026-12-25"},
        "Đặt lịch khám tim mạch ngày 25/12",
        requested=date(2026, 12, 25),
        today=date(2026, 12, 7),
    )
    assert clock_reads == []


def test_cancel_resolution_uses_the_instant_it_is_given(clock_reads: list[datetime]) -> None:
    scheduling: Any = SimpleNamespace(my_appointments=lambda patient_id: [], responses=[])
    service._resolve_cancel_outcome(scheduling, "patient-1", "Hủy lịch ngày 25/12", now=FIXED)
    assert clock_reads == []
