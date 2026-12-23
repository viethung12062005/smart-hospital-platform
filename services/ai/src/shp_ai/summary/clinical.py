"""Collect data for a record summary using the doctor's token (AI-19; 12 §3, 15 §7).

The user token is exchanged (RFC 8693) to the `clinical` audience, so clinical applies the full permission matrix
for that doctor (care/break-glass). The AI has no more permission than the caller. Clinical permission errors are
returned with the original code.
"""

from collections.abc import Callable
from dataclasses import dataclass
from datetime import date
from typing import Any

import httpx

from shp_ai.directory import names_of
from shp_platform.errors import ShpError

ABNORMAL = {"H", "HH", "L", "LL", "A", "AA", "HU", "LU"}
MAX_TIMELINE = 100


@dataclass(frozen=True)
class Evidence:
    key: str  # E1..En
    ref: str  # Condition/<id> ...
    kind: str  # condition | allergy | encounter | observation
    time: str
    text: str
    abnormal: bool = False


class ClinicalReader:
    def __init__(self, base_url: str, user_token: Callable[[], str], http: httpx.Client | None = None) -> None:
        self._base = base_url.rstrip("/")
        self._token = user_token
        self._http = http or httpx.Client(timeout=5.0)
        self.practitioner_names: list[str] = []  # redact before sending to an LLM outside Azure

    def _get(self, path: str, params: dict[str, Any]) -> dict[str, Any]:
        try:
            res = self._http.get(self._base + path, params=params, headers={"Authorization": f"Bearer {self._token()}"})
        except httpx.HTTPError as exc:
            raise ShpError("dependency-unavailable") from exc
        if res.status_code in (401, 403, 404):
            code = "forbidden"
            try:
                body = res.json()
                code = body.get("code") or body["issue"][0]["details"]["coding"][0]["code"]
            except (ValueError, KeyError, IndexError, TypeError):
                pass
            raise ShpError(
                code if code in ("no-care-relationship", "break-glass-required", "not-found") else "forbidden"
            )
        if res.status_code != 200:
            raise ShpError("dependency-unavailable")
        out: dict[str, Any] = res.json()
        return out

    def _bundle(self, resource: str, params: dict[str, Any]) -> list[dict[str, Any]]:
        b = self._get(f"/fhir/{resource}", {**params, "_count": 50})
        return [e["resource"] for e in b.get("entry", []) if "resource" in e]

    def patient_names(self, patient_id: str) -> tuple[str, ...]:
        """The patient's names, to mask before an LLM call; empty only when the record holds no name."""
        try:
            return names_of(self._get(f"/fhir/Patient/{patient_id}", {}))
        except (ValueError, TypeError, AttributeError):
            # `from None`: a parse error can quote the record
            raise ShpError("dependency-unavailable") from None

    def gather(self, patient_id: str, since: date) -> list[Evidence]:
        since_day = since.isoformat()
        since_instant = f"{since_day}T00:00:00Z"
        conditions = self._bundle("Condition", {"patient": patient_id})
        allergies = self._bundle("AllergyIntolerance", {"patient": patient_id})
        raw_observations = self._bundle("Observation", {"patient": patient_id})
        observations = [
            o
            for o in raw_observations
            if not o.get("effectiveDateTime") or str(o.get("effectiveDateTime"))[:10] >= since_day
        ]
        timeline: list[dict[str, Any]] = []
        cursor: str | None = None
        while len(timeline) < MAX_TIMELINE:
            params: dict[str, Any] = {"types": "encounter", "from": since_instant, "limit": 50}
            if cursor:
                params["cursor"] = cursor
            page = self._get(f"/api/v1/clinical/patients/{patient_id}/timeline", params)
            timeline += page.get("items", [])
            cursor = page.get("nextCursor")
            if not cursor:
                break
        ev: list[Evidence] = []

        def add(ref: str, kind: str, time: str, text: str, abnormal: bool = False) -> None:
            ev.append(Evidence(f"E{len(ev) + 1}", ref, kind, time, text.strip(), abnormal))

        seen_conditions: set[str] = set()
        sorted_conditions = sorted(
            conditions,
            key=lambda c: str(c.get("onsetDateTime") or c.get("recordedDate") or ""),
            reverse=True,
        )
        for c in sorted_conditions:
            code = (c.get("code", {}).get("coding") or [{}])[0]
            display = code.get("display") or c.get("code", {}).get("text", "")
            dedup_key = f"{code.get('code', '')}|{display}".strip().lower()
            if dedup_key and dedup_key in seen_conditions:
                continue
            if dedup_key:
                seen_conditions.add(dedup_key)
            status = (c.get("clinicalStatus", {}).get("coding") or [{}])[0].get("code", "")
            code_suffix = f" ({code.get('code')})" if code.get("code") else ""
            add(
                f"Condition/{c['id']}",
                "condition",
                str(c.get("onsetDateTime") or c.get("recordedDate") or ""),
                f"{display}{code_suffix} {status}".strip(),
            )
        for a in allergies:
            sub = (a.get("code", {}).get("coding") or [{}])[0].get("display") or a.get("code", {}).get("text", "")
            add(
                f"AllergyIntolerance/{a['id']}",
                "allergy",
                str(a.get("recordedDate", "")),
                f"Dị ứng {sub}, mức độ {a.get('criticality', 'không rõ')}",
            )
        for item in timeline[:MAX_TIMELINE]:
            if (item.get("practitioner") or {}).get("display"):
                self.practitioner_names.append(item["practitioner"]["display"])
            title = (item.get("title") or "Khám lâm sàng").strip()
            summary_txt = (item.get("summary") or "").strip()
            visit_text = f"{title}: {summary_txt}" if summary_txt else title
            add(item["ref"], "encounter", item.get("time", ""), visit_text)
        for o in observations:
            interp = {c.get("code") for i in o.get("interpretation", []) for c in i.get("coding", [])}
            q = o.get("valueQuantity", {})
            name = (o.get("code", {}).get("coding") or [{}])[0].get("display") or o.get("code", {}).get("text", "")
            value = f"{q.get('value', '')} {q.get('unit', '')}".strip() or str(o.get("valueString", "")).strip()
            if not value and isinstance(o.get("component"), list) and len(o["component"]) >= 2:
                comps = o["component"]
                sys_c = next(
                    (c for c in comps if any(cd.get("code") == "8480-6" for cd in c.get("code", {}).get("coding", []))),
                    comps[0],
                )
                dia_c = next(
                    (c for c in comps if any(cd.get("code") == "8462-4" for cd in c.get("code", {}).get("coding", []))),
                    comps[1],
                )
                sv = sys_c.get("valueQuantity", {}).get("value")
                dv = dia_c.get("valueQuantity", {}).get("value")
                unit = sys_c.get("valueQuantity", {}).get("unit") or "mmHg"
                if sv is not None and dv is not None:
                    value = f"{sv}/{dv} {unit}"
            flag = " (bất thường)" if interp & ABNORMAL else ""
            add(
                f"Observation/{o['id']}",
                "observation",
                str(o.get("effectiveDateTime", "")),
                f"{name} {value}{flag}",
                bool(interp & ABNORMAL),
            )
        return ev
