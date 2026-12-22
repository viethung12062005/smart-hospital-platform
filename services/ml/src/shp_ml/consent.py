"""Real-time, fail-closed AI-processing consent check for ML no-show scoring (09 C34, AC-CS.1)."""

from enum import StrEnum
from typing import Protocol

import httpx


class ConsentState(StrEnum):
    GRANTED = "granted"
    DENIED = "denied"
    UNAVAILABLE = "unavailable"


class TokenSource(Protocol):
    def token(self, target: str) -> str: ...


class ConsentChecker(Protocol):
    def check_ai_processing(self, patient_id: str) -> ConsentState: ...


class FailClosedConsentChecker:
    """Default checker when no clinical consent client is configured: always fails closed."""

    def check_ai_processing(self, patient_id: str) -> ConsentState:
        return ConsentState.UNAVAILABLE


class ClinicalConsentChecker:
    """Calls clinical C34 `GET /internal/v1/patients/{id}/consents/check?purpose=ai-processing`.

    Never cached; any transport error, non-200 status, or malformed payload fails closed as UNAVAILABLE.
    """

    def __init__(
        self,
        base_url: str,
        tokens: TokenSource,
        http: httpx.Client | None = None,
    ) -> None:
        self._base = base_url.rstrip("/")
        self._tokens = tokens
        self._http = http or httpx.Client(timeout=5.0)

    def check_ai_processing(self, patient_id: str) -> ConsentState:
        if not self._base:
            return ConsentState.UNAVAILABLE
        try:
            tok = self._tokens.token("clinical")
            res = self._http.get(
                f"{self._base}/internal/v1/patients/{patient_id}/consents/check",
                params={"purpose": "ai-processing"},
                headers={"Authorization": f"Bearer {tok}"},
            )
        except Exception:  # noqa: BLE001
            return ConsentState.UNAVAILABLE
        if res.status_code != 200:
            return ConsentState.UNAVAILABLE
        try:
            body = res.json()
        except ValueError:
            return ConsentState.UNAVAILABLE
        if not isinstance(body, dict) or not isinstance(body.get("granted"), bool):
            return ConsentState.UNAVAILABLE
        return ConsentState.GRANTED if body["granted"] else ConsentState.DENIED


class StaticConsentChecker:
    """Deterministic fake for tests."""

    def __init__(
        self,
        consented: set[str] | None = None,
        *,
        allow_all: bool = False,
        unavailable: bool = False,
    ) -> None:
        self._consented = consented if consented is not None else set()
        self._allow_all = allow_all
        self.unavailable = unavailable

    def check_ai_processing(self, patient_id: str) -> ConsentState:
        if self.unavailable:
            return ConsentState.UNAVAILABLE
        if self._allow_all or patient_id in self._consented:
            return ConsentState.GRANTED
        return ConsentState.DENIED
