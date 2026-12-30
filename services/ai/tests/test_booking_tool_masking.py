"""The booking tool results as an external model sees them. Synthetic names only."""

import json

import httpx

from shp_ai.booking.scheduling import SchedulingClient
from shp_ai.booking.service import _tool_result_message, format_slot, run_turn
from shp_ai.booking.tools import LIST_DOCTORS
from shp_platform.llm import ChainStep, ChatMessage, FakeProvider, Router, TaskConfig, ToolCall

from .test_booking import APPOINTMENT_ID, SLOT_ID, scheduling_mock

TASKS = {"booking-agent": TaskConfig(chain=[ChainStep("deepseek", "deepseek-chat")], final_fallback="booking-form")}
PATIENT_ID = "66666666-6666-4666-8666-666666666666"
DOCTOR_ID = "55555555-5555-4555-8555-555555555555"
DOCTORS = [{"practitionerId": DOCTOR_ID, "name": "BS. Trần Văn Bình"}]
START = "2026-12-10T08:30:00+07:00"


def through_router(payload: object, patient: str) -> tuple[str, str]:
    """(what the model receives, the model repeating it, after restoring)"""
    ds = FakeProvider("deepseek", reply=lambda msgs: msgs[-1].content)
    messages = [ChatMessage("user", "tìm lịch"), _tool_result_message("c1", payload)]
    result = Router([ds], TASKS).complete("booking-agent", messages, {"PERSON": [patient]})
    return ds.received[0][1].content, result.text


def slot_payload() -> dict[str, object]:
    option = format_slot(
        {"id": SLOT_ID, "start": START, "practitioner": DOCTOR_ID},
        {DOCTOR_ID: DOCTORS[0]["name"]},
        "cardiology",
    )
    return {
        "totalMatchingFreeSlots": 1,
        "doctorsInSpecialty": DOCTORS,
        "slots": [{"slotId": option.slot_id, "when": option.label}],
    }


def test_slot_list_keeps_the_doctor_names_and_ids() -> None:
    sent, _ = through_router(slot_payload(), "Nguyễn Thị Hoà")
    assert json.loads(sent) == slot_payload()
    assert "BS. Trần Văn Bình" in sent


def test_a_doctor_who_shares_the_patients_name_is_masked_and_restored_with_ids_intact() -> None:
    sent, repeated = through_router(slot_payload(), "Trần Văn Bình")
    data = json.loads(sent)
    assert data["doctorsInSpecialty"] == [{"practitionerId": DOCTOR_ID, "name": "BS. [PERSON_1]"}]
    assert data["slots"][0]["slotId"] == SLOT_ID and data["slots"][0]["when"].endswith("BS. [PERSON_1]")
    assert json.loads(repeated) == slot_payload()


def test_appointment_list_is_sent_byte_identical_with_its_dates() -> None:
    item = {
        "appointmentId": APPOINTMENT_ID,
        "start": START,
        "when": "Thứ Năm, 10/12/2026 lúc 08:30",
        "specialty": "cardiology",
        "doctor": "BS. Trần Văn Bình",
    }
    payload = {"appointments": [item]}
    sent, repeated = through_router(payload, "Nguyễn Thị Hoà")
    assert sent == repeated == _tool_result_message("c1", payload).content


def test_slot_list_is_sent_byte_identical() -> None:
    sent, _ = through_router(slot_payload(), "Nguyễn Thị Hoà")
    assert sent == _tool_result_message("c1", slot_payload()).content


def test_a_booking_turn_sends_no_phone_number_from_a_tool_result() -> None:
    phone = "0912345678"

    def clinical(req: httpx.Request) -> httpx.Response:
        if req.url.path == "/fhir/PractitionerRole":
            role = {
                "resourceType": "PractitionerRole",
                "practitioner": {"reference": f"Practitioner/{DOCTOR_ID}"},
                "specialty": [{"coding": [{"code": "cardiology"}]}],
            }
            return httpx.Response(200, json={"entry": [{"resource": role}]})
        practitioner = {"resourceType": "Practitioner", "id": DOCTOR_ID, "name": [{"text": f"BS. Lê Minh {phone}"}]}
        return httpx.Response(200, json={"entry": [{"resource": practitioner}]})

    call = ToolCall("c1", LIST_DOCTORS, json.dumps({"specialty": "cardiology"}))
    ds = FakeProvider(
        "deepseek",
        tool_reply=lambda msgs: None if msgs[-1].role == "tool" else (call,),
        reply=lambda msgs: "Bạn muốn khám ngày nào?",
    )
    scheduling = SchedulingClient(
        "http://scheduling.test",
        lambda: "token",
        http=scheduling_mock(),
        clinical_url="http://clinical.test",
        clinical_http=httpx.Client(transport=httpx.MockTransport(clinical)),
    )
    run_turn(Router([ds], TASKS), scheduling, PATIENT_ID, [], "khoa tim mạch có bác sĩ nào?")
    everything = "\n".join(m.content for turn in ds.received for m in turn)
    assert len(ds.received) == 2 and phone not in everything
    assert DOCTOR_ID in ds.received[1][-1].content and "[PHONE_1]" in ds.received[1][-1].content
