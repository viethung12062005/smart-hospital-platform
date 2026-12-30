"""ml service: appointment event consumer, no-show scoring, observability API (11 §3), Prometheus metrics.

M1 GET /api/v1/ml/predictions?appointment=  (nurse, admin; audited)
M2 GET /api/v1/ml/model                     (admin)
M3 POST /internal/v1/ml/predict             (service token: scheduling, CI)
"""

import logging
import re
import threading
import uuid
from collections.abc import AsyncIterator, Callable
from contextlib import asynccontextmanager
from typing import Annotated, Any

from fastapi import Depends, FastAPI, Query, Request, Response
from prometheus_client import CONTENT_TYPE_LATEST, generate_latest
from pydantic import BaseModel, Field
from pymongo import DESCENDING, MongoClient

from shp_ml.consent import ClinicalConsentChecker, ConsentChecker, FailClosedConsentChecker
from shp_ml.consumer import TYPES, NoShowConsumer, iso
from shp_ml.features import FEATURES
from shp_ml.monitor import start_daily
from shp_ml.registry import FileRegistry, MlflowRegistry, Registry
from shp_ml.serving import ModelHolder, start_poller
from shp_ml.settings import Settings
from shp_ml.store import ensure_schema
from shp_platform import audit, events, mongo
from shp_platform.bus import Bus, RabbitBus, start_consumer
from shp_platform.errors import ShpError, install_error_handlers
from shp_platform.logging import configure_logging
from shp_platform.security import Authenticator, AuthSettings, Principal
from shp_platform.service_token import ServiceTokenProvider, StaticToken
from shp_platform.telemetry import install_tracing

LOG = logging.getLogger("shp.ml")
TRACE_ID = re.compile(r"[0-9a-f]{32}")  # the W3C trace id the Java audit records carry


class State:
    """Runtime dependencies; tests swap in a fake via `build_app`."""

    def __init__(self, settings: Settings, client: Any, holder: ModelHolder, registry: Registry | None) -> None:
        self.settings = settings
        self.client = client
        self.db = client[settings.mongodb_db] if client is not None else None
        self.holder = holder
        self.registry = registry


def make_registry(s: Settings) -> Registry | None:
    if s.mlflow_tracking_uri:
        return MlflowRegistry(s.mlflow_tracking_uri)
    if s.registry_dir:
        from pathlib import Path

        return FileRegistry(Path(s.registry_dir))
    return None


def make_bus(s: Settings) -> Bus | None:
    if s.rabbitmq_url:
        return RabbitBus(s.rabbitmq_url)
    return None


class PredictRequest(BaseModel):
    lead_time_days: float = Field(ge=0, le=366)
    prior_booked: int = Field(ge=0)
    prior_noshow: int = Field(ge=0)
    prior_late_cancel: int = Field(ge=0)
    noshow_rate_smoothed: float = Field(ge=0, le=1)
    days_since_last_noshow: int = Field(ge=0)
    is_first_visit: int = Field(ge=0, le=1)
    start_hour: str = Field(pattern=r"^\d{1,2}$")
    weekday: str = Field(pattern=r"^[1-7]$")
    specialty: str = Field(min_length=1, max_length=64)
    channel: str = Field(pattern=r"^(web|chatbot|staff)$")
    age_band: str = Field(pattern=r"^(\d{1,3}-\d{1,3}|unknown)$")


def build_app(
    state_factory: Callable[[], State],
    auth: Authenticator,
    predict_callers: list[str],
    start_background: bool = True,
) -> FastAPI:
    holder_box: dict[str, State] = {}

    @asynccontextmanager
    async def lifespan(_: FastAPI) -> AsyncIterator[None]:
        st = state_factory()
        holder_box["state"] = st
        stop = threading.Event()
        if start_background and st.db is not None:
            ensure_schema(st.db)
            st.holder.refresh()
            start_poller(st.holder, st.settings.model_poll_seconds, stop)
            start_daily(st.db, st.holder, stop)  # ML-10: 02:00 Vietnam time
            bus = make_bus(st.settings)
            if bus is not None:
                import os

                checker: ConsentChecker = FailClosedConsentChecker()
                clinical_url = st.settings.clinical_url or os.environ.get("SHP_CLINICAL_URL", "")
                if clinical_url:
                    tok_url = os.environ.get("OIDC_TOKEN_ENDPOINT") or os.environ.get("TOKEN_ENDPOINT", "")
                    cid = os.environ.get("OIDC_CLIENT_ID") or os.environ.get("CLIENT_ID", "svc-ml")
                    csec = os.environ.get("OIDC_CLIENT_SECRET") or os.environ.get("CLIENT_SECRET", "")
                    cfile = os.environ.get("OIDC_CLIENT_ASSERTION_FILE") or os.environ.get("CLIENT_ASSERTION_FILE", "")
                    if tok_url:
                        tokens = ServiceTokenProvider(tok_url, cid, csec, assertion_file=cfile)
                        checker = ClinicalConsentChecker(clinical_url, tokens)
                    else:
                        checker = ClinicalConsentChecker(clinical_url, StaticToken())
                else:
                    LOG.warning(
                        "ML consumer starting without CLINICAL_URL / SHP_CLINICAL_URL; "
                        "all no-show scoring will fail closed as consent-unavailable"
                    )
                consumer = NoShowConsumer(
                    st.client, st.db, st.holder, st.settings.consumer_name, consent_checker=checker
                )
                start_consumer(
                    bus,
                    st.settings.consumer_name,
                    TYPES,
                    lambda raw, n: (
                        events.consume(
                            raw,
                            st.settings.consumer_name,
                            consumer.handle,
                            _NoInbox(),
                            n,
                            tracer=tracing.get_tracer(__name__),
                        ).outcome
                    ),
                    stop,
                )
                _start_relay(st, bus, stop)
        yield
        stop.set()

    app = FastAPI(title="shp-ml", version="0.1.0", lifespan=lifespan)
    install_error_handlers(app)
    tracing = install_tracing(app, "ml")

    def state() -> State:
        return holder_box["state"]

    @app.get("/health/live")
    def live() -> dict[str, str]:
        return {"status": "Healthy"}

    @app.get("/health/ready")
    def ready() -> dict[str, str]:
        st = state()
        if st.client is not None:
            try:
                st.client.admin.command("ping")
            except Exception as exc:  # noqa: BLE001
                raise ShpError("dependency-unavailable") from exc
        # A pod pinned to a model version (MLO-03 canary) is ready only once that version is loaded: a canary with a
        # version that cannot be loaded never takes traffic, and the Rollout does not progress.
        pinned = st.holder.pinned_version
        prod = st.holder.production()
        if pinned is not None and (prod is None or prod[0].version != pinned):
            raise ShpError("dependency-unavailable")
        return {"status": "Healthy"}

    @app.get("/info")
    def info() -> dict[str, str]:
        s = state().settings
        return {"name": s.service_name, "version": s.version, "gitSha": s.git_sha}

    @app.get("/metrics")
    def metrics() -> Response:
        return Response(generate_latest(), media_type=CONTENT_TYPE_LATEST)

    def refused(request: Request, principal: Principal, reason: str) -> None:
        """A role refusal on a prediction is an audited decision (NFR-SEC5); the appointment id is not in the record."""
        _safe_audit(state(), principal, request, "Appointment", None, "denied", reason=reason)

    @app.get("/api/v1/ml/predictions")
    def get_prediction(
        request: Request,
        principal: Annotated[Principal, Depends(auth.require_roles("nurse", "admin", on_deny=refused))],
        appointment: Annotated[uuid.UUID, Query()],
    ) -> dict[str, Any]:
        st = state()
        if st.db is None:
            raise ShpError("dependency-unavailable")
        try:
            doc = st.db.predictions.find_one(
                {"appointmentId": str(appointment), "shadow": {"$ne": True}}, sort=[("predictedAt", DESCENDING)]
            )
        except Exception:
            _safe_audit(st, principal, request, f"Appointment/{appointment}", None, "error", reason="query-failed")
            raise
        if doc is None:
            # a 404 on patient data is a denial (15 §6)
            _safe_audit(st, principal, request, f"Appointment/{appointment}", None, "denied", reason="not-found")
            raise ShpError("not-found")
        patient_id = None
        try:
            patient_id = str(uuid.UUID(str(doc["patientId"])))
            f = doc.get("features", {})
            out = {
                "appointmentId": doc["appointmentId"],
                "score": doc["score"],
                "threshold": doc["threshold"],
                "highRisk": doc["highRisk"],
                "modelName": doc["modelName"],
                "modelVersion": doc["modelVersion"],
                "predictedAt": iso(doc["predictedAt"]),
                "features": {k: f.get(k) for k in FEATURES if k in f},
            }
        except Exception:
            _safe_audit(
                st,
                principal,
                request,
                f"Appointment/{appointment}",
                patient_id,
                "error",
                reason="request-failed",
            )
            raise
        _audit(st, principal, request, f"Appointment/{appointment}", patient_id, "success")
        return out

    def model_refused(request: Request, principal: Principal, reason: str) -> None:
        """A role refusal on the model card is an audited decision too; the card itself holds no patient data."""
        _safe_audit(state(), principal, request, "Model", None, "denied", reason=reason)

    @app.get("/api/v1/ml/model")
    def get_model(
        _: Annotated[Principal, Depends(auth.require_roles("admin", on_deny=model_refused))],
    ) -> dict[str, Any]:
        prod = state().holder.production()
        if prod is None:
            raise ShpError("not-found")
        model, meta = prod
        m = meta.get("metrics", {})
        cand = state().holder.candidate()
        return {
            "modelName": model.name,
            "modelVersion": model.version,
            "threshold": model.threshold,
            "registeredAt": meta.get("registeredAt"),
            "datasetSha256": meta.get("datasetSha256"),
            "metrics": {k: m.get(k) for k in ("auc", "baselineAuc", "ece", "latencyP95Ms", "positiveRate")},
            "shadowCandidateVersion": cand.version if cand else None,
        }

    def caller_refused(request: Request, principal: Principal, reason: str) -> None:
        claimed = principal.claims.get("roles")
        # a service identity is `system` (15 §7), whatever other roles its token holds; a person keeps their role
        service = isinstance(claimed, list) and any(str(x).startswith("internal.") for x in claimed)
        actor_role = "system" if service else None
        _safe_audit(state(), principal, request, "Prediction", None, "denied", reason=reason, actor_role=actor_role)

    @app.post("/internal/v1/ml/predict")
    def predict(
        request: Request,
        body: PredictRequest,
        principal: Annotated[Principal, Depends(auth.require_service("ml", *predict_callers, on_deny=caller_refused))],
    ) -> dict[str, Any]:
        st = state()
        reason = "request-failed"
        try:
            result = st.holder.score(body.model_dump())
            if result is None:
                reason = "model-unavailable"
                raise ShpError("dependency-unavailable")
            out = {"score": result.score, "highRisk": result.high_risk, "modelVersion": result.model_version}
        except Exception:
            _safe_audit(st, principal, request, "Prediction", None, "error", reason=reason, actor_role="system")
            raise
        _audit(st, principal, request, "Prediction", None, "success", actor_role="system")
        return out

    return app


class _NoInbox:
    """The real inbox lives inside NoShowConsumer's transaction (mongo.handle_once); the outer layer does not write it
    again."""

    def seen(self, consumer: str, event_id: str) -> bool:
        return False

    def mark(self, consumer: str, event_id: str) -> None:
        return None


def _audit(
    st: State,
    p: Principal,
    request: Request,
    resource: str,
    patient_id: str | None,
    outcome: str,
    reason: str | None = None,
    actor_role: str | None = None,
) -> None:
    if st.client is None or st.db is None:
        return
    trace_id = request.headers.get("x-request-id")
    rec = audit.build(
        service="ml",
        action="read",
        outcome=outcome,
        actor_subject=p.subject,
        actor_role=actor_role or (sorted(p.roles)[0] if p.roles else "system"),
        resource=resource,
        patient_id=uuid.UUID(patient_id) if patient_id else None,
        purpose_of_use="HOPERAT",
        reason=reason,
        trace_id=trace_id if trace_id and TRACE_ID.fullmatch(trace_id) else None,  # set by the caller
        client_ip=request.client.host if request.client else None,
        user_agent=request.headers.get("user-agent"),
    )
    db = st.db
    mongo.in_transaction(st.client, lambda s: mongo.add_to_outbox(db, s, audit.to_event(rec)))


def _safe_audit(
    st: State,
    p: Principal,
    request: Request,
    resource: str,
    patient_id: str | None,
    outcome: str,
    reason: str | None = None,
    actor_role: str | None = None,
) -> None:
    """`_audit` on a path that already refuses or fails: a failed write is logged and the caller still gets the
    original 403/404/error."""
    try:
        _audit(st, p, request, resource, patient_id, outcome, reason, actor_role)
    except Exception as exc:  # noqa: BLE001 - the original answer is the one the caller sees
        LOG.error("could not write an audit record: %s", type(exc).__name__)


def _start_relay(st: State, bus: Bus, stop: threading.Event) -> None:
    db = st.db
    assert db is not None

    def loop() -> None:
        while not stop.wait(1.0):
            try:
                mongo.relay_once(db, bus)
            except Exception as exc:  # noqa: BLE001 - bus error: retry next round, the event stays in the outbox
                LOG.warning("outbox relay failed: %s", type(exc).__name__)

    threading.Thread(target=loop, name="outbox-relay", daemon=True).start()


def _default_state() -> State:
    s = Settings()
    client: Any = MongoClient(s.mongodb_uri, tz_aware=True) if s.mongodb_uri else None
    registry = make_registry(s)
    holder = ModelHolder(
        registry,
        s.shadow_enabled,
        s.shadow_psi_window,
        s.shadow_psi_min_pairs,
        serving_version=s.serving_model_version or None,
    )
    return State(s, client, holder, registry)


configure_logging(service="ml")
app = build_app(_default_state, Authenticator(AuthSettings.from_env()), Settings().callers())
