"""Knowledge document lifecycle (AI-05; 06 §1.1, 12 §6): draft → approved → indexed → retired.

- Admins upload (PDF, DOCX, Markdown ≤ 30 MB, check the file signature rather than trusting Content-Type) → `draft`.
- A doctor of the department (or an admin) approves → `approved` → index (parse, chunk, embed, upsert) → `indexed`.
  Indexing is retried 3 times; still failing keeps `approved` with `indexError` and an alert metric.
- Replacing the file → `version+1`, needs re-approval; old-version chunks keep serving until the new version is indexed.
- Remove → delete from the index, keep the record (`retired`).
"""

import hashlib
import re
import unicodedata
import uuid
from collections.abc import Callable, Iterable
from dataclasses import dataclass
from datetime import UTC, datetime
from typing import Any

from prometheus_client import Counter
from pymongo import ASCENDING, ReturnDocument
from pymongo.database import Database

from shp_ai.assistant.guardrails import is_standing_order, looks_like_instruction
from shp_ai.blobstore import BlobStore
from shp_ai.kb import parsers
from shp_ai.kb.chunker import chunk
from shp_ai.kb.embedding import Embedder
from shp_ai.kb.index import HOSPITAL_WIDE, IndexedChunk, SearchIndex
from shp_platform.errors import ShpError

INDEX_ATTEMPTS = 3
ROLES = frozenset({"doctor", "nurse"})
KB_SUSPICIOUS = Counter(
    "shp_ai_kb_suspicious_chunks_total",
    "Document chunks rejected for looking like AI-directed instructions",
)
KB_INDEXED = Counter("shp_ai_kb_index_total", "Knowledge document indexing outcome", ["outcome"])
Doc = dict[str, Any]

_STOPWORDS = frozenset(
    {
        "la",
        "cua",
        "va",
        "co",
        "cho",
        "voi",
        "nhu",
        "the",
        "nao",
        "khi",
        "duoc",
        "khong",
        "trong",
        "tai",
        "theo",
        "benh",
        "nhan",
        "phac",
        "do",
        "huong",
        "dan",
        "quy",
        "trinh",
        "chan",
        "doan",
        "dieu",
        "tri",
        "xu",
        "cham",
        "soc",
        "bao",
        "nhieu",
        "can",
        "phai",
        "lam",
        "gia",
        "for",
        "and",
        "with",
        "how",
        "what",
    }
)
_WORD_RE = re.compile(r"[a-z0-9]+")


def _meaningful_tokens(text: str) -> set[str]:
    plain = "".join(c for c in unicodedata.normalize("NFD", text.lower()) if unicodedata.category(c) != "Mn")
    plain = plain.replace("đ", "d")
    return {w for w in _WORD_RE.findall(plain) if len(w) >= 2 and w not in _STOPWORDS}


def sniff(data: bytes, declared: str, filename: str = "") -> str:
    """Determine the file type from its content (magic bytes), with UTF-8 Markdown fallback for .md/.markdown."""
    if data.startswith(b"%PDF-"):
        return parsers.PDF
    if data.startswith(b"PK\x03\x04") and b"word/" in data[:4096] + data[-65536:]:
        return parsers.DOCX
    norm_declared = (declared or "").split(";", 1)[0].strip().lower()
    norm_filename = (filename or "").strip().lower()
    is_md_declared = norm_declared in (parsers.MARKDOWN, "text/plain") or norm_declared.endswith("markdown")
    is_md_filename = norm_filename.endswith((".md", ".markdown")) and norm_declared in (
        "",
        "application/octet-stream",
        "binary/octet-stream",
    )
    if is_md_declared or is_md_filename:
        if b"\x00" in data:
            raise ShpError("invalid-file-type")
        try:
            data.decode("utf-8")
        except UnicodeDecodeError as exc:
            raise ShpError("invalid-file-type") from exc
        return parsers.MARKDOWN
    raise ShpError("invalid-file-type")


@dataclass(frozen=True)
class NewDocument:
    title: str
    source: str
    department: str
    allowed_roles: tuple[str, ...]


def ensure_indexes(db: Database[Doc]) -> None:
    db.kb_documents.create_index([("status", ASCENDING), ("department", ASCENDING)])


class KnowledgeBase:
    def __init__(
        self,
        db: Database[Doc],
        blobs: BlobStore,
        index: SearchIndex,
        embedder: Embedder,
        container: str = "kb",
        clock: Callable[[], datetime] = lambda: datetime.now(UTC),
    ) -> None:
        self.db = db
        self.blobs = blobs
        self.index = index
        self.embedder = embedder
        self.container = container
        self.clock = clock

    # ---------------- ghi ----------------
    def upload(
        self,
        meta: NewDocument,
        data: bytes,
        declared_type: str,
        actor: str,
        filename: str = "",
    ) -> Doc:
        if len(data) > parsers.MAX_BYTES:
            raise ShpError("file-too-large")
        if not data:
            raise ShpError("validation-failed", "Tệp rỗng.")
        if not meta.allowed_roles or not set(meta.allowed_roles) <= ROLES:
            raise ShpError("validation-failed", "allowedRoles chỉ gồm doctor, nurse.")
        ctype = sniff(data, declared_type, filename=filename)
        doc_id = str(uuid.uuid4())
        now = self.clock()
        doc: Doc = {
            "_id": doc_id,
            "title": meta.title,
            "source": meta.source,
            "department": meta.department,
            "allowedRoles": list(meta.allowed_roles),
            "version": 1,
            "status": "draft",
            "indexedVersion": None,
            "createdBy": actor,
            "createdAt": now,
            "updatedAt": now,
            **self._store(doc_id, 1, data, ctype),
        }
        self.db.kb_documents.insert_one(doc)
        return doc

    def replace(
        self,
        doc_id: str,
        data: bytes,
        declared_type: str,
        actor: str,
        filename: str = "",
    ) -> Doc:
        if len(data) > parsers.MAX_BYTES:
            raise ShpError("file-too-large")
        if not data:
            raise ShpError("validation-failed", "Tệp rỗng.")
        ctype = sniff(data, declared_type, filename=filename)
        cur = self.get(doc_id)
        if cur["status"] == "retired":
            raise ShpError("invalid-state-transition")
        version = int(cur["version"]) + 1
        updated = self.db.kb_documents.find_one_and_update(
            {"_id": doc_id, "version": cur["version"]},
            {
                "$set": {
                    "version": version,
                    "status": "draft",
                    "updatedAt": self.clock(),
                    "updatedBy": actor,
                    **self._store(doc_id, version, data, ctype),
                },
                "$unset": {"approvedBy": "", "approvedAt": "", "indexError": ""},
            },
            return_document=ReturnDocument.AFTER,
        )
        if updated is None:
            raise ShpError("version-conflict")
        return updated

    def approve(self, doc_id: str, actor: str, actor_departments: tuple[str, ...], is_admin: bool) -> Doc:
        cur = self.get(doc_id)
        if not is_admin and (cur["department"] == HOSPITAL_WIDE or cur["department"] not in actor_departments):
            # a doctor may approve only their own department's documents; hospital-wide is admin-approved
            raise ShpError("forbidden")
        is_draft = cur["status"] == "draft"
        is_retry = cur["status"] == "approved" and bool(cur.get("indexError"))
        if not (is_draft or is_retry):
            raise ShpError("invalid-state-transition")
        now = self.clock()
        next_version = int(cur["version"]) + 1 if is_retry else int(cur["version"])
        match: Doc = {"_id": doc_id, "status": cur["status"], "version": cur["version"]}
        if is_retry:
            match["indexError"] = cur["indexError"]
        updated = self.db.kb_documents.find_one_and_update(
            match,
            {
                "$set": {
                    "status": "approved",
                    "version": next_version,
                    "approvedBy": actor,
                    "approvedAt": now,
                    "updatedAt": now,
                },
                "$unset": {"indexError": ""},
            },
            return_document=ReturnDocument.AFTER,
        )
        if updated is None:
            raise ShpError("invalid-state-transition")
        return updated

    def index_document(self, doc_id: str) -> Doc:
        """Runs after approve (background thread). New chunks enter the index before old-version chunks are deleted:
        no coverage gap."""
        doc = self.get(doc_id)
        if doc["status"] != "approved":
            return doc
        last: Exception | None = None
        for _ in range(INDEX_ATTEMPTS):
            try:
                chunks = self._build_chunks(doc)
                self.index.upsert(chunks)
                self.index.delete_document(doc_id, except_version=int(doc["version"]))
                KB_INDEXED.labels(outcome="success").inc()
                out = self.db.kb_documents.find_one_and_update(
                    {"_id": doc_id, "version": doc["version"], "status": "approved"},
                    {
                        "$set": {
                            "status": "indexed",
                            "indexedVersion": doc["version"],
                            "chunkCount": len(chunks),
                            "indexedAt": self.clock(),
                            "embeddingModel": self.embedder.model,
                        },
                        "$unset": {"indexError": ""},
                    },
                    return_document=ReturnDocument.AFTER,
                )
                return out or self.get(doc_id)
            except parsers.ParseError as exc:
                last = exc
                break  # broken document: retrying is pointless
            except Exception as exc:  # noqa: BLE001 - transient index/embedding error
                last = exc
        KB_INDEXED.labels(outcome="failed").inc()
        reason = str(last) if isinstance(last, parsers.ParseError) else type(last).__name__
        self.db.kb_documents.update_one({"_id": doc_id}, {"$set": {"indexError": reason[:200]}})
        return self.get(doc_id)

    def retire(self, doc_id: str, actor: str) -> Doc:
        cur = self.get(doc_id)
        if cur["status"] == "retired":
            return cur
        self.index.delete_document(doc_id)
        out = self.db.kb_documents.find_one_and_update(
            {"_id": doc_id},
            {"$set": {"status": "retired", "retiredBy": actor, "retiredAt": self.clock(), "indexedVersion": None}},
            return_document=ReturnDocument.AFTER,
        )
        assert out is not None
        return out

    # ---------------- read ----------------
    def get(self, doc_id: str) -> Doc:
        doc = self.db.kb_documents.find_one({"_id": doc_id})
        if doc is None:
            raise ShpError("not-found")
        return doc

    def list_documents(self, departments: tuple[str, ...] | None, status: str | None = None) -> list[Doc]:
        q: Doc = {}
        if departments is not None:
            q["department"] = {"$in": [*departments, HOSPITAL_WIDE]}
        if status:
            q["status"] = status
        return list(self.db.kb_documents.find(q).sort("updatedAt", -1).limit(200))

    def read_content(
        self,
        doc_id: str,
        actor_departments: tuple[str, ...] | None,
        actor_roles: Iterable[str],
        is_admin: bool,
    ) -> tuple[Doc, list[parsers.Block]]:
        doc = self.get(doc_id)
        if not is_admin:
            if doc["department"] != HOSPITAL_WIDE and doc["department"] not in (actor_departments or ()):
                raise ShpError("forbidden")
            if not (set(actor_roles) & set(doc.get("allowedRoles") or ())):
                raise ShpError("forbidden")
            if doc.get("status") == "retired":
                return doc, []
        data = self.blobs.get(self.container, doc["blobPath"])
        if hashlib.sha256(data).hexdigest() != doc["sha256"]:
            raise parsers.ParseError("file in the store does not match the hash")
        return doc, parsers.parse(data, doc["contentType"])

    def find_retired_matches(self, question: str, departments: tuple[str, ...], role: str) -> list[Doc]:
        """Return retired documents in the caller's scope whose title matches meaningful keywords in `question`."""
        q_tokens = _meaningful_tokens(question)
        if not q_tokens:
            return []
        candidates = self.db.kb_documents.find(
            {
                "status": "retired",
                "department": {"$in": [*departments, HOSPITAL_WIDE]},
                "allowedRoles": role,
            }
        ).sort("retiredAt", -1)
        matched: list[tuple[int, Doc]] = []
        for doc in candidates:
            t_tokens = _meaningful_tokens(str(doc.get("title") or ""))
            overlap = q_tokens & t_tokens
            if len(overlap) >= 2 or any(len(tok) >= 6 for tok in overlap):
                matched.append((len(overlap), doc))
        matched.sort(key=lambda pair: pair[0], reverse=True)
        return [doc for _, doc in matched[:3]]

    # ---------------- internal ----------------
    def _store(self, doc_id: str, version: int, data: bytes, ctype: str) -> Doc:
        sha = hashlib.sha256(data).hexdigest()
        path = f"{doc_id}/v{version}/{sha}"
        self.blobs.put(self.container, path, data, ctype)
        return {"blobPath": path, "contentType": ctype, "sha256": sha, "sizeBytes": len(data)}

    def _build_chunks(self, doc: Doc) -> list[IndexedChunk]:
        data = self.blobs.get(self.container, doc["blobPath"])
        if hashlib.sha256(data).hexdigest() != doc["sha256"]:
            raise parsers.ParseError("file in the store does not match the hash")
        pieces = chunk(parsers.parse(data, doc["contentType"]))
        # chunks containing AI-directed instructions never enter the index (prompt injection via documents, AI-17)
        flagged = [p for p in pieces if looks_like_instruction(p.text) or is_standing_order(p.text)]
        if flagged:
            KB_SUSPICIOUS.inc(len(flagged))
            self.db.kb_documents.update_one({"_id": doc["_id"]}, {"$set": {"suspiciousChunks": len(flagged)}})
            pieces = [p for p in pieces if p not in flagged]
        vectors = self.embedder.embed([f"{doc['title']}\n{p.section}\n{p.text}" for p in pieces])
        now = self.clock().isoformat()
        return [
            IndexedChunk(
                id=f"{doc['_id']}:{doc['version']}:{p.ordinal}",
                document_id=doc["_id"],
                document_version=int(doc["version"]),
                title=doc["title"],
                section=p.section,
                page=p.page,
                department=doc["department"],
                allowed_roles=tuple(doc["allowedRoles"]),
                content=p.text,
                vector=tuple(v),
                updated_at=now,
            )
            for p, v in zip(pieces, vectors, strict=True)
        ]
