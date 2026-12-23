"""Tests for AI5-1, AI5-2, AI6, and Admin Retry extraction APIs (AI-25, AI-26; US-059, US-060)."""

import json
import threading
import uuid
from datetime import UTC, datetime, timedelta
from typing import Any

import httpx
import pytest

from shp_ai.api_extraction import ReviewField, _field_fingerprint, _format_summary
from shp_ai.deps import Deps
from shp_ai.directory import StaticDirectory
from shp_ai.extraction.jobs import (
    COLLECTION,
    DOC_TYPE_LAB_RESULT,
    DOC_TYPE_PRESCRIPTION,
    DOC_TYPE_REFERRAL,
    JobStatus,
    create_job,
    get_job,
)

from .conftest import ADMIN, DOCTOR, NURSE, PATIENT, bearer

PID_CARE = "11111111-1111-4111-8111-111111111111"
PID_OTHER = "22222222-2222-4222-8222-222222222222"
DPO: dict[str, Any] = {"sub": "dpo-1", "roles": ["dpo"]}


class FakeExchanger:
    def __init__(self) -> None:
        self.calls: list[tuple[str, str]] = []

    def exchange(self, token: str, audience: str) -> str:
        self.calls.append((token, audience))
        return f"obo-{audience}"


def _clinical_mock(
    posted: list[dict[str, Any]],
    *,
    headers_seen: list[str],
    reject_422_code: str | None = None,
) -> httpx.Client:
    counter = {"n": 0}

    def handler(req: httpx.Request) -> httpx.Response:
        headers_seen.append(req.headers.get("authorization", ""))
        if req.method == "POST" and req.url.path == "/fhir/Observation":
            body = req.read().decode("utf-8")
            import json

            parsed = json.loads(body)
            posted.append(parsed)
            if reject_422_code is not None:
                return httpx.Response(
                    422,
                    json={
                        "type": f"https://shp.example.org/errors/{reject_422_code}",
                        "title": reject_422_code,
                        "status": 422,
                        "code": reject_422_code,
                        "detail": "Observation value outside clinical range.",
                    },
                    headers={"content-type": "application/problem+json"},
                )
            counter["n"] += 1
            return httpx.Response(201, json={"resourceType": "Observation", "id": f"obs-{counter['n']}"})
        return httpx.Response(404)

    return httpx.Client(transport=httpx.MockTransport(handler), base_url="http://clinical")


def _seed_job(
    deps: Deps,
    *,
    patient_id: str = PID_CARE,
    document_id: str | None = None,
    doc_type: str = DOC_TYPE_LAB_RESULT,
    status: JobStatus = JobStatus.NEEDS_REVIEW,
    created_at: datetime | None = None,
    fields: list[dict[str, Any]] | None = None,
    overall_confidence: float = 0.91,
    suggested_accept: bool = True,
    encounter_id: str | None = None,
) -> str:
    ts = created_at or datetime(2026, 12, 1, 10, 0, 0, tzinfo=UTC)
    doc_id = document_id or str(uuid.uuid4())
    category_map = {
        DOC_TYPE_LAB_RESULT: "lab_result",
        DOC_TYPE_PRESCRIPTION: "prescription",
        DOC_TYPE_REFERRAL: "referral",
    }
    job_id = create_job(
        deps.db,
        None,
        document_id=doc_id,
        document_version=1,
        patient_id=patient_id,
        doc_type=doc_type,
        content_type="application/pdf",
        encounter_id=encounter_id,
        now=ts,
    )
    assert job_id is not None
    default_fields = (
        fields
        if fields is not None
        else [
            {
                "name": "glucose",
                "value": 6.8,
                "unit": "mmol/L",
                "confidence": 0.93,
                "page": 1,
                "bbox": [10, 20, 80, 14],
            },
            {
                "name": "hba1c",
                "value": 6.4,
                "unit": "%",
                "confidence": 0.91,
                "page": 2,
                "bbox": [15, 40, 60, 14],
            },
        ]
    )
    deps.db[COLLECTION].update_one(
        {"_id": job_id},
        {
            "$set": {
                "status": status.value,
                "classification": {
                    "docType": doc_type,
                    "category": category_map.get(doc_type, "lab_result"),
                    "confidence": 0.95,
                },
                "fields": default_fields,
                "overallConfidence": overall_confidence,
                "suggestedAccept": suggested_accept,
                "ocr": {"engine": "tesseract", "pages": 2, "textBlobPath": f"{job_id}/ocr.txt"},
                "createdAt": ts,
                "updatedAt": ts,
            }
        },
    )
    return job_id


def _setup(
    api: Any,
    *,
    care: set[tuple[str, str]] | None = None,
    reject_422_code: str | None = None,
) -> tuple[Any, Deps, list[dict[str, Any]], list[str], FakeExchanger, StaticDirectory]:
    posted: list[dict[str, Any]] = []
    headers_seen: list[str] = []
    ex = FakeExchanger()
    directory = StaticDirectory(
        {"dr-cardio": ("cardiology",), "nurse-1": ("cardiology",)},
        care if care is not None else {("dr-cardio", PID_CARE)},
    )
    tc, deps = api(
        directory=directory,
        exchanger=ex,
        clinical_http=_clinical_mock(posted, headers_seen=headers_seen, reject_422_code=reject_422_code),
    )
    deps.settings.clinical_url = "http://clinical"
    return tc, deps, posted, headers_seen, ex, directory


# ---------------------------------------------------------------------------
# AI5-1: GET /api/v1/ai/extractions
# ---------------------------------------------------------------------------


def test_list_extractions_filtering_pagination_and_roles(api: Any) -> None:
    tc, deps, _, _, _, _ = _setup(api)
    t0 = datetime(2026, 12, 1, 10, 0, 0, tzinfo=UTC)
    j_care_1 = _seed_job(deps, patient_id=PID_CARE, created_at=t0)
    j_care_2 = _seed_job(deps, patient_id=PID_CARE, created_at=t0 + timedelta(minutes=1))
    j_other = _seed_job(deps, patient_id=PID_OTHER, created_at=t0 + timedelta(minutes=2))
    j_failed = _seed_job(deps, patient_id=PID_CARE, status=JobStatus.FAILED, created_at=t0 + timedelta(minutes=3))

    with tc:
        # Nurse sees all needs-review jobs across patients, newest first, with cursor pagination
        p1 = tc.get("/api/v1/ai/extractions?limit=2", headers=bearer(**NURSE))
        assert p1.status_code == 200
        b1 = p1.json()
        assert [i["id"] for i in b1["items"]] == [j_other, j_care_2]
        assert b1["nextCursor"] is not None

        p2 = tc.get(f"/api/v1/ai/extractions?limit=2&cursor={b1['nextCursor']}", headers=bearer(**NURSE))
        assert p2.status_code == 200
        b2 = p2.json()
        assert [i["id"] for i in b2["items"]] == [j_care_1]
        assert b2["nextCursor"] is None

        # Filter by status=failed
        r_failed = tc.get("/api/v1/ai/extractions?status=failed", headers=bearer(**NURSE))
        assert r_failed.status_code == 200
        assert [i["id"] for i in r_failed.json()["items"]] == [j_failed]

        # Doctor without patient filter fails closed: only sees Care patients (j_other excluded!)
        r_doc = tc.get("/api/v1/ai/extractions", headers=bearer(**DOCTOR))
        assert r_doc.status_code == 200
        assert [i["id"] for i in r_doc.json()["items"]] == [j_care_2, j_care_1]

        # Doctor filtering by Care patient -> allowed
        r_doc_care = tc.get(f"/api/v1/ai/extractions?patient={PID_CARE}", headers=bearer(**DOCTOR))
        assert r_doc_care.status_code == 200
        assert len(r_doc_care.json()["items"]) == 2

        # Doctor filtering by non-Care patient -> 403 no-care-relationship (audited)
        r_doc_other = tc.get(f"/api/v1/ai/extractions?patient={PID_OTHER}", headers=bearer(**DOCTOR))
        assert r_doc_other.status_code == 403
        assert r_doc_other.json()["code"] == "no-care-relationship"

        # patient, admin, dpo -> 403 forbidden (all audited)
        for role_claims in (PATIENT, ADMIN, DPO):
            res = tc.get("/api/v1/ai/extractions", headers=bearer(**role_claims))
            assert res.status_code == 403
            assert res.json()["code"] == "forbidden"

        denied_audits = [
            o["payload"]["data"]
            for o in deps.db.outbox.find({"eventType": "shp.audit.recorded.v1"})
            if o["payload"]["data"]["outcome"] == "denied"
        ]
        assert len(denied_audits) == 4  # 1 non-Care doctor + patient + admin + dpo


MALFORMED_PATIENT_VALUES = (
    "not_a_uuid",
    "11111111-1111-4111-8111-11111111111",
    "11111111-1111-4111-8111-11111111111%20",
    "11111111-1111-4111-8111-1111111_1111",
    "1111;DROP",
    "x" * 70,
)


def test_list_extractions_malformed_patient_is_400_for_doctor_and_nurse(api: Any) -> None:
    """A bad `patient` query value is a 400 (contracts/openapi/ai.yaml, AI5-1). It is refused before any access
    decision, so it adds no audit event, and the raw value reaches neither the response nor the outbox."""
    tc, deps, _, _, _, _ = _setup(api)
    with tc:
        for value in MALFORMED_PATIENT_VALUES:
            for claims in (DOCTOR, NURSE):
                res = tc.get(f"/api/v1/ai/extractions?patient={value}", headers=bearer(**claims))
                assert res.status_code == 400, (value, claims)
                assert res.json()["code"] == "validation-failed"
    assert deps.db.outbox.count_documents({"eventType": "shp.audit.recorded.v1"}) == 0


# ---------------------------------------------------------------------------
# AI5-2: GET /api/v1/ai/extractions/{id}
# ---------------------------------------------------------------------------


def test_get_extraction_detail_and_care_check(api: Any) -> None:
    tc, deps, _, _, _, _ = _setup(api)
    doc_id = str(uuid.uuid4())
    j_care = _seed_job(deps, patient_id=PID_CARE, document_id=doc_id)
    j_other = _seed_job(deps, patient_id=PID_OTHER)

    with tc:
        r = tc.get(f"/api/v1/ai/extractions/{j_care}", headers=bearer(**DOCTOR))
        assert r.status_code == 200
        body = r.json()
        assert body["id"] == j_care
        assert body["documentId"] == doc_id
        assert body["patientId"] == PID_CARE
        assert body["docType"] == DOC_TYPE_LAB_RESULT
        assert body["overallConfidence"] == 0.91
        assert body["suggestedAccept"] is True
        assert body["ocr"] == {"engine": "tesseract", "pages": 2}
        assert "text" not in body["ocr"] and "textBlobPath" not in body["ocr"]
        assert len(body["fields"]) == 2
        assert body["fields"][0]["page"] == 1 and body["fields"][0]["bbox"] == [10, 20, 80, 14]
        assert body["fields"][1]["page"] == 2 and body["fields"][1]["bbox"] == [15, 40, 60, 14]

        # Nurse can read any patient's extraction detail
        assert tc.get(f"/api/v1/ai/extractions/{j_other}", headers=bearer(**NURSE)).status_code == 200

        # Non-Care doctor -> 403 audited
        r_denied = tc.get(f"/api/v1/ai/extractions/{j_other}", headers=bearer(**DOCTOR))
        assert r_denied.status_code == 403
        assert r_denied.json()["code"] == "no-care-relationship"

        # Non-existent job -> 404
        assert tc.get(f"/api/v1/ai/extractions/{uuid.uuid4()}", headers=bearer(**NURSE)).status_code == 404


# ---------------------------------------------------------------------------
# AI6: POST /api/v1/ai/extractions/{id}/review
# ---------------------------------------------------------------------------


def test_review_accept_uses_obo_records_edits_and_idempotency_rechecks_authz(api: Any) -> None:
    tc, deps, posted, headers_seen, ex, directory = _setup(api)
    doc_id = str(uuid.uuid4())
    enc_id = str(uuid.uuid4())
    job_id = _seed_job(deps, patient_id=PID_CARE, document_id=doc_id)

    review_payload = {
        "decision": "accepted",
        "encounterId": enc_id,
        "fields": [
            {"name": "glucose", "value": 7.1, "unit": "mmol/L"},  # edited value (was 6.8)
            {"name": "hba1c", "value": 6.4, "unit": "%"},  # unchanged
        ],
    }

    with tc:
        # Missing Idempotency-Key -> 428
        r_no_key = tc.post(f"/api/v1/ai/extractions/{job_id}/review", json=review_payload, headers=bearer(**DOCTOR))
        assert r_no_key.status_code == 428

        # Accept with OBO token
        h = {**bearer(**DOCTOR), "Idempotency-Key": "rev-1"}
        r1 = tc.post(f"/api/v1/ai/extractions/{job_id}/review", json=review_payload, headers=h)
        assert r1.status_code == 200, r1.text
        body = r1.json()
        assert body["status"] == JobStatus.ACCEPTED.value
        assert body["review"]["decision"] == "accepted"
        assert body["review"]["reviewedBy"] == "dr-cardio"
        assert body["review"]["editedFields"] == ["glucose"]
        assert body["review"]["createdObservationIds"] == ["obs-1", "obs-2"]

        # Verify OBO token exchange + Clinical payloads
        assert len(ex.calls) == 1 and ex.calls[0][1] == "clinical"
        assert headers_seen == ["Bearer obo-clinical", "Bearer obo-clinical"]
        assert len(posted) == 2
        assert posted[0]["subject"] == {"reference": f"Patient/{PID_CARE}"}
        assert posted[0]["derivedFrom"] == [{"reference": f"DocumentReference/{doc_id}"}]
        assert posted[0]["encounter"] == {"reference": f"Encounter/{enc_id}"}
        assert posted[0]["valueQuantity"]["value"] == 7.1
        assert posted[0]["valueQuantity"]["unit"] == "mmol/L"

        # Audit recorded
        # The missing-key refusal is audited too (one error event); the accept is the success event.
        audits = [e["payload"]["data"] for e in deps.db.outbox.find({"eventType": "shp.audit.recorded.v1"})]
        refused = [a for a in audits if a.get("reason") == "idempotency-key-required"]
        assert len(refused) == 1 and refused[0]["outcome"] == "error"
        accepted = [a for a in audits if "ai-extraction-review" in (a.get("reason") or "")]
        assert len(accepted) == 1
        assert accepted[0]["action"] == "update"
        assert accepted[0]["patientId"] == PID_CARE

        # Replay with same Idempotency-Key returns identical response without calling Clinical again
        r2 = tc.post(f"/api/v1/ai/extractions/{job_id}/review", json=review_payload, headers=h)
        assert r2.status_code == 200
        assert r2.json() == body
        assert len(posted) == 2

        # Different body with same Idempotency-Key -> 422 idempotency-key-reused
        r_diff = tc.post(
            f"/api/v1/ai/extractions/{job_id}/review",
            json={"decision": "rejected", "fields": []},
            headers=h,
        )
        assert r_diff.status_code == 422 and r_diff.json()["code"] == "idempotency-key-reused"

        # New key on already-accepted job -> 409 invalid-state-transition
        r_409 = tc.post(
            f"/api/v1/ai/extractions/{job_id}/review",
            json=review_payload,
            headers={**bearer(**DOCTOR), "Idempotency-Key": "rev-2"},
        )
        assert r_409.status_code == 409 and r_409.json()["code"] == "invalid-state-transition"

        # Revoke Care relationship -> replay with the same Idempotency-Key MUST be denied (403)
        directory._care.discard(("dr-cardio", PID_CARE))
        r_revoked = tc.post(f"/api/v1/ai/extractions/{job_id}/review", json=review_payload, headers=h)
        assert r_revoked.status_code == 403 and r_revoked.json()["code"] == "no-care-relationship"


def test_review_422_propagates_clinical_error_verbatim_and_keeps_needs_review(api: Any) -> None:
    tc, deps, posted, _, _, _ = _setup(api, reject_422_code="value-out-of-range")
    job_id = _seed_job(deps, patient_id=PID_CARE)

    with tc:
        r = tc.post(
            f"/api/v1/ai/extractions/{job_id}/review",
            json={"decision": "accepted", "fields": [{"name": "glucose", "value": 9999, "unit": "mmol/L"}]},
            headers={**bearer(**DOCTOR), "Idempotency-Key": "rev-422"},
        )
        assert r.status_code == 422
        assert r.json()["code"] == "value-out-of-range"
        assert len(posted) == 1

        # Job must NOT be marked accepted
        job = get_job(deps.db, job_id)
        assert job is not None and job["status"] == JobStatus.NEEDS_REVIEW.value
        assert job["review"] is None


def test_review_reject_creates_no_observations(api: Any) -> None:
    tc, deps, posted, _, ex, _ = _setup(api)
    job_id = _seed_job(deps, patient_id=PID_CARE)

    with tc:
        r = tc.post(
            f"/api/v1/ai/extractions/{job_id}/review",
            json={"decision": "rejected", "fields": []},
            headers={**bearer(**NURSE), "Idempotency-Key": "rev-rej"},
        )
        assert r.status_code == 200
        body = r.json()
        assert body["status"] == JobStatus.REJECTED.value
        assert body["review"]["decision"] == "rejected"
        assert body["review"]["editedFields"] == []
        assert body["review"]["createdObservationIds"] == []
        assert posted == []
        assert ex.calls == []


# ---------------------------------------------------------------------------
# Admin retry: POST /api/v1/ai/extractions/{id}/retry
# ---------------------------------------------------------------------------


def test_admin_retry_endpoint(api: Any) -> None:
    tc, deps, _, _, _, _ = _setup(api)
    j_failed = _seed_job(deps, patient_id=PID_CARE, status=JobStatus.FAILED)
    j_review = _seed_job(deps, patient_id=PID_CARE, status=JobStatus.NEEDS_REVIEW)

    with tc:
        # Non-admin roles get 403 (audited)
        for role_claims in (DOCTOR, NURSE, PATIENT, DPO):
            res = tc.post(f"/api/v1/ai/extractions/{j_failed}/retry", headers=bearer(**role_claims))
            assert res.status_code == 403 and res.json()["code"] == "forbidden"

        # Admin retries failed job -> 200 queued
        r_ok = tc.post(f"/api/v1/ai/extractions/{j_failed}/retry", headers=bearer(**ADMIN))
        assert r_ok.status_code == 200
        assert r_ok.json()["status"] == JobStatus.QUEUED.value
        persisted = get_job(deps.db, j_failed)
        assert persisted is not None and persisted["attempts"] == 0 and persisted["deadLetter"] is None

        # Non-failed job -> 409
        r_409 = tc.post(f"/api/v1/ai/extractions/{j_review}/retry", headers=bearer(**ADMIN))
        assert r_409.status_code == 409 and r_409.json()["code"] == "invalid-state-transition"

        # Non-existent job -> 404
        r_404 = tc.post(f"/api/v1/ai/extractions/{uuid.uuid4()}/retry", headers=bearer(**ADMIN))
        assert r_404.status_code == 404 and r_404.json()["code"] == "not-found"


def test_review_concurrent_requests_with_different_keys_second_gets_409(api: Any) -> None:
    entered_clinical = threading.Event()
    release_clinical = threading.Event()
    posted: list[dict[str, Any]] = []
    counter = {"n": 0}

    def handler(req: httpx.Request) -> httpx.Response:
        if req.method == "POST" and req.url.path == "/fhir/Observation":
            entered_clinical.set()
            assert release_clinical.wait(timeout=5.0)
            posted.append(json.loads(req.read().decode("utf-8")))
            counter["n"] += 1
            return httpx.Response(201, json={"resourceType": "Observation", "id": f"obs-{counter['n']}"})
        return httpx.Response(404)

    directory = StaticDirectory({"dr-cardio": ("cardiology",)}, {("dr-cardio", PID_CARE)})
    tc, deps = api(
        directory=directory,
        exchanger=FakeExchanger(),
        clinical_http=httpx.Client(transport=httpx.MockTransport(handler), base_url="http://clinical"),
    )
    deps.settings.clinical_url = "http://clinical"
    job_id = _seed_job(deps, patient_id=PID_CARE)
    payload = {"decision": "accepted", "fields": [{"name": "glucose", "value": 6.8, "unit": "mmol/L"}]}

    results: dict[str, Any] = {}

    with tc:

        def _req1() -> None:
            results["r1"] = tc.post(
                f"/api/v1/ai/extractions/{job_id}/review",
                json=payload,
                headers={**bearer(**DOCTOR), "Idempotency-Key": "concurrent-key-1"},
            )

        t1 = threading.Thread(target=_req1)
        t1.start()
        assert entered_clinical.wait(timeout=5.0)

        # While Request 1 is in-flight (status == reviewing), Request 2 with a different key must get 409
        r2 = tc.post(
            f"/api/v1/ai/extractions/{job_id}/review",
            json=payload,
            headers={**bearer(**DOCTOR), "Idempotency-Key": "concurrent-key-2"},
        )
        assert r2.status_code == 409
        assert r2.json()["code"] == "invalid-state-transition"

        release_clinical.set()
        t1.join(timeout=5.0)

    r1 = results["r1"]
    assert r1.status_code == 200
    assert r1.json()["status"] == JobStatus.ACCEPTED.value
    assert r1.json()["review"]["createdObservationIds"] == ["obs-1"]
    assert len(posted) == 1


def test_review_partial_clinical_failure_and_retry_is_idempotent(api: Any) -> None:
    posted_codes: list[str] = []
    idem_keys_seen: list[str] = []
    hba1c_attempts = {"n": 0}
    counter = {"n": 0}

    def handler(req: httpx.Request) -> httpx.Response:
        if req.method == "POST" and req.url.path == "/fhir/Observation":
            body = json.loads(req.read().decode("utf-8"))
            assert "text" not in body["code"]
            loinc_code = str(body["code"]["coding"][0]["code"])
            posted_codes.append(loinc_code)
            idem_keys_seen.append(req.headers.get("idempotency-key", ""))
            if loinc_code == "4548-4":
                hba1c_attempts["n"] += 1
                if hba1c_attempts["n"] == 1:
                    return httpx.Response(503, json={"code": "dependency-unavailable"})
            counter["n"] += 1
            return httpx.Response(201, json={"resourceType": "Observation", "id": f"obs-{counter['n']}"})
        return httpx.Response(404)

    directory = StaticDirectory({"dr-cardio": ("cardiology",)}, {("dr-cardio", PID_CARE)})
    tc, deps = api(
        directory=directory,
        exchanger=FakeExchanger(),
        clinical_http=httpx.Client(transport=httpx.MockTransport(handler), base_url="http://clinical"),
    )
    deps.settings.clinical_url = "http://clinical"
    job_id = _seed_job(deps, patient_id=PID_CARE)
    payload = {
        "decision": "accepted",
        "fields": [
            {"name": "glucose", "value": 6.8, "unit": "mmol/L"},
            {"name": "hba1c", "value": 6.4, "unit": "%"},
        ],
    }
    _, glu_hash, glu_fp = _field_fingerprint(ReviewField(name="glucose", value=6.8, unit="mmol/L"))
    _, hba_hash, _ = _field_fingerprint(ReviewField(name="hba1c", value=6.4, unit="%"))

    with tc:
        # First attempt: glucose succeeds (obs-1), hba1c fails with 503 -> job reverts to needs-review
        r1 = tc.post(
            f"/api/v1/ai/extractions/{job_id}/review",
            json=payload,
            headers={**bearer(**DOCTOR), "Idempotency-Key": "partial-1"},
        )
        assert r1.status_code == 503
        mid = get_job(deps.db, job_id)
        assert mid is not None
        assert mid["status"] == JobStatus.NEEDS_REVIEW.value
        assert mid["createdObservationsByField"] == {glu_fp: "obs-1"}

        # Retry with a new Idempotency-Key: glucose is skipped (not duplicated!), only hba1c is sent
        r2 = tc.post(
            f"/api/v1/ai/extractions/{job_id}/review",
            json=payload,
            headers={**bearer(**DOCTOR), "Idempotency-Key": "partial-2"},
        )
        assert r2.status_code == 200, r2.text
        body = r2.json()
        assert body["status"] == JobStatus.ACCEPTED.value
        assert body["review"]["createdObservationIds"] == ["obs-1", "obs-2"]

    assert posted_codes == ["2345-7", "4548-4", "4548-4"]
    assert idem_keys_seen == [
        f"ai6:{job_id}:glucose:{glu_hash}",
        f"ai6:{job_id}:hba1c:{hba_hash}",
        f"ai6:{job_id}:hba1c:{hba_hash}",
    ]


def test_review_edited_field_after_partial_failure_creates_fresh_observation(api: Any) -> None:
    posted: list[dict[str, Any]] = []
    idem_keys_seen: list[str] = []
    hba1c_attempts = {"n": 0}
    counter = {"n": 0}

    def handler(req: httpx.Request) -> httpx.Response:
        if req.method == "POST" and req.url.path == "/fhir/Observation":
            body = json.loads(req.read().decode("utf-8"))
            loinc_code = str(body["code"]["coding"][0]["code"])
            posted.append(body)
            idem_keys_seen.append(req.headers.get("idempotency-key", ""))
            if loinc_code == "4548-4":
                hba1c_attempts["n"] += 1
                if hba1c_attempts["n"] == 1:
                    return httpx.Response(503, json={"code": "dependency-unavailable"})
            counter["n"] += 1
            return httpx.Response(201, json={"resourceType": "Observation", "id": f"obs-{counter['n']}"})
        return httpx.Response(404)

    directory = StaticDirectory({"dr-cardio": ("cardiology",)}, {("dr-cardio", PID_CARE)})
    tc, deps = api(
        directory=directory,
        exchanger=FakeExchanger(),
        clinical_http=httpx.Client(transport=httpx.MockTransport(handler), base_url="http://clinical"),
    )
    deps.settings.clinical_url = "http://clinical"
    job_id = _seed_job(deps, patient_id=PID_CARE)

    payload_1 = {
        "decision": "accepted",
        "fields": [
            {"name": "glucose", "value": 6.8, "unit": "mmol/L"},
            {"name": "hba1c", "value": 6.4, "unit": "%"},
        ],
    }
    payload_2 = {
        "decision": "accepted",
        "fields": [
            {"name": "glucose", "value": 7.5, "unit": "mmol/L"},  # edited after partial failure
            {"name": "hba1c", "value": 6.4, "unit": "%"},
        ],
    }

    with tc:
        r1 = tc.post(
            f"/api/v1/ai/extractions/{job_id}/review",
            json=payload_1,
            headers={**bearer(**DOCTOR), "Idempotency-Key": "edit-partial-1"},
        )
        assert r1.status_code == 503

        r2 = tc.post(
            f"/api/v1/ai/extractions/{job_id}/review",
            json=payload_2,
            headers={**bearer(**DOCTOR), "Idempotency-Key": "edit-partial-2"},
        )
        assert r2.status_code == 200, r2.text
        body = r2.json()
        assert body["status"] == JobStatus.ACCEPTED.value
        # Fresh obs-2 for edited glucose (NOT stale obs-1) and obs-3 for hba1c
        assert body["review"]["createdObservationIds"] == ["obs-2", "obs-3"]

    assert len(posted) == 4
    assert posted[0]["valueQuantity"]["value"] == 6.8
    assert posted[2]["valueQuantity"]["value"] == 7.5
    assert idem_keys_seen[0] != idem_keys_seen[2]


def test_review_rejects_duplicate_field_names_case_insensitive_422(api: Any) -> None:
    tc, deps, posted, _, ex, _ = _setup(api)
    job_id = _seed_job(deps, patient_id=PID_CARE)

    with tc:
        r = tc.post(
            f"/api/v1/ai/extractions/{job_id}/review",
            json={
                "decision": "accepted",
                "fields": [
                    {"name": "glucose", "value": 6.8, "unit": "mmol/L"},
                    {"name": "Glucose", "value": 7.1, "unit": "mmol/L"},
                ],
            },
            headers={**bearer(**DOCTOR), "Idempotency-Key": "dup-fields-1"},
        )
        assert r.status_code == 422
        assert r.json()["code"] == "validation-error"
        assert posted == []
        assert ex.calls == []
        job = get_job(deps.db, job_id)
        assert job is not None and job["status"] == JobStatus.NEEDS_REVIEW.value


def test_review_fhir_observations_match_clinical_validator_profile(api: Any) -> None:
    tc, deps, posted, _, _, _ = _setup(api)
    enc_id = str(uuid.uuid4())
    job_id = _seed_job(deps, patient_id=PID_CARE, encounter_id=enc_id)

    with tc:
        r = tc.post(
            f"/api/v1/ai/extractions/{job_id}/review",
            json={
                "decision": "accepted",
                "encounterId": enc_id,
                "fields": [
                    {"name": "blood_pressure", "value": "120/80", "unit": "mmHg"},
                    {"name": "heart_rate", "value": 72, "unit": "bpm"},
                    {"name": "temperature", "value": 36.8, "unit": "°C"},
                    {"name": "spo2", "value": 98, "unit": "%"},
                    {"name": "glucose", "value": 6.8, "unit": "mmol/L"},
                    {"name": "wbc", "value": 7.2, "unit": "10^9/L"},
                ],
            },
            headers={**bearer(**DOCTOR), "Idempotency-Key": "profile-check-1"},
        )
        assert r.status_code == 200, r.text
        assert len(r.json()["review"]["createdObservationIds"]) == 6

    assert len(posted) == 6
    for obs in posted:
        # ObservationValidator closed profile: NEVER code.text, NEVER valueString
        assert "text" not in obs["code"]
        assert "valueString" not in obs
        assert len(obs["code"]["coding"]) == 1
        assert set(obs["code"]["coding"][0]) <= {"system", "code", "display"}
        assert obs["code"]["coding"][0]["system"] == "http://loinc.org"
        assert obs["encounter"] == {"reference": f"Encounter/{enc_id}"}

    # 1. blood_pressure -> vital-signs 85354-9 with 2 components (8480-6, 8462-4) in mm[Hg]
    bp = posted[0]
    assert bp["category"][0]["coding"][0]["code"] == "vital-signs"
    assert bp["code"]["coding"][0]["code"] == "85354-9"
    assert "valueQuantity" not in bp
    assert len(bp["component"]) == 2
    sys_c, dia_c = bp["component"]
    assert "text" not in sys_c["code"] and "text" not in dia_c["code"]
    assert sys_c["code"]["coding"][0]["code"] == "8480-6"
    assert sys_c["valueQuantity"] == {
        "value": 120,
        "unit": "mmHg",
        "system": "http://unitsofmeasure.org",
        "code": "mm[Hg]",
    }
    assert dia_c["code"]["coding"][0]["code"] == "8462-4"
    assert dia_c["valueQuantity"] == {
        "value": 80,
        "unit": "mmHg",
        "system": "http://unitsofmeasure.org",
        "code": "mm[Hg]",
    }

    # 2-4. Vital signs match VitalSigns.java exact LOINC & UCUM codes
    assert posted[1]["category"][0]["coding"][0]["code"] == "vital-signs"
    assert posted[1]["code"]["coding"][0]["code"] == "8867-4"
    assert posted[1]["valueQuantity"]["code"] == "/min"
    assert posted[1]["valueQuantity"]["system"] == "http://unitsofmeasure.org"

    assert posted[2]["category"][0]["coding"][0]["code"] == "vital-signs"
    assert posted[2]["code"]["coding"][0]["code"] == "8310-5"
    assert posted[2]["valueQuantity"]["code"] == "Cel"

    assert posted[3]["category"][0]["coding"][0]["code"] == "vital-signs"
    assert posted[3]["code"]["coding"][0]["code"] == "59408-5"
    assert posted[3]["valueQuantity"]["code"] == "%"

    # 5-6. Lab fields -> laboratory with LOINC and UCUM valueQuantity
    assert posted[4]["category"][0]["coding"][0]["code"] == "laboratory"
    assert posted[4]["code"]["coding"][0]["code"] == "2345-7"
    assert posted[4]["valueQuantity"] == {
        "value": 6.8,
        "unit": "mmol/L",
        "system": "http://unitsofmeasure.org",
        "code": "mmol/L",
    }

    assert posted[5]["category"][0]["coding"][0]["code"] == "laboratory"
    assert posted[5]["code"]["coding"][0]["code"] == "6690-2"
    assert posted[5]["valueQuantity"] == {
        "value": 7.2,
        "unit": "10^9/L",
        "system": "http://unitsofmeasure.org",
        "code": "10*9/L",
    }


def test_review_non_observation_fields_saved_in_accepted_fields_without_clinical_post(api: Any) -> None:
    tc, deps, posted, _, ex, _ = _setup(api)
    rx_job_id = _seed_job(deps, patient_id=PID_CARE, doc_type=DOC_TYPE_PRESCRIPTION, fields=[])
    ref_job_id = _seed_job(deps, patient_id=PID_CARE, doc_type=DOC_TYPE_REFERRAL, fields=[])

    with tc:
        r_rx = tc.post(
            f"/api/v1/ai/extractions/{rx_job_id}/review",
            json={
                "decision": "accepted",
                "fields": [
                    {"name": "medication_name", "value": "Metformin", "unit": None},
                    {"name": "dosage", "value": 500, "unit": "mg"},
                    {"name": "frequency", "value": "twice daily", "unit": None},
                ],
            },
            headers={**bearer(**NURSE), "Idempotency-Key": "non-obs-rx"},
        )
        assert r_rx.status_code == 200, r_rx.text
        rx_body = r_rx.json()
        assert rx_body["status"] == JobStatus.ACCEPTED.value
        assert rx_body["review"]["createdObservationIds"] == []
        assert rx_body["review"]["acceptedFields"] == [
            {"name": "medication_name", "value": "Metformin", "unit": None},
            {"name": "dosage", "value": 500, "unit": "mg"},
            {"name": "frequency", "value": "twice daily", "unit": None},
        ]

        r_ref = tc.post(
            f"/api/v1/ai/extractions/{ref_job_id}/review",
            json={
                "decision": "accepted",
                "fields": [
                    {"name": "specialty", "value": "Cardiology", "unit": None},
                    {"name": "reason", "value": "Persistent hypertension", "unit": None},
                    {"name": "urgency", "value": "routine", "unit": None},
                ],
            },
            headers={**bearer(**NURSE), "Idempotency-Key": "non-obs-ref"},
        )
        assert r_ref.status_code == 200, r_ref.text
        ref_body = r_ref.json()
        assert ref_body["status"] == JobStatus.ACCEPTED.value
        assert ref_body["review"]["createdObservationIds"] == []
        assert len(ref_body["review"]["acceptedFields"]) == 3

    assert posted == []
    assert ex.calls == []


def test_review_rejects_mismatched_vital_unit_invalid_values_and_unmapped_lab_fields_422(api: Any) -> None:
    tc, deps, posted, _, ex, _ = _setup(api)
    job_id = _seed_job(deps, patient_id=PID_CARE, doc_type=DOC_TYPE_LAB_RESULT)

    invalid_cases = [
        ("weight-lb", [{"name": "weight", "value": 150, "unit": "lb"}]),
        ("height-in", [{"name": "height", "value": 70, "unit": "in"}]),
        ("temp-f", [{"name": "temperature", "value": 98.6, "unit": "F"}]),
        ("bp-invalid", [{"name": "blood_pressure", "value": "invalid", "unit": "mmHg"}]),
        ("bp-unit", [{"name": "blood_pressure", "value": "120/80", "unit": "kPa"}]),
        ("glucose-nan", [{"name": "glucose", "value": "not-a-number", "unit": "mmol/L"}]),
        ("unmapped-ferritin", [{"name": "ferritin", "value": 120, "unit": "ng/mL"}]),
    ]

    with tc:
        for key, fields in invalid_cases:
            r = tc.post(
                f"/api/v1/ai/extractions/{job_id}/review",
                json={"decision": "accepted", "fields": fields},
                headers={**bearer(**DOCTOR), "Idempotency-Key": f"bad-{key}"},
            )
            assert r.status_code == 422, f"{key}: expected 422, got {r.status_code} ({r.text})"
            assert r.json()["code"] == "validation-error", f"{key}: {r.json()}"

    assert posted == []
    assert ex.calls == []
    job = get_job(deps.db, job_id)
    assert job is not None and job["status"] == JobStatus.NEEDS_REVIEW.value


def test_review_lost_clinical_response_retry_reuses_existing_observation_without_duplicate(api: Any) -> None:
    saved_in_clinical: list[dict[str, Any]] = []
    post_calls = {"n": 0}
    get_calls = {"n": 0}

    def handler(req: httpx.Request) -> httpx.Response:
        if req.method == "POST" and req.url.path == "/fhir/Observation":
            post_calls["n"] += 1
            body = json.loads(req.read().decode("utf-8"))
            saved = {**body, "id": f"obs-saved-{post_calls['n']}"}
            saved_in_clinical.append(saved)
            if post_calls["n"] == 1:
                # Observation was persisted in Clinical, but response was lost due to timeout.
                raise httpx.ReadTimeout("simulated lost response")
            return httpx.Response(201, json=saved)

        if req.method == "GET" and req.url.path == "/fhir/Observation":
            get_calls["n"] += 1
            patient = req.url.params.get("patient")
            code = req.url.params.get("code")
            matches = [
                obs
                for obs in saved_in_clinical
                if obs.get("subject", {}).get("reference") == f"Patient/{patient}"
                and any(c.get("code") == code for c in obs.get("code", {}).get("coding", []))
            ]
            return httpx.Response(
                200,
                json={"resourceType": "Bundle", "type": "searchset", "entry": [{"resource": m} for m in matches]},
            )
        return httpx.Response(404)

    directory = StaticDirectory({"dr-cardio": ("cardiology",)}, {("dr-cardio", PID_CARE)})
    tc, deps = api(
        directory=directory,
        exchanger=FakeExchanger(),
        clinical_http=httpx.Client(transport=httpx.MockTransport(handler), base_url="http://clinical"),
    )
    deps.settings.clinical_url = "http://clinical"
    job_id = _seed_job(deps, patient_id=PID_CARE)
    payload = {"decision": "accepted", "fields": [{"name": "glucose", "value": 6.8, "unit": "mmol/L"}]}

    with tc:
        # Attempt 1: Clinical saves obs-saved-1, then times out before AI receives the response -> 503
        r1 = tc.post(
            f"/api/v1/ai/extractions/{job_id}/review",
            json=payload,
            headers={**bearer(**DOCTOR), "Idempotency-Key": "lost-resp-1"},
        )
        assert r1.status_code == 503
        mid = get_job(deps.db, job_id)
        assert mid is not None
        assert mid["status"] == JobStatus.NEEDS_REVIEW.value
        assert mid["reviewAttempts"] == 1
        assert mid["createdObservationsByField"] == {}

        # Attempt 2: find_existing_observation locates obs-saved-1 -> 0 duplicate POSTs!
        r2 = tc.post(
            f"/api/v1/ai/extractions/{job_id}/review",
            json=payload,
            headers={**bearer(**DOCTOR), "Idempotency-Key": "lost-resp-2"},
        )
        assert r2.status_code == 200, r2.text
        body = r2.json()
        assert body["status"] == JobStatus.ACCEPTED.value
        assert body["review"]["createdObservationIds"] == ["obs-saved-1"]

    assert post_calls["n"] == 1
    assert get_calls["n"] == 1
    assert len(saved_in_clinical) == 1


def test_review_reclaims_expired_reviewing_lock_instead_of_permanent_409(api: Any) -> None:
    tc, deps, posted, _, _, _ = _setup(api)
    job_id = _seed_job(deps, patient_id=PID_CARE, status=JobStatus.REVIEWING)
    expired_at = datetime.now(UTC) - timedelta(seconds=10)
    deps.db[COLLECTION].update_one(
        {"_id": job_id},
        {
            "$set": {
                "reviewLock": {
                    "by": "dr-crashed",
                    "at": expired_at - timedelta(seconds=120),
                    "expiresAt": expired_at,
                    "token": "crashed-token",
                },
                "reviewAttempts": 1,
            }
        },
    )

    with tc:
        r = tc.post(
            f"/api/v1/ai/extractions/{job_id}/review",
            json={"decision": "accepted", "fields": [{"name": "glucose", "value": 6.8, "unit": "mmol/L"}]},
            headers={**bearer(**DOCTOR), "Idempotency-Key": "reclaim-1"},
        )
        assert r.status_code == 200, r.text
        body = r.json()
        assert body["status"] == JobStatus.ACCEPTED.value
        assert body["review"]["reviewedBy"] == "dr-cardio"
        assert body["review"]["createdObservationIds"] == ["obs-1"]

    persisted = get_job(deps.db, job_id)
    assert persisted is not None
    assert persisted["reviewAttempts"] == 2
    assert persisted["reviewLock"] is None
    assert len(posted) == 1


def test_review_non_care_doctor_without_idempotency_key_returns_403_audited(api: Any) -> None:
    tc, deps, posted, _, _, _ = _setup(api)
    job_id = _seed_job(deps, patient_id=PID_OTHER)

    with tc:
        r = tc.post(
            f"/api/v1/ai/extractions/{job_id}/review",
            json={"decision": "accepted", "fields": [{"name": "glucose", "value": 6.8, "unit": "mmol/L"}]},
            headers=bearer(**DOCTOR),
        )
        assert r.status_code == 403, r.text
        assert r.json()["code"] == "no-care-relationship"

    assert posted == []
    audit_ev = deps.db.outbox.find_one({"eventType": "shp.audit.recorded.v1"})
    assert audit_ev is not None
    data = audit_ev["payload"]["data"]
    assert data["outcome"] == "denied"
    assert data["action"] == "update"
    assert data["resource"] == f"ExtractionJob/{job_id}"
    assert data["patientId"] == PID_OTHER
    assert data["reason"] == "no-care-relationship"


@pytest.mark.parametrize(
    ("stored", "expected"),
    [
        ({"fields": [], "overallConfidence": 0.0}, None),
        ({"fields": [], "overallConfidence": 0.0, "fallback": "human-review"}, None),
        ({"overallConfidence": None}, None),
        ({"overallConfidence": 0.0}, 0.0),
    ],
)
def test_summary_tells_a_missing_confidence_from_zero(stored: dict[str, Any], expected: float | None) -> None:
    job = {
        "_id": "x1",
        "documentId": "d1",
        "patientId": "p1",
        "status": "needs-review",
        "fields": [{"name": "glucose", "value": 6.8, "confidence": 0.0}],
        **stored,
    }
    assert _format_summary(job)["overallConfidence"] == expected
