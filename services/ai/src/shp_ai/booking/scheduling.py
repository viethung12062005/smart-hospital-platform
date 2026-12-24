"""Client for scheduling's and clinical's public directory APIs using the patient's own token (AI-29; 12 §5).

The bot has no service token of its own: every call reuses the user's `Authorization` unchanged, so
scheduling/clinical enforce the patient's permissions (see public doctor directory & free slots only,
book/cancel only for themselves or a linked record).
"""

import urllib.parse
import uuid
from collections.abc import Callable
from datetime import date
from typing import Any

import httpx

from shp_platform.errors import ShpError


class SlotConflictError(ShpError):
    """409 slot-unavailable with the 3 nearest suggested slots (S11) — the bot proposes again instead of just
    reporting an error."""

    def __init__(self, suggestions: list[dict[str, Any]]) -> None:
        self.suggestions = suggestions
        super().__init__("slot-unavailable")


def _next_page_token(bundle: dict[str, Any]) -> tuple[bool, str | None]:
    """Whether the Bundle has a `next` link, and the `_page_token` it carries."""
    for link in bundle.get("link") or []:
        if isinstance(link, dict) and link.get("relation") == "next" and link.get("url"):
            query = urllib.parse.parse_qs(urllib.parse.urlsplit(str(link["url"])).query)
            tokens = query.get("_page_token", [])
            return True, tokens[0] if tokens else None
    return False, None


def _format_practitioner_name(resource: dict[str, Any]) -> str:
    names = resource.get("name") or []
    if not names or not isinstance(names, list):
        return ""
    first = names[0] if isinstance(names[0], dict) else {}
    text = str(first.get("text") or "").strip()
    if text:
        return text
    prefix = " ".join(str(x).strip() for x in (first.get("prefix") or []) if str(x).strip())
    family = str(first.get("family") or "").strip()
    given = " ".join(str(x).strip() for x in (first.get("given") or []) if str(x).strip())
    full = " ".join(part for part in (family, given) if part)
    if prefix and not full.lower().startswith(prefix.lower()):
        return f"{prefix} {full}".strip()
    if full and not full.upper().startswith("BS"):
        return f"BS. {full}"
    return full


def _normalize_suggested_slot(item: Any) -> dict[str, Any] | None:
    if not isinstance(item, dict):
        return None
    nested = item.get("extension")
    if isinstance(nested, list) and "id" not in item:
        slot_id = ""
        practitioner = ""
        start = ""
        end = ""
        for sub in nested:
            if not isinstance(sub, dict):
                continue
            url = str(sub.get("url") or "")
            if url == "reference":
                ref = str((sub.get("valueReference") or {}).get("reference") or sub.get("valueString") or "")
                slot_id = ref.split("/", 1)[1] if "/" in ref else ref
            elif url == "practitioner":
                practitioner = str((sub.get("valueReference") or {}).get("reference") or sub.get("valueString") or "")
            elif url == "start":
                start = str(sub.get("valueInstant") or sub.get("valueDateTime") or sub.get("valueString") or "")
            elif url == "end":
                end = str(sub.get("valueInstant") or sub.get("valueDateTime") or sub.get("valueString") or "")
        if not slot_id and not start:
            return None
        return {"id": slot_id, "practitioner": practitioner, "start": start, "end": end}

    raw_id = str(item.get("id") or "")
    if not raw_id and isinstance(item.get("reference"), str):
        raw_id = str(item["reference"])
    slot_id = raw_id.split("/", 1)[1] if raw_id.startswith("Slot/") else raw_id
    prac_raw = item.get("practitioner")
    if isinstance(prac_raw, dict):
        practitioner = str(prac_raw.get("reference") or "")
    elif isinstance(prac_raw, str):
        practitioner = prac_raw
    else:
        practitioner = ""
    start = str(item.get("start") or "")
    end = str(item.get("end") or "")
    if not slot_id and not start:
        return None
    return {"id": slot_id, "practitioner": practitioner, "start": start, "end": end}


def _extract_suggested_slots(info: Any) -> list[dict[str, Any]]:
    if not isinstance(info, dict):
        return []
    raw_items: list[Any] = []
    containers: list[Any] = [info.get("extension")]
    for issue in info.get("issue") or []:
        if isinstance(issue, dict):
            containers.append(issue.get("extension"))
    for ext in containers:
        if isinstance(ext, dict):
            slots = ext.get("suggested-slots")
            if isinstance(slots, list):
                raw_items.extend(slots)
        elif isinstance(ext, list):
            for entry in ext:
                if not isinstance(entry, dict):
                    continue
                url = str(entry.get("url") or "")
                if url == "suggested-slots" or url.endswith("/suggested-slots"):
                    nested = entry.get("extension")
                    if isinstance(nested, list):
                        raw_items.extend(nested)
    out: list[dict[str, Any]] = []
    seen: set[tuple[str, str]] = set()
    for item in raw_items:
        norm = _normalize_suggested_slot(item)
        if norm is not None:
            key = (str(norm["id"]), str(norm["start"]))
            if key not in seen:
                seen.add(key)
                out.append(norm)
    return out


class SchedulingClient:
    def __init__(
        self,
        base_url: str,
        token: Callable[[], str],
        http: httpx.Client | None = None,
        clinical_url: str | None = None,
        clinical_http: httpx.Client | None = None,
    ) -> None:
        self._base = base_url.rstrip("/")
        self._token = token
        self._http = http or httpx.Client(timeout=8.0)
        self._clinical_base = clinical_url.rstrip("/") if clinical_url else None
        self._clinical_http = clinical_http or (httpx.Client(timeout=6.0) if self._clinical_base else None)
        self._doctor_cache: dict[str, list[dict[str, str]]] = {}
        # Response bodies of this request: the data a reply may repeat without being an echo (AI-31 output check).
        self.responses: list[str] = []

    def _headers(self, idempotency_key: str | None = None, if_match: str | None = None) -> dict[str, str]:
        h = {"Authorization": f"Bearer {self._token()}"}
        if idempotency_key:
            h["Idempotency-Key"] = idempotency_key
        if if_match:
            h["If-Match"] = if_match
        return h

    def _call(self, method: str, path: str, **kw: Any) -> httpx.Response:
        try:
            res = self._http.request(method, self._base + path, **kw)
        except httpx.HTTPError as exc:
            raise ShpError("dependency-unavailable") from exc
        self.responses.append(res.text)
        return res

    @staticmethod
    def _problem_code(res: httpx.Response) -> str:
        try:
            body = res.json()
            code = body.get("code") or body["issue"][0]["details"]["coding"][0]["code"]
            return str(code)
        except (ValueError, KeyError, IndexError, TypeError):
            if res.status_code == 404:
                return "not-found"
            if res.status_code == 403:
                return "forbidden"
            if res.status_code == 412:
                return "version-conflict"
            if res.status_code == 409:
                return "invalid-state-transition"
            return "validation-failed"

    # ---------------- C9: public doctor directory by specialty ----------------
    def list_doctors(self, specialty: str) -> list[dict[str, str]]:
        if specialty in self._doctor_cache:
            return self._doctor_cache[specialty]
        if not self._clinical_base or not self._clinical_http:
            return []
        try:
            roles_res = self._clinical_http.get(
                f"{self._clinical_base}/fhir/PractitionerRole",
                params={"_count": 100},
                headers=self._headers(),
            )
            pracs_res = self._clinical_http.get(
                f"{self._clinical_base}/fhir/Practitioner",
                params={"_count": 100},
                headers=self._headers(),
            )
            self.responses.extend([roles_res.text, pracs_res.text])
            if roles_res.status_code != 200 or pracs_res.status_code != 200:
                return []
            practitioners: dict[str, str] = {}
            for entry in pracs_res.json().get("entry", []):
                res = entry.get("resource") or {}
                if res.get("resourceType") == "Practitioner" and res.get("id"):
                    practitioners[str(res["id"])] = _format_practitioner_name(res)
            for entry in roles_res.json().get("entry", []):
                res = entry.get("resource") or {}
                if res.get("resourceType") == "Practitioner" and res.get("id"):
                    practitioners[str(res["id"])] = _format_practitioner_name(res)
            doctors: list[dict[str, str]] = []
            seen: set[str] = set()
            for entry in roles_res.json().get("entry", []):
                role = entry.get("resource") or {}
                if role.get("resourceType") != "PractitionerRole" or role.get("active") is False:
                    continue
                codes = [
                    c.get("code")
                    for sp in (role.get("specialty") or [])
                    for c in (sp.get("coding") or [])
                    if isinstance(c, dict)
                ]
                if specialty not in codes:
                    continue
                ref = str((role.get("practitioner") or {}).get("reference") or "")
                pid = ref.split("/", 1)[1] if "/" in ref else ref
                if not pid or pid in seen:
                    continue
                seen.add(pid)
                display = practitioners.get(pid) or str((role.get("practitioner") or {}).get("display") or pid)
                doctors.append({"practitionerId": pid, "name": display})
            self._doctor_cache[specialty] = doctors
            return doctors
        except (httpx.HTTPError, ValueError, KeyError, TypeError):
            return []

    # ---------------- S8: find slots ----------------
    def search_slots(
        self,
        specialty: str,
        start: date,
        end: date,
        practitioner_id: str | None = None,
        limit: int = 100,
        max_pages: int = 5,
    ) -> list[dict[str, Any]]:
        base_params: dict[str, Any] = {
            "specialty": specialty,
            "status": "free",
            "start": [f"ge{start.isoformat()}", f"lt{end.isoformat()}"],
            "_count": min(max(limit, 1), 100),
        }
        if practitioner_id:
            base_params["practitioner"] = f"Practitioner/{practitioner_id}"
        slots: list[dict[str, Any]] = []
        page_token: str | None = None
        for _ in range(max_pages):
            params = dict(base_params)
            if page_token:
                params["_page_token"] = page_token
            res = self._call("GET", "/fhir/Slot", params=params, headers=self._headers())
            if res.status_code != 200:
                raise ShpError(self._problem_code(res))
            bundle = res.json()
            slots.extend(e["resource"] for e in bundle.get("entry", []) if isinstance(e, dict) and "resource" in e)
            _, next_tok = _next_page_token(bundle)
            if not next_tok or next_tok == page_token:
                break
            page_token = next_tok
        return slots

    # ---------------- S13: my own appointments ----------------
    def my_appointments(self, patient_id: str, status: str = "booked", max_pages: int = 20) -> list[dict[str, Any]]:
        """All matching appointments. Raises rather than return a partial list: cancel resolution needs them all."""
        params: dict[str, Any] = {
            "patient": f"Patient/{patient_id}",
            "status": status,
            "_sort": "date",
            "_count": 100,
        }
        appointments: list[dict[str, Any]] = []
        for _ in range(max_pages):
            res = self._call("GET", "/fhir/Appointment", params=params, headers=self._headers())
            if res.status_code != 200:
                raise ShpError(self._problem_code(res))
            bundle = res.json()
            appointments.extend(e["resource"] for e in bundle.get("entry", []))
            has_next, token = _next_page_token(bundle)
            if not has_next:
                return appointments
            if not token or token == params.get("_page_token"):
                break
            params = {**params, "_page_token": token}
        raise ShpError("dependency-unavailable")

    # ---------------- S11: book (called only after the user confirms, AI8) ----------------
    def book(self, slot_id: str, patient_id: str, comment: str | None, idempotency_key: str) -> dict[str, Any]:
        parameters: list[dict[str, Any]] = [
            {"name": "slot", "valueReference": {"reference": f"Slot/{slot_id}"}},
            {"name": "patient", "valueReference": {"reference": f"Patient/{patient_id}"}},
            {"name": "channel", "valueCode": "chatbot"},
        ]
        if comment:
            parameters.append({"name": "comment", "valueString": comment})
        body = {"resourceType": "Parameters", "parameter": parameters}
        res = self._call(
            "POST", "/fhir/Appointment/$book", json=body, headers=self._headers(idempotency_key=idempotency_key)
        )
        if res.status_code == 409:
            # S11: a 409 on $book always means slot-unavailable; OperationOutcome carries extension[suggested-slots]
            info = res.json() if res.content else {}
            raise SlotConflictError(_extract_suggested_slots(info))
        if res.status_code not in (200, 201):
            raise ShpError(self._problem_code(res))
        return dict(res.json())

    # ---------------- S12 / S14: read & cancel appointment ----------------
    def get_appointment(self, appointment_id: str) -> tuple[dict[str, Any], str]:
        res = self._call("GET", f"/fhir/Appointment/{appointment_id}", headers=self._headers())
        if res.status_code != 200:
            raise ShpError(self._problem_code(res))
        data = dict(res.json()) if res.content else {}
        etag = (res.headers.get("ETag") or "").strip()
        if not etag or etag == "*":
            meta = data.get("meta")
            version_id = meta.get("versionId", 1) if isinstance(meta, dict) and meta.get("versionId") else 1
            etag = f'W/"{version_id}"'
        return data, etag

    def cancel(self, appointment_id: str, etag: str | None, idempotency_key: str) -> dict[str, Any]:
        resolved_etag = (etag or "").strip()
        if not resolved_etag or resolved_etag == "*":
            _, resolved_etag = self.get_appointment(appointment_id)
        body = {"resourceType": "Parameters", "parameter": [{"name": "reason", "valueCode": "patient-request"}]}
        res = self._call(
            "POST",
            f"/fhir/Appointment/{appointment_id}/$cancel",
            json=body,
            headers=self._headers(idempotency_key=idempotency_key, if_match=resolved_etag),
        )
        if res.status_code != 200:
            raise ShpError(self._problem_code(res))
        return dict(res.json())


def new_idempotency_key() -> str:
    return str(uuid.uuid4())
