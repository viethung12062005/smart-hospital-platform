"""CLN-32 (US-075; AC-ID.4, NFR-SEC10): no CCCD in the text the ai service sends to a model outside Azure.

Clinical never returns the number in structured data (clinical's NationalIdLeakTest), but a doctor can type it into
free text: a visit summary, a condition, an allergy. The summary flow reads that text with the doctor's token and
must not pass the number on to an external model (DeepSeek, Gemini): the router redacts it (shp_platform.pii).
Fake number: province prefix 000 (no such province).
"""

from typing import Any

import httpx

from shp_ai.directory import StaticDirectory
from shp_platform.llm import FakeProvider

from .conftest import DOCTOR, bearer, fake_providers

PID = "22222222-2222-4222-8222-222222222222"
URL = f"/api/v1/ai/patients/{PID}/summary"
NUMBER = "000085067890"
SPACED = "0000 8506 7890"
DOTTED = "0000.8506.7890"


class FakeExchanger:
    def exchange(self, token: str, audience: str) -> str:
        return f"obo-{audience}"


def clinical_with_number_in_free_text() -> httpx.Client:
    def bundle(resource: dict[str, Any]) -> httpx.Response:
        return httpx.Response(200, json={"entry": [{"resource": resource}]})

    def handler(req: httpx.Request) -> httpx.Response:
        path = req.url.path
        if path == f"/fhir/Patient/{PID}":
            return httpx.Response(200, json={"id": PID, "name": [{"family": "Nguyễn", "given": ["Thị", "Hoà"]}]})
        if path.endswith("/Condition"):
            return bundle(
                {
                    "id": "c1",
                    "code": {"coding": [{"code": "I10", "display": f"Tăng huyết áp, CCCD {NUMBER}"}]},
                    "clinicalStatus": {"coding": [{"code": "active"}]},
                    "onsetDateTime": "2024-03-01",
                }
            )
        if path.endswith("/AllergyIntolerance"):
            return bundle({"id": "a1", "code": {"text": f"Penicillin (thẻ {SPACED})"}, "criticality": "high"})
        if path.endswith("/Observation"):
            return bundle(
                {
                    "id": "o1",
                    "code": {"text": "Ghi chú"},
                    "valueString": f"số giấy tờ {DOTTED}",
                    "effectiveDateTime": "2026-11-20",
                }
            )
        if path.endswith("/timeline"):
            return httpx.Response(
                200,
                json={
                    "items": [
                        {
                            "time": "2026-11-20T02:15:00Z",
                            "type": "encounter",
                            "id": "e1",
                            "title": "Khám Tim mạch",
                            "summary": f"Bệnh nhân đọc số CCCD {NUMBER} khi tiếp đón",
                            "ref": "Encounter/e1",
                        }
                    ]
                },
            )
        return httpx.Response(404)

    return httpx.Client(transport=httpx.MockTransport(handler), base_url="http://clinical")


def digits_only(text: str) -> str:
    return "".join(ch for ch in text if ch.isdigit())


def test_the_number_in_free_text_never_reaches_an_external_model(api: Any) -> None:
    ds = FakeProvider("deepseek", reply=lambda _msgs: '{"chronicConditions": []}')
    directory = StaticDirectory({"dr-cardio": ("cardiology",)}, {("dr-cardio", PID)}, set())
    tc, deps = api(
        providers=fake_providers(deepseek=ds),
        directory=directory,
        exchanger=FakeExchanger(),
        clinical_http=clinical_with_number_in_free_text(),
    )
    deps.settings.clinical_url = "http://clinical"
    with tc:
        r = tc.post(URL, json={}, headers={**bearer(**DOCTOR), "Idempotency-Key": "cccd-1"})
        assert r.status_code == 200, r.json()

    assert ds.received, "the external model was called"
    sent = "\n".join(m.content for call in ds.received for m in call)
    # the free text did reach the prompt (otherwise the scan proves nothing) ...
    assert "Tăng huyết áp" in sent and "Bệnh nhân đọc số CCCD" in sent
    # ... but not the number, in any of the three spellings, nor its digits run together
    for form in (NUMBER, SPACED, DOTTED):
        assert form not in sent, form
    assert NUMBER not in digits_only(sent)
    # nor in what the service stored (usage records, cached summary, audit)
    for name in deps.db.list_collection_names():
        for doc in deps.db[name].find():
            assert NUMBER not in digits_only(str(doc)), name
