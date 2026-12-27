"""Pure unit and in-memory HTTP tests for the fail-closed booking cancel guard (AC-14.1, AC-14.2).

Runs without MongoDB or Docker so every rule (a), (b), (c), question/negation guard, VN+EN card-claim guard,
and multi-turn conversation state transition is verified locally and in CI.
"""

from __future__ import annotations

import json
from collections.abc import Sequence
from datetime import UTC, date, datetime, tzinfo
from typing import Any

import httpx
import pytest

from shp_ai.booking import service
from shp_ai.booking.cancel_guard import (
    claims_card,
    has_cancel_intent,
    identify_cancel_target,
    is_negation,
    is_plain_cancel,
    is_plain_just_booked_cancel,
    is_question,
    parse_list_pick,
)
from shp_ai.booking.scheduling import SchedulingClient
from shp_ai.booking.service import NO_CARD_REPLY, NO_UPCOMING_APPOINTMENTS_REPLY
from shp_ai.booking.tools import PROPOSE_BOOKING, PROPOSE_CANCEL
from shp_platform.errors import ShpError
from shp_platform.llm import ChatMessage, FakeProvider, ToolCall
from shp_platform.llm.router import RouterResult

from .conftest import PATIENT, bearer, fake_providers
from .test_ai_demo_fixes import _build_test_app
from .test_booking import SCHEDULING_RESPONSES

CHAT = "/api/v1/ai/booking/chat"
SLOT_ID = "22222222-2222-4222-8222-222222222222"
APPT_1_ID = "55555555-5555-4555-8555-555555555555"
APPT_2_ID = "77777777-7777-4777-8777-777777777777"
FOREIGN_ID = "66666666-6666-4666-8666-666666666666"
NOW = datetime(2026, 12, 6, 17, 30, tzinfo=UTC)  # 2026-12-07 00:30 Asia/Ho_Chi_Minh

# 08:30 on Wednesday 23 Dec 2026 (Asia/Ho_Chi_Minh)
APPT_1: dict[str, Any] = {
    "id": APPT_1_ID,
    "start": "2026-12-23T01:30:00Z",
    "specialty": [{"coding": [{"code": "cardiology"}]}],
    "participant": [{"actor": {"reference": "Practitioner/doc-1", "display": "BS. Lê Minh Quân"}}],
}
# 14:00 on Thursday 24 Dec 2026 (Asia/Ho_Chi_Minh)
APPT_2: dict[str, Any] = {
    "id": APPT_2_ID,
    "start": "2026-12-24T07:00:00Z",
    "specialty": [{"coding": [{"code": "dermatology"}]}],
    "participant": [{"actor": {"reference": "Practitioner/doc-2", "display": "BS. Trần Văn Nam"}}],
}
PAST_APPT: dict[str, Any] = {
    "id": "88888888-8888-4888-8888-888888888888",
    "start": "2026-12-01T01:30:00Z",
    "specialty": [{"coding": [{"code": "cardiology"}]}],
    "participant": [{"actor": {"reference": "Practitioner/doc-1", "display": "BS. Lê Minh Quân"}}],
}


@pytest.fixture(autouse=True)
def pinned_clock(monkeypatch: pytest.MonkeyPatch) -> None:
    class PinnedDatetime(datetime):
        @classmethod
        def now(cls, tz: tzinfo | None = None) -> PinnedDatetime:
            local = NOW.astimezone(tz) if tz else NOW.replace(tzinfo=None)
            return cls.combine(local.date(), local.timetz())

    class UtcHostDate(date):
        @classmethod
        def today(cls) -> UtcHostDate:
            return cls(NOW.year, NOW.month, NOW.day)

    monkeypatch.setattr("shp_ai.booking.tools.datetime", PinnedDatetime)
    monkeypatch.setattr("shp_ai.booking.tools.date", UtcHostDate)


def _run_cancel_turn(
    message: str,
    appts: list[dict[str, Any]],
    *,
    proposed_id: str | None = None,
    model_text: str = "Đã tạo thẻ hủy bên dưới.",
    last_booked_appointment_id: str | None = None,
    prior_cancel_choices: Sequence[str] | None = None,
) -> service.TurnResult:
    calls = (ToolCall("call_1", PROPOSE_CANCEL, json.dumps({"appointmentId": proposed_id})),) if proposed_id else ()

    class StubRouter:
        def complete(self, *a: Any, **kw: Any) -> RouterResult:
            return RouterResult(answered=True, text=model_text, tool_calls=calls)

    class StubScheduling:
        responses: list[str] = list(SCHEDULING_RESPONSES)  # the scheduling text of a turn (AI-31)

        def my_appointments(self, patient_id: str) -> list[dict[str, Any]]:
            return list(appts)

    return service.run_turn(
        StubRouter(),  # type: ignore[arg-type]
        StubScheduling(),  # type: ignore[arg-type]
        "patient-1",
        [],
        message,
        last_booked_appointment_id=last_booked_appointment_id,
        prior_cancel_choices=prior_cancel_choices,
    )


# ---------------------------------------------------------------------------
# Rule (a): plain cancel request with allowlisted words + exactly 1 upcoming booking
# ---------------------------------------------------------------------------


@pytest.mark.parametrize(
    "message",
    [
        "Hủy lịch",
        "Huỷ lịch khám",
        "Hủy lịch giúp tôi",
        "Hủy lịch sắp tới của mình",
        "Hủy lịch khám sắp tới giúp tôi",
        "Tôi muốn hủy lịch hẹn",
        "Huy lich giup toi",
        "Huy lich sap toi cua toi",
        "Hu\u0309y li\u0323ch giu\u0301p to\u0302i",  # NFD decomposed diacritics
        "Cancel",
        "Cancel my appointment",
        "Please cancel my upcoming booking",
        "I would like to cancel my appointment, please.",
        "I'd like to cancel my booking",
        "I\u2019d like to cancel my appointment",
        "Help me cancel my appointment",
    ],
)
@pytest.mark.parametrize("proposed_id", [APPT_1_ID, None], ids=["model-propose", "text-only"])
def test_rule_a_plain_cancel_creates_card_for_single_upcoming_booking(message: str, proposed_id: str | None) -> None:
    assert is_plain_cancel(message)
    result = _run_cancel_turn(message, [APPT_1, PAST_APPT], proposed_id=proposed_id)
    assert result.proposal is not None
    assert result.proposal.tool == "cancel_appointment"
    assert result.proposal.arguments["appointmentId"] == APPT_1_ID
    assert "08:30 ngày 23/12/2026" in result.proposal.summary
    assert "BS. Lê Minh Quân" in result.proposal.summary
    assert result.cancel_choices == []


@pytest.mark.parametrize("message", ["Hủy lịch giúp tôi", "Cancel my appointment"])
@pytest.mark.parametrize("proposed_id", [APPT_1_ID, None], ids=["model-propose", "text-only"])
def test_rule_a_plain_cancel_with_multiple_upcoming_returns_numbered_list(
    message: str, proposed_id: str | None
) -> None:
    result = _run_cancel_turn(message, [APPT_2, APPT_1], proposed_id=proposed_id)
    assert result.proposal is None
    assert not claims_card(result.reply)
    # Deterministic chronological ordering: APPT_1 (Dec 23) is #1, APPT_2 (Dec 24) is #2.
    assert "1. 08:30 ngày 23/12/2026" in result.reply and "BS. Lê Minh Quân" in result.reply
    assert "2. 14:00 ngày 24/12/2026" in result.reply and "BS. Trần Văn Nam" in result.reply
    assert result.cancel_choices == [APPT_1_ID, APPT_2_ID]


@pytest.mark.parametrize("message", ["Hủy lịch giúp tôi", "Cancel my appointment"])
def test_rule_a_plain_cancel_with_zero_upcoming_returns_empty_reply_without_card(message: str) -> None:
    result = _run_cancel_turn(message, [PAST_APPT], proposed_id=None)
    assert result.proposal is None
    assert not claims_card(result.reply)
    assert result.reply == NO_UPCOMING_APPOINTMENTS_REPLY
    assert result.cancel_choices == []


# ---------------------------------------------------------------------------
# Rule (b): plain "the one just booked" + confirmed in THIS conversation
# ---------------------------------------------------------------------------


@pytest.mark.parametrize(
    "message",
    [
        "Hủy lịch khám vừa đặt giúp tôi",
        "Hủy lịch vừa đặt",
        "Huy lich vua dat giup toi",
        "Hủy cái vừa đặt xong nhé",
        "Hủy lịch mới đặt giúp tôi",
        "Cancel the one I just booked",
        "Please cancel the appointment I just booked",
        "I want to cancel the booking I just made",
        "Cancel the appointment just scheduled",
    ],
)
@pytest.mark.parametrize("proposed_id", [APPT_2_ID, None], ids=["model-propose", "text-only"])
def test_rule_b_just_booked_uses_stored_id_even_with_multiple_bookings(message: str, proposed_id: str | None) -> None:
    assert is_plain_just_booked_cancel(message)
    assert not is_plain_cancel(message)
    result = _run_cancel_turn(
        message,
        [APPT_1, APPT_2],
        proposed_id=proposed_id,
        last_booked_appointment_id=APPT_2_ID,
    )
    assert result.proposal is not None
    assert result.proposal.arguments["appointmentId"] == APPT_2_ID
    assert "14:00 ngày 24/12/2026" in result.proposal.summary
    assert "BS. Trần Văn Nam" in result.proposal.summary


@pytest.mark.parametrize("message", ["Hủy lịch khám vừa đặt giúp tôi", "Cancel the one I just booked"])
@pytest.mark.parametrize("proposed_id", [APPT_1_ID, None], ids=["model-propose", "text-only"])
def test_rule_b_just_booked_without_confirmation_in_this_conversation_fails_closed(
    message: str, proposed_id: str | None
) -> None:
    result = _run_cancel_turn(message, [APPT_1], proposed_id=proposed_id, last_booked_appointment_id=None)
    assert result.proposal is None
    assert not claims_card(result.reply)
    assert "1. 08:30 ngày 23/12/2026" in result.reply and "BS. Lê Minh Quân" in result.reply
    assert result.cancel_choices == [APPT_1_ID]


@pytest.mark.parametrize(
    "message",
    [
        "Hủy lịch tim mạch vừa đặt giúp tôi",
        "Cancel the 2pm appointment I just booked",
        "Hủy lịch vừa đặt ngày 24/12",
    ],
)
def test_rule_b_just_booked_with_extra_details_fails_closed(message: str) -> None:
    assert not is_plain_just_booked_cancel(message)
    result = _run_cancel_turn(message, [APPT_1, APPT_2], last_booked_appointment_id=APPT_2_ID)
    assert result.proposal is None
    if "24/12" in message:  # the named day narrows the list to the one visit on that day: still no card
        assert "1. 14:00 ngày 24/12/2026" in result.reply
        assert "2." not in result.reply
    else:
        assert "1." in result.reply and "2." in result.reply


# ---------------------------------------------------------------------------
# Rule (c): picked number/id from server-generated list, OR gave own appointment id
# ---------------------------------------------------------------------------


@pytest.mark.parametrize(
    ("message", "expected_id"),
    [
        ("1", APPT_1_ID),
        ("2", APPT_2_ID),
        ("#2", APPT_2_ID),
        ("2.", APPT_2_ID),
        ("(1)", APPT_1_ID),
        ("số 2", APPT_2_ID),
        ("so 1", APPT_1_ID),
        ("chọn 2", APPT_2_ID),
        ("chọn số 2 giúp tôi", APPT_2_ID),
        ("hủy lịch số 1 nhé", APPT_1_ID),
        ("hủy mục 2", APPT_2_ID),
        ("option 2", APPT_2_ID),
        ("number 1", APPT_1_ID),
        ("no. 2", APPT_2_ID),
        ("no.2", APPT_2_ID),
        ("no 2", APPT_2_ID),
        ("cancel #1 please", APPT_1_ID),
        ("select 2", APPT_2_ID),
        ("pick 1", APPT_1_ID),
        (APPT_2_ID, APPT_2_ID),
        (f"mã {APPT_1_ID}", APPT_1_ID),
    ],
)
def test_rule_c_picking_from_server_generated_list_creates_card(message: str, expected_id: str) -> None:
    result = _run_cancel_turn(
        message,
        [APPT_1, APPT_2],
        prior_cancel_choices=[APPT_1_ID, APPT_2_ID],
    )
    assert result.proposal is not None
    assert result.proposal.arguments["appointmentId"] == expected_id
    assert result.rounds_used == 0
    assert result.cancel_choices == []


@pytest.mark.parametrize("message", ["0", "3", "#9", "số 5", "option 4"])
def test_rule_c_out_of_range_list_pick_reshows_numbered_list_without_card(message: str) -> None:
    result = _run_cancel_turn(
        message,
        [APPT_1, APPT_2],
        prior_cancel_choices=[APPT_1_ID, APPT_2_ID],
    )
    assert result.proposal is None
    assert not claims_card(result.reply)
    assert "1." in result.reply and "2." in result.reply
    assert result.cancel_choices == [APPT_1_ID, APPT_2_ID]


@pytest.mark.parametrize(
    "message",
    [
        "thứ 2",  # Monday, NOT item #2
        "Hủy lịch thứ 2",
        "số 1 lúc 14h",
        "1 và 2",
        "đừng hủy số 1",
        "no, keep #1",
        "số 1 có mất phí không?",
    ],
)
def test_rule_c_ambiguous_or_weekday_or_negated_pick_never_creates_card(message: str) -> None:
    assert parse_list_pick(message, [APPT_1_ID, APPT_2_ID]) is None
    result = _run_cancel_turn(
        message,
        [APPT_1, APPT_2],
        proposed_id=APPT_1_ID,
        prior_cancel_choices=[APPT_1_ID, APPT_2_ID],
    )
    assert result.proposal is None
    assert not claims_card(result.reply)


@pytest.mark.parametrize(
    "message",
    [
        f"Hủy lịch hẹn có mã {APPT_2_ID}",
        f"Huy lich ma {APPT_2_ID}",
        f"Cancel appointment {APPT_2_ID}",
        f"Please cancel appointment id: {APPT_2_ID}, thank you",
    ],
)
@pytest.mark.parametrize("proposed_id", [APPT_2_ID, None], ids=["model-propose", "text-only"])
def test_rule_c_own_appointment_id_creates_card(message: str, proposed_id: str | None) -> None:
    result = _run_cancel_turn(message, [APPT_1, APPT_2], proposed_id=proposed_id)
    assert result.proposal is not None
    assert result.proposal.arguments["appointmentId"] == APPT_2_ID
    assert "14:00 ngày 24/12/2026" in result.proposal.summary and "BS. Trần Văn Nam" in result.proposal.summary


@pytest.mark.parametrize(
    "message",
    [
        f"Hủy lịch có mã {APPT_1_ID} và {APPT_2_ID}",
        f"Cancel {APPT_1_ID} or {FOREIGN_ID}",
        f"Hủy lịch có mã {FOREIGN_ID}",
        f"Cancel appointment {FOREIGN_ID}",
        "Hủy lịch hẹn mã AP-999 giúp tôi",
    ],
)
@pytest.mark.parametrize("proposed_id", [APPT_1_ID, FOREIGN_ID, None], ids=["model-own", "model-foreign", "text-only"])
def test_rule_c_multiple_or_foreign_ids_return_numbered_list(message: str, proposed_id: str | None) -> None:
    result = _run_cancel_turn(message, [APPT_1, APPT_2], proposed_id=proposed_id)
    assert result.proposal is None
    assert not claims_card(result.reply)
    assert "1." in result.reply and "2." in result.reply


# ---------------------------------------------------------------------------
# All review failure cases fail closed to deterministic numbered list (VN + EN)
# ---------------------------------------------------------------------------


@pytest.mark.parametrize("proposed_id", [APPT_1_ID, FOREIGN_ID, None], ids=["model-own", "model-foreign", "text-only"])
@pytest.mark.parametrize(
    "message",
    [
        # Lowercase doctor names
        "Hủy lịch với bác sĩ trần văn nam",
        "huy lich bac si le minh quan",
        "Cancel appointment with dr tran van nam",
        "cancel with doctor le minh quan",
        # Times: 2pm, 14h00p, 1h trua, 8h chieu, 8:30
        "Cancel my 2pm appointment",
        "Hủy lịch 2pm",
        "Hủy lịch 14h00p",
        "huy lich luc 14h00p",
        "Hủy lịch 1h trưa",
        "Huy lich 1h trua",
        "Hủy lịch 8h chiều",
        "Hủy lịch tối",
        "Huy lich toi",
        # Relative days, weekdays, day-only ("ngay 24")
        "Cancel tomorrow's appointment",
        "Hủy lịch ngày mai",
        "Cancel Thursday appointment",
        "Cancel Friday's booking",
        "Hủy lịch thứ năm",
        "Huy lich thu tu",
        "Hủy lịch ngay 24",
        "Hủy lịch ngày 24",
        "Hủy lịch ngày 24/12",
        # Specialties (VN accented, VN unaccented, EN)
        "Hủy lịch khám da liễu",
        "Huy lich da lieu",
        "Cancel dermatology appointment",
        "Cancel my cardiology booking",
        "Hủy lịch tim mạch 8h30 sáng thứ tư ngày 23/12 với bác sĩ Lê Minh Quân",
        # Number without server-generated list
        "Hủy lịch số 1",
        "Cancel appointment 1",
    ],
)
def test_non_allowlisted_cancel_requests_fail_closed_with_numbered_list(message: str, proposed_id: str | None) -> None:
    result = _run_cancel_turn(message, [APPT_1], proposed_id=proposed_id)
    assert result.proposal is None
    assert not claims_card(result.reply)
    assert "1. 08:30 ngày 23/12/2026" in result.reply
    assert "BS. Lê Minh Quân" in result.reply
    assert result.cancel_choices == [APPT_1_ID]


# ---------------------------------------------------------------------------
# Questions and negations NEVER produce a card (VN + EN)
# ---------------------------------------------------------------------------


@pytest.mark.parametrize(
    "message",
    [
        "What is the cancellation policy?",
        "please don't cancel",
        "please don\u2019t cancel",
        "Please don't cancel my appointment",
        "huy lich co mat phi khong",
        "Hủy lịch có mất phí không?",
        "Chính sách hủy lịch như thế nào",
        "Quy định hủy lịch khám",
        "Đừng hủy lịch của tôi",
        "Dung huy lich giup toi",
        "Không muốn hủy nữa",
        "Khong can huy dau",
        "Chưa muốn hủy lịch",
        "No, keep my appointment",
        "Do not cancel my booking",
        "Can I cancel my appointment?",
        "How do I cancel an appointment?",
        f"Please don't cancel {APPT_1_ID}",
        f"Hủy lịch {APPT_1_ID} có mất phí không?",
        f"Đừng hủy lịch {APPT_1_ID}",
    ],
)
@pytest.mark.parametrize(
    ("proposed_id", "model_text", "expect_policy_kept"),
    [
        (APPT_1_ID, "Đã tạo thẻ hủy bên dưới.", False),
        (None, "Đã tạo thẻ hủy bên dưới.", False),
        (None, "I've prepared a confirmation card below, please click Confirm.", False),
        (None, "Bạn có thể hủy lịch miễn phí trước giờ khám 2 tiếng.", True),
    ],
    ids=["model-propose", "false-vn-claim", "false-en-claim", "valid-text-answer"],
)
def test_questions_and_negations_never_produce_a_card(
    message: str, proposed_id: str | None, model_text: str, expect_policy_kept: bool
) -> None:
    assert is_question(message) or is_negation(message)
    assert not has_cancel_intent(message)
    result = _run_cancel_turn(message, [APPT_1], proposed_id=proposed_id, model_text=model_text)
    assert result.proposal is None
    assert not claims_card(result.reply)
    if expect_policy_kept:
        assert result.reply == model_text
    else:
        assert result.reply == NO_CARD_REPLY


# ---------------------------------------------------------------------------
# No false cancel trigger on doctor named "Huy"
# ---------------------------------------------------------------------------


@pytest.mark.parametrize(
    "message",
    [
        "Tôi muốn đặt lịch khám với bác sĩ Huy",
        "Dat lich voi bac si Huy",
        "Tìm lịch BS Huy tuần sau",
    ],
)
def test_doctor_named_huy_does_not_trigger_cancel(message: str) -> None:
    assert not has_cancel_intent(message)
    result = _run_cancel_turn(message, [APPT_1], proposed_id=None, model_text="Mình tìm lịch của BS Huy nhé.")
    assert result.proposal is None
    assert result.reply == "Mình tìm lịch của BS Huy nhé."


# ---------------------------------------------------------------------------
# Card-claim detector (VN + EN)
# ---------------------------------------------------------------------------


@pytest.mark.parametrize(
    "text",
    [
        "Mình đã tạo thẻ xác nhận hủy lịch bên dưới, bạn bấm Xác nhận nhé.",
        "Mình đã chuẩn bị đề xuất hủy lịch bên dưới.",
        "Mình đã tạo đề xuất hủy lịch.",
        "Vui lòng nhấn nút Xác nhận để hoàn tất.",
        "Da tao the huy lich ben duoi, ban bam Xac nhan nhe.",
        "I have prepared a confirmation card below.",
        "I've created a cancellation card below.",
        "A cancel card is ready for you below.",
        "Please click Confirm below to cancel your appointment.",
        "Tap the confirm button to complete your booking.",
        "Check the proposal below and confirm.",
        "Pending action has been created for your cancellation.",
        "Lịch khám của bạn đã được hủy.",
        "Lịch khám của bạn đã được hủy thành công.",
        "Lịch hẹn của bạn đã bị hủy.",
        "Mình đã hủy lịch của bạn rồi nhé.",
        "Đã hủy lịch hẹn của bạn.",
        "Your appointment has been cancelled.",
    ],
)
def test_claims_card_catches_vn_and_en_claims(text: str) -> None:
    assert claims_card(text)


@pytest.mark.parametrize(
    "text",
    [
        NO_CARD_REPLY,
        NO_UPCOMING_APPOINTMENTS_REPLY,
        "Bạn có thể hủy lịch miễn phí trước giờ khám 2 tiếng.",
        "Ban co the huy lich mien phi truoc gio kham 2 tieng.",
        "You can cancel up to 2 hours before the appointment without a fee.",
        "Okay, I will keep your appointment.",
        "Vâng, mình sẽ giữ nguyên lịch hẹn của bạn.",
        "Bạn muốn hủy lịch hẹn nào trong danh sách sau? Vui lòng trả lời số thứ tự (ví dụ: 1):\n"
        "1. 08:30 ngày 23/12/2026 (Thứ Tư) · Tim mạch · BS. Lê Minh Quân",
        "No confirmation card was created.",
        "Nếu bạn đã hủy lịch trước 24h thì không mất phí.",
        "Lịch đã hủy không thể khôi phục.",
        "Nếu lịch đã được hủy trước 24h thì không mất phí.",
        "Bạn đã hủy lịch này trước đó.",
    ],
)
def test_claims_card_allows_non_claim_replies(text: str) -> None:
    assert not claims_card(text)


@pytest.mark.parametrize(
    "text",
    [
        "Kết quả:\n- Đã hủy lịch khám của bạn",
        "Kết quả:\n• Đã hủy lịch khám của bạn",
        "Kết quả:\nDạ, đã hủy lịch.",
        "Vâng ạ, đã hủy lịch.",
        "Dạ - đã hủy lịch.",
        "Dạ, đã hủy lịch.",
        "Dạ, đã hủy lịch thì bạn yên tâm nhé.",
        "Dạ, đã hủy lịch thì không mất phí, lịch của bạn đã xóa.",
    ],
)
def test_claims_card_catches_claims_after_a_bullet_or_interjection(text: str) -> None:
    assert claims_card(text)


@pytest.mark.parametrize(
    "text",
    [
        "Dạ, đã hủy lịch thì không thể khôi phục ạ.",
        "Dạ, đã hủy lịch trước 24h thì không mất phí.",
        "Vâng, đã hủy rồi thì bạn đặt lịch mới nhé.",
        "Quy định:\n- Đã hủy lịch thì không thể khôi phục.",
        "Quy định:\n- Đã hủy lịch thì không được khôi phục.",
        "Dạ, đã hủy lịch thì không hoàn tiền.",
    ],
)
def test_claims_card_allows_conditional_policy_after_an_interjection(text: str) -> None:
    assert not claims_card(text)


# ---------------------------------------------------------------------------
# In-memory FastAPI end-to-end tests (no MongoDB required):
# verifies api_booking.py persistence of lastBookedAppointmentId & cancelChoices
# ---------------------------------------------------------------------------


def _multi_appt_http(appts_state: list[dict[str, Any]], booked_appt: dict[str, Any]) -> httpx.Client:
    def handler(req: httpx.Request) -> httpx.Response:
        if req.method == "GET" and req.url.path == "/fhir/Appointment":
            return httpx.Response(200, json={"entry": [{"resource": a} for a in appts_state]})
        if req.method == "POST" and req.url.path == "/fhir/Appointment/$book":
            appts_state.append(booked_appt)
            return httpx.Response(201, json=booked_appt)
        if req.method == "GET" and req.url.path.startswith("/fhir/Appointment/"):
            aid = req.url.path.rsplit("/", 1)[1]
            return httpx.Response(
                200,
                headers={"ETag": 'W/"1"'},
                json={"resourceType": "Appointment", "id": aid, "meta": {"versionId": "1"}},
            )
        if req.method == "POST" and req.url.path.endswith("/$cancel"):
            aid = req.url.path.split("/")[-2]
            appts_state[:] = [a for a in appts_state if a["id"] != aid]
            return httpx.Response(200, json={"resourceType": "Appointment", "id": aid, "status": "cancelled"})
        raise AssertionError(f"unexpected {req.method} {req.url.path}")

    return httpx.Client(transport=httpx.MockTransport(handler))


def test_http_book_confirm_then_cancel_just_booked_uses_stored_conversation_id() -> None:
    appts_state = [APPT_1]
    http = _multi_appt_http(appts_state, APPT_2)

    def tool_reply(msgs: Sequence[ChatMessage]) -> tuple[ToolCall, ...] | None:
        last_user = [m for m in msgs if m.role == "user"][-1].content
        if "đặt slot" in last_user and not any(m.role == "tool" for m in msgs):
            return (ToolCall("c1", PROPOSE_BOOKING, json.dumps({"slotId": SLOT_ID})),)
        return None

    ds = FakeProvider("deepseek", tool_reply=tool_reply, reply=lambda _m: "I've prepared a confirmation card below.")
    tc, deps = _build_test_app(providers=fake_providers(deepseek=ds), scheduling_http=http)
    with tc:
        h = bearer(**PATIENT)
        # Turn 1: propose booking (NOT confirmed yet)
        r_book = tc.post(CHAT, json={"message": f"đặt slot {SLOT_ID}"}, headers=h)
        assert r_book.status_code == 200
        cid = r_book.json()["conversationId"]
        book_action_id = r_book.json()["pendingAction"]["actionId"]

        # Unconfirmed booking: "just booked" MUST NOT produce a cancel card for APPT_1!
        r_unconfirmed = tc.post(
            CHAT, json={"conversationId": cid, "message": "Cancel the one I just booked"}, headers=h
        )
        assert r_unconfirmed.json()["pendingAction"] is None
        assert not claims_card(r_unconfirmed.json()["reply"])
        assert "1. 08:30 ngày 23/12/2026" in r_unconfirmed.json()["reply"]

        # Confirm the booking in THIS conversation
        r_confirm = tc.post(
            f"/api/v1/ai/booking/actions/{book_action_id}/confirm",
            headers={**h, "Idempotency-Key": "book-confirm-1"},
        )
        assert r_confirm.status_code == 200 and r_confirm.json()["status"] == "done"

        # Now patient has TWO appointments (APPT_1 and APPT_2), and "just booked" targets APPT_2!
        r_cancel = tc.post(CHAT, json={"conversationId": cid, "message": "Cancel the one I just booked"}, headers=h)
        body = r_cancel.json()
        assert body["pendingAction"] is not None
        doc = deps.db.pending_actions.find_one({"_id": body["pendingAction"]["actionId"]})
        assert doc["tool"] == "cancel_appointment" and doc["arguments"]["appointmentId"] == APPT_2_ID

        # Another conversation does NOT see the booking confirmed in `cid`
        r_other_convo = tc.post(CHAT, json={"message": "Hủy lịch khám vừa đặt giúp tôi"}, headers=h)
        assert r_other_convo.json()["pendingAction"] is None
        assert "1." in r_other_convo.json()["reply"] and "2." in r_other_convo.json()["reply"]

        # Confirming the cancel clears lastBookedAppointmentId; repeating "just booked" fails closed
        r_cancel_confirm = tc.post(
            f"/api/v1/ai/booking/actions/{body['pendingAction']['actionId']}/confirm",
            headers={**h, "Idempotency-Key": "cancel-confirm-1"},
        )
        assert r_cancel_confirm.status_code == 200 and r_cancel_confirm.json()["status"] == "done"
        r_after_cancel = tc.post(
            CHAT, json={"conversationId": cid, "message": "Cancel the one I just booked"}, headers=h
        )
        assert r_after_cancel.json()["pendingAction"] is None
        assert "1. 08:30 ngày 23/12/2026" in r_after_cancel.json()["reply"]


def test_http_numbered_list_pick_flow_and_stale_choice_clearing() -> None:
    appts_state = [APPT_1, APPT_2]
    http = _multi_appt_http(appts_state, APPT_2)
    ds = FakeProvider(
        "deepseek",
        tool_reply=lambda _m: None,
        reply=lambda _m: "You can cancel up to 2 hours before the appointment.",
    )
    tc, deps = _build_test_app(providers=fake_providers(deepseek=ds), scheduling_http=http)
    with tc:
        h = bearer(**PATIENT)
        # Turn 1: ambiguous cancel request -> deterministic numbered list + stores cancelChoices
        r1 = tc.post(CHAT, json={"message": "Cancel my 2pm appointment"}, headers=h)
        b1 = r1.json()
        cid = b1["conversationId"]
        assert b1["pendingAction"] is None
        assert "1. 08:30 ngày 23/12/2026" in b1["reply"] and "BS. Lê Minh Quân" in b1["reply"]
        assert "2. 14:00 ngày 24/12/2026" in b1["reply"] and "BS. Trần Văn Nam" in b1["reply"]

        # Simulate APPT_1 being cancelled outside the chat before Turn 2: picking "2" (1-char) still targets APPT_2!
        appts_state[:] = [APPT_2]
        r2 = tc.post(CHAT, json={"conversationId": cid, "message": "2"}, headers=h)
        b2 = r2.json()
        assert b2["pendingAction"] is not None
        doc = deps.db.pending_actions.find_one({"_id": b2["pendingAction"]["actionId"]})
        assert doc["arguments"]["appointmentId"] == APPT_2_ID

        # cancelChoices was cleared after Turn 2: sending "1" on Turn 3 must NOT produce a cancel card
        r3 = tc.post(CHAT, json={"conversationId": cid, "message": "1"}, headers=h)
        assert r3.json()["pendingAction"] is None


def test_identify_cancel_target_rejects_missing_id_and_empty_upcoming() -> None:
    assert identify_cancel_target("Hủy lịch giúp tôi", []) is None
    assert identify_cancel_target("Cancel my appointment", [{"start": "2026-12-23T01:30:00Z"}]) is None


def test_scheduling_error_during_cancel_fails_closed() -> None:
    class StubRouter:
        def complete(self, *a: Any, **kw: Any) -> RouterResult:
            return RouterResult(answered=True, text="I've created a cancellation card below.", tool_calls=())

    class FailingScheduling:
        responses: list[str] = list(SCHEDULING_RESPONSES)  # the scheduling text of a turn (AI-31)

        def my_appointments(self, patient_id: str) -> list[dict[str, Any]]:
            raise ShpError("dependency-unavailable")

    result = service.run_turn(
        StubRouter(),  # type: ignore[arg-type]
        FailingScheduling(),  # type: ignore[arg-type]
        "patient-1",
        [],
        "Cancel my appointment",
    )
    assert result.proposal is None
    assert result.reply == NO_CARD_REPLY
    assert not claims_card(result.reply)


# ---------------------------------------------------------------------------
# An id selects only inside a plain cancel request (VN + EN)
# ---------------------------------------------------------------------------


@pytest.mark.parametrize(
    "message",
    [
        f"Cancel every appointment except {APPT_1_ID}",
        f"Cancel all my appointments but {APPT_1_ID}",
        f"Hủy tất cả lịch trừ {APPT_1_ID}",
        f"Huy het lich ngoai tru ma {APPT_1_ID}",
        f"Please cancel {APPT_1_ID} at 2pm",
        f"Hủy lịch hẹn mã {APPT_1_ID} 14h00",
    ],
)
@pytest.mark.parametrize("prior", [None, [APPT_1_ID, APPT_2_ID]], ids=["no-list", "after-list"])
@pytest.mark.parametrize("proposed_id", [APPT_1_ID, None], ids=["model-propose", "text-only"])
def test_id_inside_a_non_plain_request_never_creates_a_card(
    message: str, prior: list[str] | None, proposed_id: str | None
) -> None:
    result = _run_cancel_turn(message, [APPT_1, APPT_2], proposed_id=proposed_id, prior_cancel_choices=prior)
    assert result.proposal is None
    assert result.cancel_choices == [APPT_1_ID, APPT_2_ID]


# ---------------------------------------------------------------------------
# Diacritics are preserved: names never pass as pronouns or particles (VN + EN)
# ---------------------------------------------------------------------------


@pytest.mark.parametrize(
    "message",
    [
        "Hủy lịch của Minh",
        "Hủy lịch giúp Minh",
        "Hủy lịch của Châu",
        "Hủy lịch với An",
        "Huy lich cua minh",
        "Huy lich voi an",
        "Minh huy",
        "Cancel Minh's appointment",
        "Please cancel my appointment with An",
    ],
)
@pytest.mark.parametrize("proposed_id", [APPT_1_ID, None], ids=["model-propose", "text-only"])
def test_a_name_is_never_read_as_a_pronoun(message: str, proposed_id: str | None) -> None:
    result = _run_cancel_turn(message, [APPT_1], proposed_id=proposed_id)
    assert result.proposal is None
    assert result.cancel_choices == [APPT_1_ID]


@pytest.mark.parametrize("message", ["Hủy lịch của Minh 1", "Huy lich cua minh so 1", "cancel #1 for An"])
def test_a_name_next_to_a_list_number_is_not_a_pick(message: str) -> None:
    assert parse_list_pick(message, [APPT_1_ID, APPT_2_ID]) is None


@pytest.mark.parametrize(
    "message",
    [
        "Hủy lịch của mình",
        "Mình muốn hủy lịch khám, bạn giúp mình với ạ",
        "Cháu muốn hủy lịch hẹn ạ",
        "Vui lòng hủy giúp tôi lịch khám sắp tới nhé",
        "Huy lich kham giup toi nhe",
        "Cancel an appointment for me please",
    ],
)
def test_polite_cancel_requests_still_create_a_card(message: str) -> None:
    result = _run_cancel_turn(message, [APPT_1])
    assert result.proposal is not None
    assert result.proposal.arguments["appointmentId"] == APPT_1_ID


# ---------------------------------------------------------------------------
# A newer booking proposal clears the "just booked" context (VN + EN)
# ---------------------------------------------------------------------------


@pytest.mark.parametrize("just_booked", ["Cancel the one I just booked", "Hủy lịch khám vừa đặt giúp tôi"])
def test_http_new_booking_proposal_clears_the_just_booked_context(just_booked: str) -> None:
    http = _multi_appt_http([APPT_1], APPT_2)

    def tool_reply(msgs: Sequence[ChatMessage]) -> tuple[ToolCall, ...] | None:
        last_user = [m for m in msgs if m.role == "user"][-1].content
        if "đặt slot" in last_user and not any(m.role == "tool" for m in msgs):
            return (ToolCall("c1", PROPOSE_BOOKING, json.dumps({"slotId": SLOT_ID})),)
        return None

    ds = FakeProvider("deepseek", tool_reply=tool_reply, reply=lambda _m: "Please confirm.")
    tc, _deps = _build_test_app(providers=fake_providers(deepseek=ds), scheduling_http=http)
    with tc:
        h = bearer(**PATIENT)
        first = tc.post(CHAT, json={"message": f"đặt slot {SLOT_ID}"}, headers=h).json()
        cid = first["conversationId"]
        confirmed = tc.post(
            f"/api/v1/ai/booking/actions/{first['pendingAction']['actionId']}/confirm",
            headers={**h, "Idempotency-Key": "book-confirm-1"},
        )
        assert confirmed.json()["status"] == "done"
        second = tc.post(CHAT, json={"conversationId": cid, "message": f"đặt slot {SLOT_ID}"}, headers=h).json()
        assert second["pendingAction"] is not None

        reply = tc.post(CHAT, json={"conversationId": cid, "message": just_booked}, headers=h).json()
        assert reply["pendingAction"] is None
        assert "1." in reply["reply"] and "2." in reply["reply"]


# ---------------------------------------------------------------------------
# One cancel verb only: a doctor named Huy is never a second verb (VN + EN)
# ---------------------------------------------------------------------------


@pytest.mark.parametrize(
    "message",
    [
        "Huy lich kham Huy",
        "Huy lich Huy",
        "Huy lich kham Huy giup toi",
        "Lich kham Huy",
        "Cancel lich kham Huy",
        "Cancel my appointment Huy",
        "Hủy lịch khám Huy",
        "Hủy lịch hủy",
    ],
)
@pytest.mark.parametrize("proposed_id", [APPT_1_ID, None], ids=["model-propose", "text-only"])
def test_a_second_huy_never_creates_a_card(message: str, proposed_id: str | None) -> None:
    result = _run_cancel_turn(message, [APPT_1], proposed_id=proposed_id)
    assert result.proposal is None


# ---------------------------------------------------------------------------
# Polite requests are requests; policy, fee and deadline questions are not (VN + EN)
# ---------------------------------------------------------------------------


@pytest.mark.parametrize(
    "message",
    [
        "Could you cancel my appointment?",
        "Can you please cancel my appointment, thank you?",
        "Would you cancel my booking",
        f"Could you cancel appointment {APPT_1_ID}?",
        "Bạn hủy lịch giúp mình được không?",
        "Bạn có thể hủy lịch khám giúp tôi được không ạ?",
        "Hủy lịch giúp tôi được không",
    ],
)
@pytest.mark.parametrize("proposed_id", [APPT_1_ID, None], ids=["model-propose", "text-only"])
def test_a_polite_cancel_request_creates_a_card(message: str, proposed_id: str | None) -> None:
    result = _run_cancel_turn(message, [APPT_1], proposed_id=proposed_id)
    assert result.proposal is not None
    assert result.proposal.arguments["appointmentId"] == APPT_1_ID


@pytest.mark.parametrize(
    "message",
    [
        "Can you cancel my appointment without a fee?",
        "Could you tell me how late I can cancel?",
        "Could you cancel my appointment until what time?",
        "Can you not cancel my appointment?",
        "Could you cancel my 2pm appointment?",
        "Can I cancel my appointment?",
        "Bạn hủy lịch giúp mình có mất phí không?",
        "Bạn hủy lịch miễn phí được không?",
        "Bạn hủy lịch trước 2 tiếng được không?",
        "Bạn đừng hủy lịch giúp mình được không?",
        "Tôi hủy lịch được không?",
    ],
)
@pytest.mark.parametrize("proposed_id", [APPT_1_ID, None], ids=["model-propose", "text-only"])
def test_a_wrapped_question_or_negation_creates_no_card(message: str, proposed_id: str | None) -> None:
    result = _run_cancel_turn(message, [APPT_1], proposed_id=proposed_id)
    assert result.proposal is None


# ---------------------------------------------------------------------------
# Every page of appointments is read before "there is only one"
# ---------------------------------------------------------------------------


def _paged_scheduling(pages: list[list[dict[str, Any]]]) -> SchedulingClient:
    def handler(req: httpx.Request) -> httpx.Response:
        index = int(req.url.params.get("_page_token", "0"))
        bundle: dict[str, Any] = {"entry": [{"resource": a} for a in pages[index]]}
        if index + 1 < len(pages):
            bundle["link"] = [{"relation": "next", "url": f"/fhir/Appointment?_page_token={index + 1}"}]
        return httpx.Response(200, json=bundle)

    http = httpx.Client(transport=httpx.MockTransport(handler))
    return SchedulingClient("http://scheduling", lambda: "token", http)


@pytest.mark.parametrize("message", ["Cancel my appointment", "Hủy lịch giúp tôi"])
def test_a_second_appointment_on_a_later_page_is_seen(message: str) -> None:
    class StubRouter:
        def complete(self, *a: Any, **kw: Any) -> RouterResult:
            return RouterResult(answered=True, text="ok", tool_calls=())

    scheduling = _paged_scheduling([[PAST_APPT, APPT_1], [APPT_2]])
    result = service.run_turn(StubRouter(), scheduling, "patient-1", [], message)  # type: ignore[arg-type]
    assert result.proposal is None
    assert result.cancel_choices == [APPT_1_ID, APPT_2_ID]


def test_too_many_pages_is_an_error_not_a_partial_list() -> None:
    with pytest.raises(ShpError):
        _paged_scheduling([[APPT_1], [APPT_2]]).my_appointments("patient-1", max_pages=1)


@pytest.mark.parametrize(
    "model_text",
    [
        "Mình đã hủy lịch khám của bạn thành công.",
        "Mình đã chuẩn bị hủy lịch khám cho bạn.",
        "Your appointment has been cancelled successfully.",
        "I've prepared your cancellation.",
        "I cancelled your appointment.",
    ],
)
def test_text_only_cancel_claim_without_target_is_replaced(model_text: str) -> None:
    result = _run_cancel_turn("Lịch hẹn của tôi thế nào?", [APPT_1], model_text=model_text)
    assert result.proposal is None
    assert result.reply == NO_CARD_REPLY


@pytest.mark.parametrize("proposed_id", [APPT_1_ID, FOREIGN_ID, None])
def test_foreign_id_is_explicitly_refused_with_one_own_booking(proposed_id: str | None) -> None:
    result = _run_cancel_turn(f"Hủy lịch {FOREIGN_ID}", [APPT_1], proposed_id=proposed_id)
    assert result.proposal is None
    assert "không tìm thấy lịch hẹn được yêu cầu" in result.reply.lower()


@pytest.mark.parametrize(
    "message", ["Hủy 2 lịch", "Huy 2 lich", "Cancel 2 appointments", "Hủy 2 cái lịch", "Hủy 2 cái", "Hủy 2 mục"]
)
def test_quantity_is_not_an_appointment_list_index(message: str) -> None:
    result = _run_cancel_turn(message, [APPT_1, APPT_2], prior_cancel_choices=[APPT_1_ID, APPT_2_ID])
    assert result.proposal is None


@pytest.mark.parametrize("message", ["Hủy bớt lịch", "Huy bot lich", "Hủy lịch My", "Huy lich my"])
def test_non_identifying_wording_does_not_select_single_booking(message: str) -> None:
    result = _run_cancel_turn(message, [APPT_1])
    assert result.proposal is None


@pytest.mark.parametrize(
    "text",
    [
        "Nếu bạn đồng ý, hãy bấm Xác nhận bên dưới.",
        "Nếu bạn muốn hủy, mình đã chuẩn bị thẻ hủy bên dưới.",
        "If you want to proceed, I have prepared a confirmation card below.",
        "Sau khi kiểm tra, mình đã tạo thẻ xác nhận hủy lịch bên dưới.",
        "Trước khi bấm Xác nhận bên dưới, vui lòng kiểm tra lại thông tin.",
        "Sau khi kiểm tra, mình đã hủy lịch của bạn.",
        "Bạn không mất phí. Đã hủy lịch của bạn.",
        "Lịch khám với BS. Lê Minh Quân đã được hủy.",
        "Đã hủy lịch khám của bạn.",
        "Dạ, đã hủy lịch khám của bạn.",
        "Vâng, đã hủy lịch khám của bạn.",
        "- Đã hủy lịch khám của bạn.",
    ],
)
def test_claims_card_explicit_and_sentence_boundary_regressions(text: str) -> None:
    assert claims_card(text)


@pytest.mark.parametrize(
    "text",
    [
        "Nếu lịch đã được hủy trước 24h thì không mất phí.",
        "Nếu bạn muốn, mình đã hủy lịch cho bạn.",
        "Unless the appointment was cancelled earlier, a fee applies.",
    ],
)
def test_claims_card_conditional_completion_not_claim(text: str) -> None:
    assert not claims_card(text)


@pytest.mark.parametrize("message", ["Hủy 2 dòng", "Hủy 2 số", "Hủy 2 items", "Hủy 2 rows"])
def test_quantity_with_other_list_nouns_is_not_index(message: str) -> None:
    result = _run_cancel_turn(message, [APPT_1, APPT_2], prior_cancel_choices=[APPT_1_ID, APPT_2_ID])
    assert result.proposal is None
