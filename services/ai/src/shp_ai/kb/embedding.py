"""Embedding (AI-04; ADR-0013): bge-m3 1024 dimensions running locally via Ollama, text never leaves the cluster.

`HashingEmbedder` is a deterministic fake (hashes terms into 1024 dimensions) for tests and dev without Ollama; enough
for keyword retrieval to work, never used in real environments.
"""

import hashlib
import math
import re
import threading
from collections.abc import Sequence
from typing import Protocol

import httpx

from shp_platform.deadline import NotStartedError, call_within


class EmbeddingError(RuntimeError):
    pass


class Embedder(Protocol):
    model: str
    dimensions: int

    def embed(self, texts: Sequence[str]) -> list[list[float]]: ...

    def embed_query(self, text: str) -> list[float]: ...


BATCH_SIZE = 2  # a waiting question sits behind at most one request of this size
MAX_IN_FLIGHT_QUERIES = 8  # caps concurrent question embeddings, abandoned ones included


class OllamaEmbedder:
    def __init__(
        self,
        base_url: str,
        model: str = "bge-m3",
        dimensions: int = 1024,
        http: httpx.Client | None = None,
        *,
        num_thread: int = 0,
        timeout: float = 90.0,
        query_timeout: float = 20.0,
    ) -> None:
        """`num_thread` > 0 caps llama.cpp's inference threads for queries and ingest; 0 sends no option, so Ollama
        picks. Ollama reloads the model when the value changes, so every bge-m3 caller must send the same one. In an
        x86 pre-test fewer threads cost less on a busy node and idle ingest was slower; to be confirmed on the OCI
        node. `timeout` is the HTTP timeout of one ingest batch (per connect and per read); `query_timeout` is the
        wall-clock limit for the embedding of a question, connect included. At most `MAX_IN_FLIGHT_QUERIES` question
        embeddings may be in flight at once, abandoned ones included."""
        if num_thread < 0:
            raise ValueError("num_thread must be 0 or more")
        if timeout <= 0 or query_timeout <= 0:
            raise ValueError("timeouts must be greater than 0")
        self.model = model
        self._options = {"options": {"num_thread": num_thread}} if num_thread > 0 else {}
        self.dimensions = dimensions
        self._url = base_url.rstrip("/") + "/api/embed"
        self._http = http or httpx.Client()
        self._timeout = timeout
        self._query_timeout = query_timeout
        self._query_slots = threading.BoundedSemaphore(MAX_IN_FLIGHT_QUERIES)

    def embed(self, texts: Sequence[str]) -> list[list[float]]:
        out: list[list[float]] = []
        for i in range(0, len(texts), BATCH_SIZE):
            out.extend(self._request(list(texts[i : i + BATCH_SIZE]), self._timeout))
        return out

    def embed_query(self, text: str) -> list[float]:
        if not self._query_slots.acquire(blocking=False):
            raise EmbeddingError("too many embeddings in flight")
        started = False

        def run() -> list[float]:
            nonlocal started
            try:
                started = True
                return self._request([text], self._query_timeout)[0]
            finally:
                self._query_slots.release()

        try:
            return call_within(run, self._query_timeout)
        except NotStartedError as exc:
            if not started:
                self._query_slots.release()
                raise EmbeddingError("could not start embedding thread") from exc
            raise EmbeddingError(type(exc).__name__) from exc
        except TimeoutError as exc:
            raise EmbeddingError("deadline exceeded") from exc

    def _request(self, batch: list[str], timeout: float) -> list[list[float]]:
        try:
            body = {"model": self.model, "input": batch, **self._options}
            res = self._http.post(self._url, json=body, timeout=timeout)
        except httpx.HTTPError as exc:
            raise EmbeddingError(type(exc).__name__) from exc
        if res.status_code != 200:
            raise EmbeddingError(f"ollama {res.status_code}")
        try:
            payload = res.json()
        except ValueError as exc:
            raise EmbeddingError("malformed ollama response") from exc
        if not isinstance(payload, dict):
            raise EmbeddingError("malformed ollama response")
        vectors = payload.get("embeddings")
        if not isinstance(vectors, list) or len(vectors) != len(batch):
            raise EmbeddingError("malformed ollama response")
        out: list[list[float]] = []
        for v in vectors:
            if not isinstance(v, list):
                raise EmbeddingError("malformed ollama response")
            if len(v) != self.dimensions:
                raise EmbeddingError("wrong embedding dimensions")
            row: list[float] = []
            for x in v:
                if isinstance(x, bool) or not isinstance(x, (int, float)):
                    raise EmbeddingError("malformed ollama response")
                try:
                    val = float(x)
                except OverflowError as exc:
                    raise EmbeddingError("malformed ollama response") from exc
                if not math.isfinite(val):
                    raise EmbeddingError("malformed ollama response")
                row.append(val)
            out.append(row)
        return out


_WORD = re.compile(r"\w+", re.UNICODE)


class HashingEmbedder:
    def __init__(self, dimensions: int = 1024) -> None:
        self.model = "hashing-test"
        self.dimensions = dimensions

    def embed(self, texts: Sequence[str]) -> list[list[float]]:
        out = []
        for t in texts:
            v = [0.0] * self.dimensions
            for w in _WORD.findall(t.lower()):
                h = int.from_bytes(hashlib.blake2b(w.encode(), digest_size=8).digest(), "big")
                v[h % self.dimensions] += 1.0 if (h >> 63) == 0 else -1.0
            norm = math.sqrt(sum(x * x for x in v)) or 1.0
            out.append([x / norm for x in v])
        return out

    def embed_query(self, text: str) -> list[float]:
        return self.embed([text])[0]
