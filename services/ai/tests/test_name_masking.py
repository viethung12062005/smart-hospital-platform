"""AIP-14: names of the people involved are masked before any call to an LLM provider, restored in the answer, and no
model is called when they cannot be looked up."""

import json
import logging
import re
import unicodedata
from collections.abc import Sequence
from typing import Any

import httpx
import pytest

from shp_ai.booking.tools import PROPOSE_BOOKING
from shp_ai.directory import ClinicalDirectory, StaticDirectory
from shp_ai.kb.service import NewDocument
from shp_platform.errors import ShpError
from shp_platform.llm import ChatMessage, FakeProvider, ToolCall
from shp_platform.security import Principal

from .conftest import DOCTOR, PATIENT, bearer, fake_providers
from .test_assistant import ASK, MD, grounded, indexed
from .test_assistant_stream import stream, tokens_after_last_reset
from .test_booking import CHAT, SLOT_ID, scheduling_mock
from .test_summary import PID, FakeExchanger

DOCTOR_NAME = "Trần Văn Bình"
PATIENT_NAME = "Nguyễn Thị Hoà"
QUESTION = "Chỉ định chuyển tuyến khi tăng huyết áp từ 180/110 mmHg là gì, chuyển tuyến tăng huyết áp?"


class NamedDirectory(StaticDirectory):
    def __init__(self, fail: bool = False) -> None:
        super().__init__({"dr-cardio": ("cardiology",)})
        self._fail = fail

    def names(self, principal: Principal) -> tuple[str, ...]:
        if self._fail:
            raise ShpError("dependency-unavailable")
        return (DOCTOR_NAME,) if principal.subject == "dr-cardio" else (PATIENT_NAME,)


def sent(*providers: FakeProvider) -> str:
    return "\n".join(m.content for p in providers for call in p.received for m in call)


def greeting(msgs: Sequence[ChatMessage]) -> str:
    """The grounded answer, addressed to whatever the model sees as the person's name."""
    reply = json.loads(grounded(msgs))
    seen = re.search(r"Tôi là (.+?)\.", msgs[-1].content)
    reply["answer"] = f"Chào {seen.group(1) if seen else '?'}. {reply['answer']}"
    return json.dumps(reply, ensure_ascii=False)


@pytest.mark.parametrize(
    "written",
    [DOCTOR_NAME, "tran van binh", "TRẦN VĂN BÌNH", "Tran Van Binh", unicodedata.normalize("NFD", DOCTOR_NAME)],
)
def test_ask_masks_the_name_and_restores_it(api: Any, written: str) -> None:
    ds = FakeProvider("deepseek", reply=greeting)
    tc, deps = api(providers=fake_providers(deepseek=ds), directory=NamedDirectory())
    with tc:
        indexed(deps)
        r = tc.post(ASK, json={"question": f"Tôi là {written}. {QUESTION}"}, headers=bearer(**DOCTOR))
        assert r.status_code == 200 and r.json()["answered"], r.json()
        assert written not in sent(ds) and "[PERSON_1]" in sent(ds)
        assert "Chuyển tuyến" in sent(ds)  # the medical text is intact
        assert r.json()["answer"].startswith(f"Chào {written}. ")
        assert written not in deps.db.messages.find_one({"role": "user"})["content"]


def test_name_in_a_retrieved_document_is_masked_and_the_quote_stays_verbatim(api: Any) -> None:
    ds = FakeProvider("deepseek", reply=grounded)
    tc, deps = api(providers=fake_providers(deepseek=ds), directory=NamedDirectory())
    text = MD.decode().replace("Chuyển tuyến khi", "Chuyển tuyến cho TRAN VAN BINH khi")
    with tc:
        doc = deps.kb.upload(
            NewDocument("Phác đồ THA", "nội bộ", "cardiology", ("doctor",)), text.encode(), "text/markdown", "admin-1"
        )
        deps.kb.approve(doc["_id"], "admin-1", (), True)
        deps.kb.index_document(doc["_id"])
        body = tc.post(ASK, json={"question": QUESTION}, headers=bearer(**DOCTOR)).json()
        assert "TRAN VAN BINH" not in sent(ds) and "Chuyển tuyến cho [PERSON_1] khi" in sent(ds)
        assert body["answered"], body
        assert body["citations"][0]["quote"].startswith("Chuyển tuyến cho TRAN VAN BINH khi")


@pytest.mark.parametrize("chunk_size", [1, 4, 9])
def test_ask_stream_restores_a_placeholder_split_over_chunks(api: Any, chunk_size: int) -> None:
    ds = FakeProvider("deepseek", reply=greeting, chunk_size=chunk_size)
    tc, deps = api(providers=fake_providers(deepseek=ds), directory=NamedDirectory())
    with tc:
        indexed(deps)
        r, events = stream(tc, f"Tôi là {DOCTOR_NAME}. {QUESTION}")
        assert r.status_code == 200
        assert DOCTOR_NAME not in sent(ds) and "[PERSON_1]" in sent(ds)
        assert tokens_after_last_reset(events).startswith(f"Chào {DOCTOR_NAME}. ")
        assert "PERSON_" not in r.text


def test_failed_name_lookup_calls_no_model(api: Any, caplog: pytest.LogCaptureFixture) -> None:
    fakes = [FakeProvider("deepseek", reply=grounded), FakeProvider("gemini", reply=grounded)]
    providers = fake_providers(deepseek=fakes[0], gemini=fakes[1])
    tc, deps = api(providers=providers, directory=NamedDirectory(fail=True))
    with tc, caplog.at_level(logging.DEBUG):
        indexed(deps)
        question = f"Tôi là {DOCTOR_NAME}. {QUESTION}"
        body = tc.post(ASK, json={"question": question}, headers=bearer(**DOCTOR)).json()
        assert body["mode"] == "retrieval-only" and not body["answered"] and body["citations"]
        r, events = stream(tc, question)
        assert r.status_code == 200 and events[-1][0] == "done" and events[-1][1]["mode"] == "retrieval-only"
        assert sent(*fakes) == ""
        assert DOCTOR_NAME not in caplog.text


def test_booking_masks_the_patient_name_in_message_and_history(api: Any) -> None:
    ds = FakeProvider("deepseek", reply=lambda msgs: "Chào [PERSON_1], bạn muốn khám khoa nào?")
    tc, _ = api(providers=fake_providers(deepseek=ds), directory=NamedDirectory(), scheduling_http=scheduling_mock())
    with tc:
        first = tc.post(CHAT, json={"message": f"Tôi là {PATIENT_NAME}"}, headers=bearer(**PATIENT)).json()
        assert first["reply"].startswith(f"Chào {PATIENT_NAME},")
        tc.post(
            CHAT,
            json={"message": "tên nguyen thi hoa nhé", "conversationId": first["conversationId"]},
            headers=bearer(**PATIENT),
        )
        last = [m.content for m in ds.received[-1]]
        assert last[1:] == ["Tôi là [PERSON_1]", "Chào [PERSON_1], bạn muốn khám khoa nào?", "tên [PERSON_2] nhé"]


def test_booking_comment_holds_the_name_not_the_placeholder(api: Any) -> None:
    call = ToolCall("c1", PROPOSE_BOOKING, json.dumps({"slotId": SLOT_ID, "comment": "[PERSON_1] đau ngực"}))
    ds = FakeProvider("deepseek", tool_reply=lambda msgs: (call,))
    tc, deps = api(providers=fake_providers(deepseek=ds), directory=NamedDirectory(), scheduling_http=scheduling_mock())
    with tc:
        body = tc.post(CHAT, json={"message": f"đặt cho {PATIENT_NAME}"}, headers=bearer(**PATIENT)).json()
        assert f"{PATIENT_NAME} đau ngực" in body["pendingAction"]["summary"]
        assert deps.db.pending_actions.find_one({})["arguments"]["comment"] == f"{PATIENT_NAME} đau ngực"


def test_booking_with_failed_name_lookup_offers_the_form(api: Any) -> None:
    ds = FakeProvider("deepseek")
    tc, _ = api(
        providers=fake_providers(deepseek=ds), directory=NamedDirectory(fail=True), scheduling_http=scheduling_mock()
    )
    with tc:
        r = tc.post(CHAT, json={"message": f"Tôi là {PATIENT_NAME}"}, headers=bearer(**PATIENT))
        assert r.status_code == 503 and r.json()["fallback"]["type"] == "booking-form"
        assert ds.received == []


# ---- the lookup itself --------------------------------------------------------------------------------------------


class Tokens:
    def token(self, target: str) -> str:
        return "service-token"


USER = Principal(subject="sub-1", roles=frozenset({"patient"}), token="user-token", claims={})  # noqa: S106
RECORD = {"resourceType": "Patient", "id": "p1", "name": [{"family": "Nguyễn", "given": ["Thị", "Hoà"]}]}


def directory(
    calls: list[tuple[str, str]], profile: httpx.Response, fhir_user: str | None = "Patient/p1"
) -> ClinicalDirectory:
    def handler(req: httpx.Request) -> httpx.Response:
        calls.append((req.url.path, req.headers["authorization"]))
        if req.url.path.startswith("/internal/v1/identity/"):
            return httpx.Response(200, json={"fhirUser": fhir_user, "disabled": False})
        return profile

    return ClinicalDirectory("http://clinical", Tokens(), httpx.Client(transport=httpx.MockTransport(handler)))


def test_directory_reads_the_own_record_with_the_users_token_and_caches_it() -> None:
    calls: list[tuple[str, str]] = []
    d = directory(calls, httpx.Response(200, json=RECORD))
    assert PATIENT_NAME in d.names(USER)
    assert d.names(USER) == d.names(USER)
    assert calls == [
        ("/internal/v1/identity/sub-1", "Bearer service-token"),
        ("/fhir/Patient/p1", "Bearer user-token"),
    ]


@pytest.mark.parametrize(
    "profile",
    [
        httpx.Response(500),
        httpx.Response(403),
        httpx.Response(404),
        httpx.Response(200, text="not json"),
        httpx.Response(200, json=[]),
        httpx.Response(200, json={**RECORD, "name": "x"}),
    ],
)
def test_directory_fails_closed(profile: httpx.Response) -> None:
    with pytest.raises(ShpError) as exc:
        directory([], profile).names(USER)
    assert exc.value.info.code == "dependency-unavailable"


def test_directory_rejects_an_unexpected_reference_and_accepts_an_unlinked_account() -> None:
    calls: list[tuple[str, str]] = []
    with pytest.raises(ShpError):
        directory(calls, httpx.Response(200, json=RECORD), "Patient/../../internal").names(USER)
    assert len(calls) == 1
    assert directory([], httpx.Response(500), None).names(USER) == ()


SUMMARY_URL = f"/api/v1/ai/patients/{PID}/summary"


def summary_clinical(note: str, patient: httpx.Response, seen: list[tuple[str, str]]) -> httpx.Client:
    def handler(req: httpx.Request) -> httpx.Response:
        path = req.url.path
        if path == f"/fhir/Patient/{PID}":
            seen.append((path, req.headers["authorization"]))
            return patient
        if path.endswith("/timeline"):
            visit = {"time": "2026-11-20T02:15:00Z", "type": "encounter", "id": "e1", "ref": "Encounter/e1"}
            who = {"practitioner": {"display": f"BS. {DOCTOR_NAME}"}}
            items = [{**visit, **who, "title": "Khám Tim mạch", "summary": note}] if note else []
            return httpx.Response(200, json={"items": items})
        return httpx.Response(200, json={"entry": []})

    return httpx.Client(transport=httpx.MockTransport(handler), base_url="http://clinical")


def echo_visit(msgs: Sequence[ChatMessage]) -> str:
    """A summary that repeats the visit as the model sees it."""
    seen = re.search(r'<record id="(E\d+)" type="encounter"[^>]*>([^<]*)</record>', msgs[-1].content)
    assert seen
    return json.dumps({"recentVisits": [{"text": seen.group(2), "sources": [seen.group(1)]}]}, ensure_ascii=False)


def summary_api(api: Any, note: str, patient: httpx.Response) -> tuple[Any, list[FakeProvider], list[tuple[str, str]]]:
    seen: list[tuple[str, str]] = []
    fakes = [FakeProvider("deepseek", reply=echo_visit), FakeProvider("gemini", reply=echo_visit)]
    tc, deps = api(
        providers=fake_providers(deepseek=fakes[0], gemini=fakes[1]),
        directory=StaticDirectory({"dr-cardio": ("cardiology",)}, {("dr-cardio", PID)}, set()),
        exchanger=FakeExchanger(),
        clinical_http=summary_clinical(note, patient, seen),
    )
    deps.settings.clinical_url = "http://clinical"
    return tc, fakes, seen


def summarise(tc: Any, key: str = "names-1") -> httpx.Response:
    r: httpx.Response = tc.post(SUMMARY_URL, json={}, headers={**bearer(**DOCTOR), "Idempotency-Key": key})
    return r


def patient_record() -> httpx.Response:
    return httpx.Response(200, json={"id": PID, "name": [{"family": "Nguyễn", "given": ["Thị", "Hoà"]}]})


@pytest.mark.parametrize(
    "written",
    [PATIENT_NAME, "Nguyễn Thị Hòa", "NGUYEN THI HOA", unicodedata.normalize("NFD", PATIENT_NAME), "Thị Hoà Nguyễn"],
)
def test_summary_masks_the_patient_and_restores_the_name(api: Any, written: str) -> None:
    note = f"{written} đau ngực khi gắng sức, {DOCTOR_NAME} khám"
    tc, fakes, seen = summary_api(api, note, patient_record())
    with tc:
        r = summarise(tc)
        assert r.status_code == 200, r.json()
        assert written not in sent(*fakes) and DOCTOR_NAME not in sent(*fakes)
        assert re.search(r"\[PERSON_\d\] đau ngực khi gắng sức, \[PERSON_\d\] khám", sent(fakes[0]))
        assert r.json()["sections"]["recentVisits"] == [{"text": f"Khám Tim mạch: {note}", "sources": ["Encounter/e1"]}]
        assert seen == [(f"/fhir/Patient/{PID}", "Bearer obo-clinical")]  # with the doctor's exchanged token
        assert summarise(tc, "names-2").status_code == 200 and len(seen) == 1  # a cached summary reads no name


@pytest.mark.parametrize(
    ("patient", "status", "code"),
    [
        (httpx.Response(503), 503, "dependency-unavailable"),
        (httpx.Response(403, json={"code": "forbidden"}), 403, "forbidden"),
        (httpx.Response(200, text=f"<p>{PATIENT_NAME}</p>"), 503, "dependency-unavailable"),
        (httpx.Response(200, json={"name": [PATIENT_NAME]}), 503, "dependency-unavailable"),
    ],
)
def test_summary_calls_no_model_when_the_patient_name_is_unknown(
    api: Any, caplog: pytest.LogCaptureFixture, patient: httpx.Response, status: int, code: str
) -> None:
    tc, fakes, seen = summary_api(api, f"{PATIENT_NAME} đau ngực", patient)
    with tc, caplog.at_level(logging.DEBUG):
        for _ in range(2):  # the idempotency key is released on error
            r = summarise(tc)
            assert (r.status_code, r.json()["code"]) == (status, code)
        assert len(seen) == 2 and not any(f.received for f in fakes)
        assert PATIENT_NAME not in caplog.text and PATIENT_NAME not in r.text


def test_summary_of_an_empty_record_reads_no_name(api: Any) -> None:
    tc, fakes, seen = summary_api(api, "", httpx.Response(503))
    with tc:
        r = summarise(tc)
        assert r.status_code == 200 and r.json()["mode"] == "structured-timeline"
        assert not seen and not any(f.received for f in fakes)
