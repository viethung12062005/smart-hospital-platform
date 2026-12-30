"""Runtime dependencies of the ai service, built once at startup; tests replace them with fakes."""

import functools
import logging
import re
from collections.abc import Callable
from dataclasses import dataclass, field
from typing import Any

from fastapi import Request
from opentelemetry import trace

from shp_ai.blobstore import BlobStore
from shp_ai.directory import Directory
from shp_ai.kb.embedding import Embedder
from shp_ai.kb.index import SearchIndex
from shp_ai.kb.service import KnowledgeBase
from shp_ai.settings import Settings
from shp_platform import audit, mongo
from shp_platform.errors import ShpError
from shp_platform.llm import Router
from shp_platform.security import DenyHook, Principal

LOG = logging.getLogger("shp.ai.audit")
REFUSALS = frozenset({"forbidden", "not-found", "no-care-relationship", "break-glass-required", "consent-required"})
TRACE_ID = re.compile(r"[0-9a-f]{32}")  # the W3C trace id the Java audit records carry


@dataclass
class Deps:
    settings: Settings
    client: Any  # MongoClient (tz_aware)
    blobs: BlobStore
    index: SearchIndex
    embedder: Embedder
    directory: Directory
    router: Router
    extras: dict[str, Any] = field(default_factory=dict)  # client clinical/scheduling, token exchange...
    # The app's tracer, set by build_app before startup; consumers refuse to start without it (NFR-O1).
    tracer: trace.Tracer | None = None

    @property
    def db(self) -> Any:
        return self.client[self.settings.mongodb_db]

    @property
    def kb(self) -> KnowledgeBase:
        return KnowledgeBase(self.db, self.blobs, self.index, self.embedder, self.settings.kb_container)


def primary_role(p: Principal, preferred: tuple[str, ...] = ("doctor", "nurse", "admin", "dpo", "patient")) -> str:
    for r in preferred:
        if r in p.roles:
            return r
    return "system"


def trace_id_of(request: Request | None) -> str | None:
    """`X-Request-Id` is set by the caller: only a value shaped like a trace id may enter an audit record."""
    value = request.headers.get("x-request-id") if request else None
    return value if value and TRACE_ID.fullmatch(value) else None


def record_audit(
    deps: Deps,
    principal: Principal,
    request: Request | None,
    *,
    action: str,
    resource: str,
    outcome: str = "success",
    patient_id: str | None = None,
    purpose: str | None = None,
    reason: str | None = None,
) -> None:
    """Audit E11 via the outbox (the relay publishes to the bus). Never contains questions, prompts or answers."""
    import uuid

    rec = audit.build(
        service="ai",
        action=action,
        outcome=outcome,
        actor_subject=principal.subject,
        actor_role=primary_role(principal),
        resource=resource,
        patient_id=uuid.UUID(patient_id) if patient_id else None,
        purpose_of_use=purpose,
        reason=reason,
        trace_id=trace_id_of(request),
        client_ip=request.client.host if request and request.client else None,
        user_agent=request.headers.get("user-agent") if request else None,
    )
    db = deps.db
    if request is not None:
        request.state.audited = True  # before the write: a failed write is not retried by `failures_audited`
    mongo.in_transaction(deps.client, lambda s: mongo.add_to_outbox(db, s, audit.to_event(rec)))


def safe_audit(deps: Deps, principal: Principal, request: Request | None, **record: Any) -> None:
    """`record_audit` on a path that already refuses or fails: a failed write is logged and the caller still gets the
    original 403/404/error."""
    try:
        record_audit(deps, principal, request, **record)
    except Exception as exc:  # noqa: BLE001 - the original answer is the one the caller sees
        LOG.error("could not write an audit record: %s", type(exc).__name__)


def audit_failure(
    deps: Deps,
    principal: Principal,
    request: Request | None,
    error: BaseException,
    *,
    fallback: str = "request-failed",
    **record: Any,
) -> None:
    """The one record of a patient-data request that ends in `error`: `denied` with its code for a refusal (also one
    answered by clinical or scheduling), `error` with `fallback` otherwise."""
    code = error.info.code if isinstance(error, ShpError) else None
    if code in REFUSALS:
        safe_audit(deps, principal, request, outcome="denied", reason=code, **record)
    else:
        safe_audit(deps, principal, request, outcome="error", reason=fallback, **record)


def refusal_hook(deps_fn: Callable[[], Deps], action: str, resource: str) -> DenyHook:
    """The `on_deny` of a route dependency: a role or clinical-barring refusal is audited as denied (NFR-SEC5)."""

    def hook(request: Request, principal: Principal, reason: str) -> None:
        safe_audit(deps_fn(), principal, request, action=action, resource=resource, outcome="denied", reason=reason)

    return hook


def audit_miss(
    d: Deps, principal: Principal, request: Request | None, error: ShpError, *, action: str, resource: str
) -> None:
    """Audit a not-found answer to a patient-data request: a 404 is a denial (15 §6)."""
    if error.info.code == "not-found":
        safe_audit(d, principal, request, action=action, resource=resource, outcome="denied", reason="not-found")


def failures_audited(
    deps_fn: Callable[[], Deps],
    action: str,
    resource: str | Callable[[dict[str, Any]], str],
    *,
    refusals_only: bool = False,
    skip: tuple[str, ...] = (),
) -> Callable[[Callable[..., Any]], Callable[..., Any]]:
    """For a sync route with `request` and `p`: when it raises before it wrote its audit record, write the one record of
    the decision (NFR-SEC5): `denied` for a refusal, `error` otherwise. The handler may set `request.state.patient_id`
    and `request.state.purpose`. A failure to write is logged and never replaces the error of the request."""

    def decorate(fn: Callable[..., Any]) -> Callable[..., Any]:
        @functools.wraps(fn)  # FastAPI reads the signature of `fn`
        def wrapper(**kwargs: Any) -> Any:
            try:
                return fn(**kwargs)
            except Exception as exc:
                request: Request = kwargs["request"]
                code = exc.info.code if isinstance(exc, ShpError) else "request-failed"
                refused = code in REFUSALS
                if not getattr(request.state, "audited", False) and code not in skip and (refused or not refusals_only):
                    patient = getattr(request.state, "patient_id", None) or kwargs.get("patient_id")
                    audit_failure(
                        deps_fn(),
                        kwargs["p"],
                        request,
                        exc,
                        fallback=code,
                        action=action,
                        resource=resource if isinstance(resource, str) else resource(kwargs),
                        patient_id=str(patient) if patient else None,
                        purpose=getattr(request.state, "purpose", None),
                    )
                raise

        return wrapper

    return decorate
