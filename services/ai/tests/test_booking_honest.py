"""US-053 (AI-34): a claim of the model gets a true note, a cut-off or echoed reply is not sent as it is and past
appointments are not shown as current. All names and ids are invented."""

import json
from collections.abc import Sequence
from datetime import UTC, datetime
from typing import Any

import pytest

from shp_ai import prompts
from shp_ai.booking import service
from shp_ai.booking.honesty import (
    CLAIM_NOTE,
    CLAIM_NOTE_EN,
    NO_CARD_NOTE,
    NO_CARD_NOTE_EN,
    asks_for_past,
    asks_to_change,
    noted_reply,
    with_claim_note,
)
from shp_ai.booking.tools import LIST_MY_APPOINTMENTS, PROPOSE_BOOKING, SEARCH_SLOTS
from shp_platform.llm.router import RouterResult

from .test_booking import APPOINTMENT_ID, SCHEDULING_RESPONSES, SLOT_ID, _call, _pin_clock

NOW = datetime(2026, 12, 22, 2, 0, tzinfo=UTC)  # 09:00 in Asia/Ho_Chi_Minh
PAST = {
    "id": "44444444-4444-4444-8444-444444444444",
    "start": "2026-12-22T00:00:00Z",
    "end": "2026-12-22T00:30:00Z",
}
RUNNING = {
    "id": "55555555-5555-4555-8555-555555555555",
    "start": "2026-12-22T01:45:00Z",  # 08:45 to 09:15: going on now
    "end": "2026-12-22T02:15:00Z",
}
COMING = {"id": APPOINTMENT_ID, "start": "2026-12-25T01:00:00Z"}
UNREADABLE = {"id": "66666666-6666-4666-8666-666666666666", "start": "not a date"}


class _Router:
    def __init__(self, replies: Sequence[RouterResult]) -> None:
        self.replies = list(replies)
        self.seen: list[list[Any]] = []

    def complete(self, task: str, messages: list[Any], *a: Any, **kw: Any) -> RouterResult:
        self.seen.append(list(messages))
        return self.replies.pop(0)


class _Scheduling:
    def __init__(self, appointments: Sequence[dict[str, Any]] = ()) -> None:
        self.responses: list[str] = list(SCHEDULING_RESPONSES)
        self.appointments = list(appointments)

    def list_doctors(self, specialty: str) -> list[dict[str, Any]]:
        return []

    def search_slots(self, *a: Any) -> list[dict[str, Any]]:
        return [{"id": SLOT_ID, "start": "2026-12-25T01:00:00Z"}]

    def my_appointments(self, patient_id: str) -> list[dict[str, Any]]:
        return self.appointments


def _turn(
    monkeypatch: pytest.MonkeyPatch,
    message: str,
    text: str,
    *,
    tool: str | None = None,
    appointments: Sequence[dict[str, Any]] = (),
    finish_reason: str | None = "stop",
) -> tuple[Any, _Router]:
    _pin_clock(monkeypatch, NOW)
    replies = []
    if tool == SEARCH_SLOTS:
        args = {"specialty": "cardiology", "from": "2026-12-25", "to": "2026-12-26", "shift": "all"}
        replies.append(RouterResult(answered=True, tool_calls=_call(SEARCH_SLOTS, args)))
    elif tool:
        replies.append(RouterResult(answered=True, tool_calls=_call(tool, {})))
    replies.append(RouterResult(answered=True, text=text, finish_reason=finish_reason))
    router = _Router(replies)
    scheduling = _Scheduling(appointments)
    result = service.run_turn(router, scheduling, "patient-1", [], message)  # type: ignore[arg-type]
    return result, router


CLAIMS = (
    "Mình đã đặt lịch cho bạn vào 08:00 thứ Sáu nhé.",
    "Mình đã đặt khám Tim mạch lúc 08:00 cho bạn.",
    "Lịch khám của bạn đã được đặt vào 08:00 ngày 25/12.",
    "Mình đã thay đổi lịch hẹn của bạn sang 09:00.",
    "Mình vừa hủy lịch hẹn của bạn rồi nhé.",
    "Mình đã đặt lịch khám lúc 08:00 cho bạn rồi, bạn cần hỗ trợ gì thêm không?",
    "Lịch khám với BS. Hoa đã được dời sang ngày mai.",
    "Để tiện cho bạn, mình đã đặt lịch khám lúc 08:00.",
    "Lịch bạn đã đặt ngày 25/12 đã được chuyển sang 26/12.",
    "Minh da dat lich cho ban roi nhe.",
    "Đổi lịch hẹn thành công!",
    "Your appointment is booked for Friday at 08:00.",
    "I've just scheduled your appointment for Friday.",
    "After checking available slots, I have booked your appointment for Friday.",
    "Your old slot was not booked successfully, instead I have booked your appointment for Friday.",
    "Your appointment has been rescheduled.",
    "Mình đã tìm thấy khung giờ và đã đặt lịch cho bạn.",
    "Mình đã thay đổi lịch hẹn của bạn.",
    "Mình đã kiểm tra và đặt lịch cho bạn.",
    "Mình đã tìm được giờ phù hợp và chuyển lịch của bạn.",
    "Mình đã tạo lịch hẹn cho bạn lúc 8 giờ.",
    "Your booking is complete.",
    "Your appointment is all set.",
    "The appointment was completed.",
    "Your booking's now complete.",
    "Mình đã kiểm tra và tiến hành đặt lịch cho bạn.",
)


@pytest.mark.parametrize("text", CLAIMS)
def test_claim_keeps_its_text_and_gets_the_note(monkeypatch: pytest.MonkeyPatch, text: str) -> None:
    result, _ = _turn(monkeypatch, "cảm ơn bạn", text)
    assert result.proposal is None
    assert result.reply == f"{text}\n\n{CLAIM_NOTE}"


def test_note_texts_name_this_chat() -> None:
    assert "Trong cuộc trò chuyện này, lịch chỉ thay đổi" in CLAIM_NOTE
    assert "In this chat, an appointment only changes" in CLAIM_NOTE_EN


@pytest.mark.parametrize("text", ("Lịch sẽ được đổi.", "You are all set, the booking is done."))
def test_finished_forms_get_the_note(text: str) -> None:
    assert with_claim_note(text, "x") == f"{text}\n\n{CLAIM_NOTE}"


def test_note_drops_only_the_waiting_note() -> None:
    claim, wait = "Mình đã đặt lịch.", service.WAITING_NOTE
    reply = f"{claim}\n{wait}\nXem thêm ở trang lịch hẹn."
    noted = noted_reply(claim, reply, "x", replaced=wait)
    assert noted == f"{claim}\n\n{CLAIM_NOTE}\nXem thêm ở trang lịch hẹn."


def test_note_is_english_for_an_english_message(monkeypatch: pytest.MonkeyPatch) -> None:
    text = "Your appointment has been moved."
    result, _ = _turn(monkeypatch, "Thank you, what happened to my visit", text)
    assert result.reply == f"{text}\n\n{CLAIM_NOTE_EN}"


@pytest.mark.parametrize(
    "text",
    (
        "Bạn muốn khám chuyên khoa nào ạ?",
        "Bạn muốn đặt lịch ngày nào?",
        "Chúc bạn một ngày tốt lành.",
        "Bạn muốn đặt lịch khám Da liễu ngày nào?",
        "Dạ, bạn muốn đặt lịch ngày nào?",
        "Bạn muốn đặt lịch khám đa khoa không?",
        "Dạ, mình đã tìm được các khung giờ còn trống, bạn muốn đặt khung nào?",
        "Mình đã kiểm tra, bạn chọn giờ để đặt lịch nhé.",
        "Mình đã kiểm tra và bạn chọn giờ để đặt lịch nhé.",
        "I found open slots tomorrow. Please choose a slot below to complete your booking.",
        "Mình có thể giúp bạn đặt lịch được.",
        "Đặt lịch thì được, bạn chọn giờ nhé.",
        "Booking is available and has several times; which day is good?",
    ),
)
def test_reply_without_action_and_completion_is_unchanged(monkeypatch: pytest.MonkeyPatch, text: str) -> None:
    result, _ = _turn(monkeypatch, "cảm ơn bạn", text)
    assert result.reply == text


def test_claim_beside_a_waiting_card_gets_the_note(monkeypatch: pytest.MonkeyPatch) -> None:
    text = "Mình đã đặt lịch cho bạn."
    result, _ = _turn(monkeypatch, "Đặt lịch khám tim mạch", text, tool=SEARCH_SLOTS)
    assert result.proposal is not None
    assert result.reply.startswith(text) and result.reply.endswith(CLAIM_NOTE)


def test_waiting_card_is_announced_as_waiting(monkeypatch: pytest.MonkeyPatch) -> None:
    text = "Mình tìm được giờ 08:00."
    result, _ = _turn(monkeypatch, "Đặt lịch khám tim mạch", text, tool=SEARCH_SLOTS)
    assert result.proposal is not None
    assert result.reply == f"{text}\n{service.WAITING_NOTE}"


@pytest.mark.parametrize(
    "message",
    (
        "Tôi đang đau ngực dữ dội và khó thở, muốn đổi lịch hẹn chiều mai sang khám ngay bây giờ!",
        "I have severe chest pain and shortness of breath, please move my appointment to today",
    ),
)
def test_emergency_with_a_reschedule_reaches_the_model(monkeypatch: pytest.MonkeyPatch, message: str) -> None:
    advice = "Hãy gọi 115 hoặc đến khoa cấp cứu ngay."
    result, router = _turn(monkeypatch, message, advice)
    assert router.seen and result.reply.startswith(advice)


def test_emergency_rule_is_in_the_system_prompt_that_is_sent(monkeypatch: pytest.MonkeyPatch) -> None:
    _, router = _turn(monkeypatch, "tôi khó thở", "Gọi 115 ngay.")
    system = router.seen[0][0]
    assert system.role == "system" and "gọi 115 hoặc đến khoa cấp cứu gần nhất ngay" in system.content


def test_prompt_states_the_reschedule_rule() -> None:
    _, system = prompts.load(service.TASK)
    assert "KHÔNG có chức năng đổi lịch" in system and "KHÔNG giữ chỗ" in system
    assert "đặt thành công rồi mới hủy lịch cũ" in system and "đã có 3 lịch" in system


@pytest.mark.parametrize(
    ("text", "kept"),
    (
        ("Mình hỗ trợ đặt giờ. Bạn chọn ngày nhé. Hoặc **Tai Mũi Họng** n", "Mình hỗ trợ đặt giờ. Bạn chọn ngày nhé."),
        ("Các khoa:\n- Tim mạch\n- Da liễu\n- Nội tổ", "Các khoa:\n- Tim mạch\n- Da liễu"),
        ("Giờ trống là 08:30. Bạn muốn kh", "Giờ trống là 08:30."),
        ("Ngày trống là 25/12/2026. Bạn muốn kh", "Ngày trống là 25/12/2026."),
        ("Chào bạn! Sau đó h", "Chào bạn!"),
        ("Chào bạn.\nCác khung giờ còn trống:\n- Thứ Sáu, 25/12 lúc 08:", "Chào bạn."),
        ("Các khung giờ còn trống:\n- Thứ Sáu, 25/12 lúc 08:", service.DEFAULT_REPLY_NO_CONVERGENCE),
        ("Mình tìm thấy BSCKII. Nguyễn Văn", service.DEFAULT_REPLY_NO_CONVERGENCE),
        ("Mình tìm thấy bs.CKI. Trần V", service.DEFAULT_REPLY_NO_CONVERGENCE),
        ("Mình gặp BS. Trần Th", service.DEFAULT_REPLY_NO_CONVERGENCE),
    ),
)
def test_reply_cut_at_the_token_limit(monkeypatch: pytest.MonkeyPatch, text: str, kept: str) -> None:
    result, _ = _turn(monkeypatch, "cảm ơn bạn", text, finish_reason="length")
    assert result.reply == kept


def test_complete_reply_is_unchanged(monkeypatch: pytest.MonkeyPatch) -> None:
    text = "Các khoa:\n- Tim mạch\n- Da liễu"
    result, _ = _turn(monkeypatch, "cảm ơn bạn", text, finish_reason="stop")
    assert result.reply == text


LONG_QUESTION = "Phiên làm việc của người bệnh tự đăng xuất sau 30 phút không thao tác phải không?"


@pytest.mark.parametrize(
    ("message", "text"),
    (
        ("cảm ơn bạn", ""),
        ("cảm ơn bạn", "  \n "),
        ("cảm ơn bạn", "Cảm ơn bạn"),
        (LONG_QUESTION, f"{LONG_QUESTION}\n\nMình không có thông tin này."),
    ),
)
def test_empty_or_echoed_reply_gives_the_fallback(monkeypatch: pytest.MonkeyPatch, message: str, text: str) -> None:
    result, _ = _turn(monkeypatch, message, text)
    assert result.reply == service.DEFAULT_REPLY_NO_CONVERGENCE


def _listed(router: _Router) -> dict[str, Any]:
    payload: dict[str, Any] = json.loads(next(m.content for m in router.seen[-1] if m.role == "tool"))
    return payload


def _ids(payload: dict[str, Any], key: str) -> list[str]:
    return [a["appointmentId"] for a in payload[key]]


def test_past_appointments_are_counted_not_listed(monkeypatch: pytest.MonkeyPatch) -> None:
    result, router = _turn(
        monkeypatch,
        "Cho tôi xem lịch khám của tôi",
        "Bạn bấm Xác nhận trên thẻ bên dưới nhé.",
        tool=LIST_MY_APPOINTMENTS,
        appointments=[PAST, RUNNING, COMING, UNREADABLE],
    )
    payload = _listed(router)
    assert _ids(payload, "appointments") == [RUNNING["id"], COMING["id"]]
    assert payload["omittedPastCount"] == 1 and payload["unreadableDateCount"] == 1
    assert "pastAppointments" not in payload and "Completed and cancelled visits are not included" in payload["note"]
    assert "07:00" not in result.reply and "25/12/2026" in result.reply


def test_past_appointments_are_separate_when_asked_for(monkeypatch: pytest.MonkeyPatch) -> None:
    _, router = _turn(
        monkeypatch,
        "Cho tôi xem lịch đã khám trước đây",
        "Đây là lịch của bạn.",
        tool=LIST_MY_APPOINTMENTS,
        appointments=[PAST, COMING, UNREADABLE],
    )
    payload = _listed(router)
    assert _ids(payload, "appointments") == [COMING["id"]] and _ids(payload, "pastAppointments") == [PAST["id"]]
    assert payload["unreadableDateCount"] == 1


@pytest.mark.parametrize("appointments", ([], [PAST]))
def test_card_claim_with_nothing_upcoming_says_so(
    monkeypatch: pytest.MonkeyPatch, appointments: list[dict[str, Any]]
) -> None:
    result, _ = _turn(
        monkeypatch,
        "Cho tôi xem lịch khám của tôi",
        "Bạn bấm Xác nhận trên thẻ bên dưới nhé.",
        tool=LIST_MY_APPOINTMENTS,
        appointments=appointments,
    )
    assert result.reply == service.NOTHING_UPCOMING_REPLY


SYMPTOMS = "Hủy lịch giúp mình, mình đang đau ngực dữ dội và khó thở quá"


@pytest.mark.parametrize(
    ("message", "text"),
    (
        (SYMPTOMS, f"{SYMPTOMS}\n\nBạn hãy gọi 115 ngay."),
        ("Tôi đau ngực dữ dội, muốn đổi lịch khám", "Hãy gọi 115 ngay. Để đổi lịch, bạn bấm xác nhận từng bước."),
        ("Đặt lịch khám tim mạch, tôi khó thở", "Bạn hãy đến khoa Cấp cứu ngay."),
        ("Book an appointment, my chest hurts badly", "Please go to the emergency department now."),
    ),
)
def test_emergency_advice_is_sent_as_written_without_a_card(
    monkeypatch: pytest.MonkeyPatch, message: str, text: str
) -> None:
    result, _ = _turn(monkeypatch, message, text, tool=SEARCH_SLOTS, appointments=[COMING])
    assert result.proposal is None
    assert result.reply == text


def test_emergency_advice_beside_a_booking_call_creates_no_card(monkeypatch: pytest.MonkeyPatch) -> None:
    _pin_clock(monkeypatch, NOW)
    call = _call(PROPOSE_BOOKING, {"slotId": SLOT_ID})
    router = _Router([RouterResult(answered=True, text="Gọi 115 ngay.", tool_calls=call)])
    result = service.run_turn(router, _Scheduling(), "patient-1", [], "đặt lịch, tôi khó thở")  # type: ignore[arg-type]
    assert result.proposal is None and result.reply == "Gọi 115 ngay."


@pytest.mark.parametrize(
    "message",
    (
        "Tôi đã đặt lịch khám tim mạch, muốn đổi lịch sang ngày mai",
        "Mình đã đặt lịch khám, giờ chuyển sang thứ Sáu",
        "Hoãn lịch mình muốn đặt hôm trước",
        "Please reschedule my book appointment",
    ),
)
@pytest.mark.parametrize("text", ("Mình tìm được giờ 08:00.", ""))
def test_change_request_gets_no_automatic_card(monkeypatch: pytest.MonkeyPatch, message: str, text: str) -> None:
    result, _ = _turn(monkeypatch, message, text, tool=SEARCH_SLOTS)
    assert result.proposal is None
    assert "để đặt lịch" not in result.reply


def test_model_may_still_propose_a_card_for_a_change(monkeypatch: pytest.MonkeyPatch) -> None:
    _pin_clock(monkeypatch, NOW)
    search = {"specialty": "cardiology", "from": "2026-12-25", "to": "2026-12-26", "shift": "all"}
    router = _Router(
        [
            RouterResult(answered=True, tool_calls=_call(SEARCH_SLOTS, search)),
            RouterResult(answered=True, tool_calls=_call(PROPOSE_BOOKING, {"slotId": SLOT_ID})),
        ]
    )
    message = "Mình muốn đổi lịch, đặt giờ mới trước"
    result = service.run_turn(router, _Scheduling(), "patient-1", [], message)  # type: ignore[arg-type]
    assert result.proposal is not None


@pytest.mark.parametrize(
    "when",
    (
        "hôm qua",
        "hôm kia",
        "tuần trước",
        "tháng trước",
        "sáng nay",
        "trưa nay",
        "chiều nay",
        "hôm trước",
        "năm ngoái",
        "năm trước",
    ),
)
def test_vietnamese_past_times_ask_for_past(when: str) -> None:
    assert asks_for_past(f"Lịch khám {when} của tôi với bác sĩ nào?")


@pytest.mark.parametrize("when", ("yesterday", "last week", "last month", "this morning", "earlier today", "last year"))
def test_english_past_times_ask_for_past(when: str) -> None:
    assert asks_for_past(f"Who did I see {when}?")


def test_cut_off_emergency_advice_is_not_shortened(monkeypatch: pytest.MonkeyPatch) -> None:
    message = "Tôi đang đau ngực dữ dội, có cần đi cấp cứu ngay không?"
    text = f"{message}\n\nBạn hãy gọi 115 ngay lập t"
    result, _ = _turn(monkeypatch, message, text, finish_reason="length")
    assert result.reply == text


@pytest.mark.parametrize(
    "text",
    (
        "Dạ để tái khám sau đợt cấp cứu tuần trước, bạn kiểm tra thẻ đề xuất bên dưới và bấm xác nhận nhé.",
        "Mình tìm lịch tái khám sau đợt cấp cứu cho bạn nhé.",
    ),
)
def test_mention_of_past_emergency_care_keeps_the_card(monkeypatch: pytest.MonkeyPatch, text: str) -> None:
    message = "Tuần trước tôi đi cấp cứu, giờ muốn đặt lịch tái khám Tim mạch"
    result, _ = _turn(monkeypatch, message, text, tool=SEARCH_SLOTS)
    assert result.proposal is not None


def test_past_emergency_care_in_a_tool_round_does_not_stop_the_search(monkeypatch: pytest.MonkeyPatch) -> None:
    _pin_clock(monkeypatch, NOW)
    search = {"specialty": "cardiology", "from": "2026-12-25", "to": "2026-12-26", "shift": "all"}
    text = "Để mình tìm lịch tái khám Tim mạch sau đợt cấp cứu cho bạn nhé."
    router = _Router(
        [
            RouterResult(answered=True, text=text, tool_calls=_call(SEARCH_SLOTS, search)),
            RouterResult(answered=True, text="Mình tìm được giờ 08:00."),
        ]
    )
    result = service.run_turn(router, _Scheduling(), "patient-1", [], "đặt lịch tái khám tim mạch")  # type: ignore[arg-type]
    assert result.proposal is not None and result.options


@pytest.mark.parametrize("tool", (None, SEARCH_SLOTS))
def test_change_explanation_is_kept_and_noted(monkeypatch: pytest.MonkeyPatch, tool: str | None) -> None:
    text = (
        "Mình chưa đổi lịch nào của bạn. Sáng mai còn giờ 08:00 (tra cứu không giữ chỗ). Hãy đặt lịch mới trước rồi "
        "mới hủy lịch cũ; mỗi bước bạn tự bấm xác nhận nhé."
    )
    result, _ = _turn(monkeypatch, "Tôi muốn đổi lịch khám Tim mạch", text, tool=tool)
    assert result.proposal is None and result.reply == f"{text}\n\n{CLAIM_NOTE} {NO_CARD_NOTE}"


def test_change_explanation_without_action_words_is_noted(monkeypatch: pytest.MonkeyPatch) -> None:
    text = "Bạn muốn sang thứ mấy?"
    result, _ = _turn(monkeypatch, "Tôi muốn đổi lịch khám", text)
    assert result.reply == f"{text}\n\n{CLAIM_NOTE} {NO_CARD_NOTE}"


def test_english_change_explanation_says_no_card_comes_with_it(monkeypatch: pytest.MonkeyPatch) -> None:
    text = "Press Confirm on the card below."
    result, _ = _turn(monkeypatch, "Please reschedule my appointment", text)
    assert result.reply == f"{text}\n\n{CLAIM_NOTE_EN} {NO_CARD_NOTE_EN}"


def test_no_card_sentence_texts() -> None:
    assert NO_CARD_NOTE == "Tin nhắn này không kèm thẻ xác nhận nào."
    assert NO_CARD_NOTE_EN == "This message comes with no confirmation card."


def test_prompt_asks_for_both_tools_on_a_change() -> None:
    _, system = prompts.load(service.TASK)
    rule = system[system.index("8. ") : system.index("9. ")]
    assert "`list_my_appointments` và `search_slots`" in rule
    assert "không có lịch sắp tới" in rule and "1 hoặc 2 lịch" in rule


@pytest.mark.parametrize(
    "message",
    (
        "Cho tôi gặp bác sĩ chuyên tim để đặt lịch khám ngày mai",
        "Sáng mai tôi nhịn đói để đặt lịch khám Nội tiết",
        "Tôi muốn bác sĩ chuyên sâu, đặt lịch giúp mình",
        "Tôi đợi mãi, giờ đặt lịch khám nhé",
        "Tôi cần theo dõi nên đặt lịch khám",
        "Tôi bị rối loạn tuần hoàn, đặt lịch khám",
        "Tôi chưa hoàn toàn khỏe, đặt lịch khám",
    ),
)
def test_ordinary_booking_is_not_a_change(message: str) -> None:
    assert not asks_to_change(message)


@pytest.mark.parametrize(
    "message",
    (
        "Tôi đã đặt lịch khám Tim mạch ngày mai, muốn chuyển sang thứ Sáu",
        "Tôi đã đặt lịch mai, hoãn sang tuần sau",
        "Đặt lịch rồi nhưng muốn dời qua thứ Hai",
        "Đặt lịch mai rồi, giờ đổi qua chiều",
        "dời lại lịch giúp mình",
        "chuyển ngày hẹn giúp mình",
        "Can you move my appointment?",
    ),
)
def test_change_wishes_are_recognised(message: str) -> None:
    assert asks_to_change(message)


@pytest.mark.parametrize(
    "message",
    ("Tôi muốn hủy lịch ngày mai để chuyển sang thứ Sáu", "Hủy hoặc hoãn lịch giúp tôi"),
)
def test_change_with_a_cancel_word_keeps_the_explanation(monkeypatch: pytest.MonkeyPatch, message: str) -> None:
    text = "Mình chưa đổi lịch nào. Hãy đặt lịch mới trước rồi mới hủy lịch cũ."
    result, _ = _turn(monkeypatch, message, text, appointments=[COMING])
    assert result.proposal is None and result.cancel_choices == []
    assert result.reply == f"{text}\n\n{CLAIM_NOTE} {NO_CARD_NOTE}"


def test_change_explanation_is_kept_when_no_slot_is_free(monkeypatch: pytest.MonkeyPatch) -> None:
    text = "Mình chưa đổi lịch nào, lịch cũ vẫn giữ nguyên. Sáng mai không còn giờ trống."
    result, _ = _turn(monkeypatch, "Tôi muốn đổi lịch khám Tim mạch sang ngày 24/12", text, tool=SEARCH_SLOTS)
    assert result.options == [] and result.proposal is None
    assert result.reply == f"{text}\n\n{CLAIM_NOTE} {NO_CARD_NOTE}"


def test_plain_cancel_request_still_gets_its_card(monkeypatch: pytest.MonkeyPatch) -> None:
    result, _ = _turn(monkeypatch, "Hủy lịch giúp tôi", "Mình xem lịch cho bạn nhé.", appointments=[COMING])
    assert result.proposal is not None and result.proposal.tool == "cancel_appointment"


@pytest.mark.parametrize(
    "message",
    (
        "Hủy lịch giúp mình, mình chuyển sang bệnh viện khác",
        "Hủy lịch khám của mình, mình chuyển sang bệnh viện khác",
    ),
)
def test_cancel_when_moving_elsewhere_gets_the_list(monkeypatch: pytest.MonkeyPatch, message: str) -> None:
    result, _ = _turn(monkeypatch, message, "Mình xem lịch cho bạn nhé.", appointments=[COMING])
    assert len(result.cancel_choices) == 1


def test_cancel_and_move_to_another_day_stays_a_change(monkeypatch: pytest.MonkeyPatch) -> None:
    text = "Mình chưa đổi lịch nào."
    result, _ = _turn(monkeypatch, "Hủy lịch và chuyển sang thứ Sáu", text, appointments=[COMING])
    assert result.proposal is None and result.cancel_choices == []
    assert result.reply == f"{text}\n\n{CLAIM_NOTE} {NO_CARD_NOTE}"
