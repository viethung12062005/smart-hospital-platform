"""AI9: knowledge base management (12 §6).

Admins upload, replace and remove files; doctors approve documents for their own department; admins approve
all departments.
"""

import threading
from collections.abc import Callable
from typing import Annotated, Any

from fastapi import APIRouter, Depends, File, Form, Request, UploadFile
from fastapi.concurrency import run_in_threadpool

from shp_ai.deps import Deps, audit_miss, failures_audited, record_audit, refusal_hook, safe_audit
from shp_ai.kb.parsers import MAX_BYTES
from shp_ai.kb.service import NewDocument
from shp_platform import audit
from shp_platform.errors import ShpError
from shp_platform.security import Authenticator, Principal

SPECIALTY_PATTERN = r"^[a-z][a-z-]{1,40}$"


def public(doc: dict[str, Any]) -> dict[str, Any]:
    keys = (
        "title",
        "source",
        "department",
        "allowedRoles",
        "version",
        "status",
        "indexedVersion",
        "contentType",
        "sizeBytes",
        "chunkCount",
        "indexError",
        "embeddingModel",
    )
    out = {"id": doc["_id"], **{k: doc.get(k) for k in keys}}
    for k in ("createdAt", "updatedAt", "approvedAt", "indexedAt"):
        if doc.get(k):
            out[k] = doc[k].isoformat()
    return out


async def _read_limited(file: UploadFile) -> bytes:
    data = await file.read(MAX_BYTES + 1)
    if len(data) > MAX_BYTES:
        raise ShpError("file-too-large")
    return data


def router(deps: Callable[[], Deps], auth: Authenticator) -> APIRouter:
    r = APIRouter(prefix="/api/v1/ai/kb")

    def allow(action: str, *roles: str) -> Callable[..., Principal]:
        return auth.require_roles(*roles, on_deny=refusal_hook(deps, action, "KnowledgeDocument"))

    def document(kwargs: dict[str, Any]) -> str:
        return audit.path_resource("KnowledgeDocument", kwargs["doc_id"])

    def shown(p: Principal, request: Request, action: str, resource: str, doc: dict[str, Any]) -> dict[str, Any]:
        """The answer, built before success is recorded: if it cannot be, the one record of the request is an error."""
        try:
            return public(doc)
        except Exception:
            safe_audit(deps(), p, request, action=action, resource=resource, outcome="error", reason="request-failed")
            raise

    def index_in_background(doc_id: str) -> None:
        d = deps()
        threading.Thread(target=d.kb.index_document, args=(doc_id,), name=f"kb-index-{doc_id}", daemon=True).start()

    @r.get("/documents")
    def list_documents(
        request: Request,
        p: Annotated[Principal, Depends(allow("search", "doctor", "admin"))],
        status: str | None = None,
    ) -> dict[str, Any]:
        d = deps()
        scope = None if "admin" in p.roles else d.directory.departments(p)
        return {"items": [public(x) for x in d.kb.list_documents(scope, status)]}

    @r.get("/documents/{doc_id}/content")
    @failures_audited(deps, "read", document, refusals_only=True)
    def get_content(
        request: Request,
        doc_id: str,
        p: Annotated[Principal, Depends(allow("read", "doctor", "nurse", "admin"))],
    ) -> dict[str, Any]:
        d = deps()
        is_admin = "admin" in p.roles
        scope = None if is_admin else d.directory.departments(p)
        doc, blocks = d.kb.read_content(doc_id, scope, p.roles, is_admin)
        return {
            **public(doc),
            "blocks": [
                {"index": i, "section": b.section, "page": b.page, "text": b.text} for i, b in enumerate(blocks)
            ],
        }

    @r.post("/documents", status_code=201)
    async def upload(
        request: Request,
        p: Annotated[Principal, Depends(allow("create", "admin"))],
        file: Annotated[UploadFile, File()],
        title: Annotated[str, Form(min_length=3, max_length=200)],
        source: Annotated[str, Form(min_length=3, max_length=300)],
        department: Annotated[str, Form(pattern=SPECIALTY_PATTERN)],
        allowedRoles: Annotated[list[str], Form()],  # noqa: N803 - field name per the API contract
    ) -> dict[str, Any]:
        d = deps()
        data = await _read_limited(file)
        doc = d.kb.upload(
            NewDocument(title, source, department, tuple(allowedRoles)),
            data,
            file.content_type or "",
            p.subject,
            filename=file.filename or "",
        )
        # off the event loop: the outbox transaction blocks
        resource = f"KnowledgeDocument/{doc['_id']}"
        out = await run_in_threadpool(shown, p, request, "create", resource, doc)
        await run_in_threadpool(record_audit, d, p, request, action="create", resource=resource)
        return out

    @r.put("/documents/{doc_id}")
    async def replace(
        request: Request,
        doc_id: str,
        p: Annotated[Principal, Depends(allow("update", "admin"))],
        file: Annotated[UploadFile, File()],
    ) -> dict[str, Any]:
        d = deps()
        try:
            doc = d.kb.replace(
                doc_id,
                await _read_limited(file),
                file.content_type or "",
                p.subject,
                filename=file.filename or "",
            )
        except ShpError as exc:
            resource = audit.path_resource("KnowledgeDocument", doc_id)
            await run_in_threadpool(audit_miss, d, p, request, exc, action="update", resource=resource)
            raise
        resource = audit.path_resource("KnowledgeDocument", doc_id)
        out = await run_in_threadpool(shown, p, request, "update", resource, doc)
        await run_in_threadpool(record_audit, d, p, request, action="update", resource=resource)
        return out

    @r.post("/documents/{doc_id}/approve")
    @failures_audited(deps, "update", document, refusals_only=True)
    def approve(
        request: Request, doc_id: str, p: Annotated[Principal, Depends(allow("update", "doctor", "admin"))]
    ) -> dict[str, Any]:
        d = deps()
        is_admin = "admin" in p.roles
        doc = d.kb.approve(doc_id, p.subject, () if is_admin else d.directory.departments(p), is_admin)
        resource = audit.path_resource("KnowledgeDocument", doc_id)
        try:
            out = shown(p, request, "update", resource, doc)
        except Exception:
            index_in_background(doc_id)  # the approval is stored: the document still has to be indexed
            raise
        record_audit(d, p, request, action="update", resource=resource, reason="approve")
        index_in_background(doc_id)
        return out

    @r.post("/documents/{doc_id}/retire")
    @failures_audited(deps, "delete", document, refusals_only=True)
    def retire(
        request: Request, doc_id: str, p: Annotated[Principal, Depends(allow("delete", "admin"))]
    ) -> dict[str, Any]:
        d = deps()
        doc = d.kb.retire(doc_id, p.subject)
        resource = audit.path_resource("KnowledgeDocument", doc_id)
        out = shown(p, request, "delete", resource, doc)
        record_audit(d, p, request, action="delete", resource=resource, reason="retire")
        return out

    return r
