"""Real-time, fail-closed AI-processing consent check for ML no-show scoring (09 C34, AC-CS.1)."""

import logging
from enum import StrEnum
from typing import Protocol

import httpx

from shp_ml.metrics import CONSENT_CHECK_ERRORS, CONSENT_CHECKS

LOG = logging.getLogger("shp.ml.consent")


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
        CONSENT_CHECKS.labels(outcome="unavailable").inc()
        CONSENT_CHECK_ERRORS.labels(reason="unconfigured").inc()
        LOG.warning(
            "ML consent checker is unconfigured (CLINICAL_URL / SHP_CLINICAL_URL empty); failing closed for patient=%s",
            patient_id,
        )
        return ConsentState.UNAVAILABLE


class ClinicalConsentChecker:
    """Calls clinical C34 `GET /internal/v1/patients/{id}/consents/check?purpose=ai-processing`.

    Never cached; any transport error, non-200 status, or malformed payload fails closed as UNAVAILABLE
    and records both a Prometheus metric and a warning log so rollout mismatches are immediately visible.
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
            CONSENT_CHECKS.labels(outcome="unavailable").inc()
            CONSENT_CHECK_ERRORS.labels(reason="unconfigured").inc()
            LOG.warning("ML consent checker has empty clinical base_url; failing closed for patient=%s", patient_id)
            return ConsentState.UNAVAILABLE
        try:
            tok = self._tokens.token("clinical")
            res = self._http.get(
                f"{self._base}/internal/v1/patients/{patient_id}/consents/check",
                params={"purpose": "ai-processing"},
                headers={"Authorization": f"Bearer {tok}"},
            )
        except Exception as exc:  # noqa: BLE001
            CONSENT_CHECKS.labels(outcome="unavailable").inc()
            CONSENT_CHECK_ERRORS.labels(reason="transport").inc()
            LOG.warning(
                "clinical C34 consent check failed (transport/token error: %s) for patient=%s; failing closed",
                type(exc).__name__,
                patient_id,
            )
            return ConsentState.UNAVAILABLE
        if res.status_code != 200:
            CONSENT_CHECKS.labels(outcome="unavailable").inc()
            if res.status_code == 404:
                CONSENT_CHECK_ERRORS.labels(reason="endpoint_not_found").inc()
                LOG.warning(
                    "clinical C34 consent check returned 404 for patient=%s; "
                    "clinical may be deployed without C34 — failing closed",
                    patient_id,
                )
            elif res.status_code in (401, 403):
                CONSENT_CHECK_ERRORS.labels(reason="unauthorized").inc()
                LOG.warning(
                    "clinical C34 consent check returned %d for patient=%s; "
                    "verify Keycloak svc-ml call-clinical scope and internal.clinical role — failing closed",
                    res.status_code,
                    patient_id,
                )
            else:
                CONSENT_CHECK_ERRORS.labels(reason="http_status").inc()
                LOG.warning(
                    "clinical C34 consent check returned HTTP %d for patient=%s; failing closed",
                    res.status_code,
                    patient_id,
                )
            return ConsentState.UNAVAILABLE
        try:
            body = res.json()
        except ValueError:
            CONSENT_CHECKS.labels(outcome="unavailable").inc()
            CONSENT_CHECK_ERRORS.labels(reason="invalid_payload").inc()
            LOG.warning(
                "clinical C34 consent check returned non-JSON payload for patient=%s; failing closed",
                patient_id,
            )
            return ConsentState.UNAVAILABLE
        if not isinstance(body, dict) or not isinstance(body.get("granted"), bool):
            CONSENT_CHECKS.labels(outcome="unavailable").inc()
            CONSENT_CHECK_ERRORS.labels(reason="invalid_payload").inc()
            LOG.warning(
                "clinical C34 consent check returned malformed payload for patient=%s; failing closed",
                patient_id,
            )
            return ConsentState.UNAVAILABLE
        state = ConsentState.GRANTED if body["granted"] else ConsentState.DENIED
        CONSENT_CHECKS.labels(outcome=state.value).inc()
        return state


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
