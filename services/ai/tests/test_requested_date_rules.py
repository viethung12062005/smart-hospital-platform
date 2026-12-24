"""One table for the visit-day rules: every sentence quoted in the review of AIP-15 plus its near neighbours.

Each row names only the outcomes it checks. `answering=True` means the previous assistant turn asked for a date.
"""

from collections.abc import Callable
from datetime import date
from typing import Any

import pytest

from shp_ai.booking import requested_date as rd

D = date(2026, 12, 7)  # today in the review's probes
Y = date(2027, 12, 20)  # a day before a leap year, for the 29/02 rollover

_OUTCOME_FNS: dict[str, Callable[..., Any]] = {
    "requested": rd.requested_date,
    "conflicts": rd.conflicting_dates,
    "unusable": rd.unusable_date,
    "named": rd.named_day,
    "clash": lambda message, today, **_: rd.weekday_clash(message, today),
}


def _outcome(message: str, today: date, answering: bool, keys: set[str]) -> dict[str, Any]:
    """Only the outcomes the row names; `answering` is passed only when it is True."""
    extra = {"answering": True} if answering else {}
    result: dict[str, Any] = {}
    for key in keys:
        fn = _OUTCOME_FNS[key]
        if key == "named":
            result[key] = fn(message, today)
        elif key == "clash":
            result[key] = fn(message, today)
        else:
            result[key] = fn(message, today, **extra)
    return result


NONE = {"requested": None, "unusable": None}

ROWS: list[tuple[str, date, bool, dict[str, Any]]] = [
    # Review 1: a birth date, a question or a clause after "nhưng" must not refuse or hide a valid booking.
    ("01/01/1990", D, False, NONE),
    ("Ngày 15/05/1990", D, False, NONE),
    ("Tôi chỉ hỏi thôi, 01/11/2026", D, False, NONE),
    ("Ngày sinh của tôi là gì? 15/05/1990", D, False, NONE),
    ("Tôi đã khám hôm trước nhưng 01/11/2026 bác sĩ nghỉ", D, False, NONE),
    (
        "Đặt lịch khám tim mạch ngày 25/12/2026. 15/05/1990",
        D,
        False,
        {"requested": date(2026, 12, 25), "unusable": None},
    ),
    (
        "Ngày sinh.\n15/05/1990\nĐặt lịch khám tim mạch ngày 25/12/2026",
        D,
        False,
        {"requested": date(2026, 12, 25), "unusable": None},
    ),
    (
        "Đặt lịch khám ngày 25/12/2026, nhưng 05/12/2026 tôi bận",
        D,
        False,
        {"requested": date(2026, 12, 25), "unusable": None},
    ),
    ("Ngày sinh tôi là 15/05/1990", D, True, NONE),
    # Review 2: a booking request with an impossible or past day is answered, never replaced by another day.
    (
        "Hôm nay tôi muốn đặt lịch khám tim mạch ngày 31/02/2027",
        D,
        False,
        {"requested": None, "unusable": "31/02/2027"},
    ),
    ("Hôm nay tôi muốn đặt lịch ngày 05/12/2026", D, False, {"requested": None, "unusable": "05/12/2026"}),
    ("Đặt lịch khám ngày 31/02/2027 hoặc 32/02/2027", D, False, {"requested": None, "unusable": "31/02/2027"}),
    ("Đặt lịch khám ngày 01/12/2026 và 05/12/2026", D, False, {"requested": None, "unusable": "01/12/2026"}),
    ("Đặt lịch khám ngày mai 31/02/2027", D, False, {"requested": None, "unusable": "31/02/2027"}),
    ("Đặt lịch khám 25/12/2026 hoặc 31/02/2027", D, False, {"requested": None, "unusable": "31/02/2027"}),
    ("Đổi lịch ngày 25/12/2026 sang 31/02/2027", D, False, {"requested": None, "unusable": "31/02/2027"}),
    # Neighbours: a framing "hôm nay" and a valid choice keep their old answers.
    ("Hôm nay tôi muốn đặt lịch khám ngày 25/12", D, False, {"requested": date(2026, 12, 25)}),
    (
        "Đặt lịch khám ngày 25/12/2026 hoặc 26/12/2026",
        D,
        False,
        {"requested": None, "conflicts": (date(2026, 12, 25), date(2026, 12, 26))},
    ),
    # Review 6: Sunday is a weekday word, so the date next to it is locked or refused like any other.
    ("Đặt lịch khám tim mạch Chủ nhật 27/12/2026", D, False, {"requested": date(2026, 12, 27), "unusable": None}),
    ("Chủ nhật 27/12/2026 có lịch khám không?", D, False, {"requested": date(2026, 12, 27), "unusable": None}),
    ("Đặt lịch khám tim mạch Chủ nhật 31/02/2027", D, False, {"requested": None, "unusable": "31/02/2027"}),
    # Review 5: 29/02 in a year whose next year is leap, with the year-less rule.
    ("Đặt lịch khám tim mạch ngày 29/02", Y, False, {"requested": date(2028, 2, 29), "unusable": None}),
    ("Đặt lịch khám tim mạch ngày 29/02", D, False, {"requested": None, "unusable": "29/02"}),
    # Minor 3: a year-less date far ahead, and "hôm qua" as a past day.
    ("Đặt lịch khám ngày 01/04", date(2026, 12, 23), False, {"requested": None, "unusable": "01/04"}),
    ("Đặt lịch khám tim mạch hôm qua", D, False, {"requested": None, "unusable": "hôm qua"}),
    ("Đặt lịch khám tim mạch hôm nay", D, False, {"requested": D, "unusable": None}),
    # Review 7 (B1-b): a birth date in the same clause as the requested day must not discard the booking.
    (
        "Đặt lịch khám tim mạch 25/12/2026 cho con 12/03/2020",
        D,
        False,
        {"requested": date(2026, 12, 25), "unusable": None},
    ),
    (
        "Dat lich kham tim mach 25/12/2026 cho con 12/03/2020",
        D,
        False,
        {"requested": date(2026, 12, 25), "unusable": None},
    ),
    (
        "Cho con 12/03/2020 đặt lịch khám tim mạch 25/12/2026",
        D,
        False,
        {"requested": date(2026, 12, 25), "unusable": None},
    ),
    (
        "Cho con 12/03/2020 dat lich kham tim mach 25/12/2026",
        D,
        False,
        {"requested": date(2026, 12, 25), "unusable": None},
    ),
    # ...but an impossible day that is the requested one, next to a valid day, is still refused.
    ("Đặt lịch khám ngày 12/03/2020 cho con 25/12/2026", D, False, {"requested": None, "unusable": "12/03/2020"}),
    ("Đặt lịch khám cho con 12/03/2020", D, False, {"requested": None, "unusable": "12/03/2020"}),
    ("Dat lich kham cho con 12/03/2020", D, False, {"requested": None, "unusable": "12/03/2020"}),
    # Review 7 (N3): "tuần này" before the day is a filler word, so the day is still the one asked for.
    ("Đặt lịch khám tim mạch tuần này ngày 25/12", D, False, {"requested": date(2026, 12, 25), "unusable": None}),
    # Minor 5: yesterday in Asia/Ho_Chi_Minh is a past day for the caller's "today".
    ("Đặt lịch khám tim mạch ngày 06/12/2026", D, False, {"requested": None, "unusable": "06/12/2026"}),
    # Review 3 and 4: the day a cancel message names, with its existing-booking words and lists.
    ("Hủy lịch hẹn đã đặt ngày 24/12 giúp tôi", D, False, {"named": date(2026, 12, 24), "requested": None}),
    ("Hủy lịch sắp tới ngày 24/12 giúp tôi", D, False, {"named": date(2026, 12, 24), "requested": None}),
    ("Hủy lịch ngày 24/12 vừa đặt", D, False, {"named": date(2026, 12, 24), "requested": None}),
    ("Hủy lịch hẹn ngày 24/12 đi nhé, mình bận rồi", D, False, {"named": date(2026, 12, 24), "requested": None}),
    ("Huy lich toi ngay 24/12 giup toi", D, False, {"named": date(2026, 12, 24), "requested": None}),
    ("Hủy lịch ngày 23, 24/12 giúp tôi", D, False, {"named": None, "requested": None}),
    ("Hủy lịch ngày 23, ngày 24/12 giúp tôi", D, False, {"named": None, "requested": None}),
    ("Hủy lịch ngày 24/12 và 31/02/2027", D, False, {"named": None, "requested": None}),
    ("Hủy lịch ngày 24/12 và 01/12/2026", D, False, {"named": None, "requested": None}),
    ("Hủy lịch ngày 24/12 giúp tôi, hôm nay tôi bận", D, False, {"named": date(2026, 12, 24), "requested": None}),
    ("Hủy lịch ngày 31/02/2027 giúp tôi", D, False, {"named": None, "requested": None}),
    ("Hủy lịch từ ngày 24/12 đến 26/12", D, False, {"named": None, "requested": None}),
    ("Hủy lịch ngày 25/12 và 26/12", D, False, {"named": None, "requested": None, "conflicts": ()}),
    ("Hủy lịch ngày 29/02", Y, False, {"named": date(2028, 2, 29), "requested": None}),
    # Minor 1: a named weekday that contradicts its adjacent date is a question; a bare weekday is left to the model.
    ("Đặt lịch khám tim mạch thứ Hai ngày 25/12/2026", D, False, {"clash": date(2026, 12, 25), "requested": None}),
    ("Hủy lịch thứ Sáu ngày 24/12", D, False, {"clash": date(2026, 12, 24), "named": None}),
    ("Đặt lịch khám tim mạch thứ Sáu ngày 25/12/2026", D, False, {"clash": None, "requested": date(2026, 12, 25)}),
    ("Đặt lịch khám ngày 25/12/2026 thứ Hai", D, False, {"clash": date(2026, 12, 25), "requested": None}),
    ("Đặt lịch khám tim mạch thứ Sáu tuần này", D, False, {"clash": None, "requested": None}),
    # Minor 2: a two-turn dialogue. A bare date answers the question the assistant asked.
    ("Ngày 25/12/2026", D, True, {"requested": date(2026, 12, 25), "unusable": None}),
    ("25/12/2026", D, True, {"requested": date(2026, 12, 25), "unusable": None}),
    ("Ngày 25/12/2026", D, False, {"requested": None, "unusable": None}),
    ("Ngày 31/02/2027", D, True, {"requested": None, "unusable": "31/02/2027"}),
]


@pytest.mark.parametrize(("message", "today", "answering", "expected"), ROWS)
def test_visit_day_rules_table(message: str, today: date, answering: bool, expected: dict[str, Any]) -> None:
    actual = _outcome(message, today, answering, set(expected))
    assert actual == expected, message
