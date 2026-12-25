"""OllamaEmbedder request shape (AI-34: thread limit of the embedding calls)."""

import json
import socket
import sys
import threading
import time
from typing import Any

import httpx
import pytest
from pydantic import ValidationError

from shp_ai.assistant.retrieval import retrieve
from shp_ai.eval import rag
from shp_ai.kb.embedding import MAX_IN_FLIGHT_QUERIES, EmbeddingError, HashingEmbedder, OllamaEmbedder
from shp_ai.kb.index import MemoryIndex, Scope
from shp_ai.settings import Settings
from shp_platform.deadline import NotStartedError


def _sent(**kwargs: Any) -> list[dict[str, Any]]:
    sent: list[dict[str, Any]] = []

    def handler(request: httpx.Request) -> httpx.Response:
        assert request.url.path == "/api/embed"
        body = json.loads(request.content)
        sent.append(body)
        return httpx.Response(200, json={"embeddings": [[0.5, 0.25] for _ in body["input"]]})

    http = httpx.Client(transport=httpx.MockTransport(handler))
    vectors = OllamaEmbedder("http://ollama", dimensions=2, http=http, **kwargs).embed(["a", "b", "c", "d", "e"])
    assert vectors == [[0.5, 0.25]] * 5
    return sent


def test_thread_count_is_sent_with_every_batch() -> None:
    sent = _sent(num_thread=2)
    assert [b["options"] for b in sent] == [{"num_thread": 2}] * 3
    assert [b["input"] for b in sent] == [["a", "b"], ["c", "d"], ["e"]]
    assert all(b["model"] == "bge-m3" for b in sent)


def test_zero_leaves_the_thread_count_to_ollama() -> None:
    assert all("options" not in b for b in _sent(num_thread=0))


def test_service_default_is_two_threads(monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.delenv("EMBEDDING_NUM_THREAD", raising=False)
    monkeypatch.delenv("EMBEDDING_TIMEOUT_SECONDS", raising=False)
    monkeypatch.delenv("EMBEDDING_QUERY_TIMEOUT_SECONDS", raising=False)
    assert Settings().embedding_num_thread == 2
    assert Settings().embedding_timeout_seconds == 90.0
    assert Settings().embedding_query_timeout_seconds == 20.0


def test_environment_overrides_the_settings(monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.setenv("EMBEDDING_NUM_THREAD", "4")
    monkeypatch.setenv("EMBEDDING_TIMEOUT_SECONDS", "150")
    monkeypatch.setenv("EMBEDDING_QUERY_TIMEOUT_SECONDS", "12")
    assert Settings().embedding_num_thread == 4
    assert Settings().embedding_timeout_seconds == 150.0
    assert Settings().embedding_query_timeout_seconds == 12.0


@pytest.mark.parametrize(
    ("name", "value"),
    [("EMBEDDING_NUM_THREAD", "-1"), ("EMBEDDING_TIMEOUT_SECONDS", "0"), ("EMBEDDING_QUERY_TIMEOUT_SECONDS", "0")],
)
def test_invalid_values_are_refused(monkeypatch: pytest.MonkeyPatch, name: str, value: str) -> None:
    monkeypatch.setenv(name, value)
    with pytest.raises(ValidationError):
        Settings()


def test_eval_embeds_like_the_service(monkeypatch: pytest.MonkeyPatch, tmp_path: Any) -> None:
    built: list[dict[str, Any]] = []

    class StopError(Exception):
        pass

    def spy(*args: Any, **kwargs: Any) -> None:
        built.append(kwargs)
        raise StopError

    monkeypatch.setenv("EMBEDDING_NUM_THREAD", "3")
    monkeypatch.delenv("EMBEDDING_TIMEOUT_SECONDS", raising=False)
    monkeypatch.delenv("EMBEDDING_QUERY_TIMEOUT_SECONDS", raising=False)
    monkeypatch.setattr("shp_ai.kb.embedding.OllamaEmbedder", spy)
    monkeypatch.setattr(sys, "argv", ["rag", "--ollama", "http://ollama", "--out", str(tmp_path)])
    with pytest.raises(StopError):
        rag.main()
    assert built == [{"num_thread": 3, "timeout": 90.0, "query_timeout": 20.0}]


@pytest.mark.parametrize("kwargs", [{"num_thread": -1}, {"timeout": 0.0}, {"query_timeout": 0.0}])
def test_embedder_refuses_invalid_arguments(kwargs: dict[str, Any]) -> None:
    with pytest.raises(ValueError):
        OllamaEmbedder("http://ollama", **kwargs)


def test_each_path_has_its_own_timeout_and_the_default_sends_no_thread_option() -> None:
    seen: list[tuple[float, bool]] = []

    def handler(request: httpx.Request) -> httpx.Response:
        seen.append((request.extensions["timeout"]["read"], "options" in json.loads(request.content)))
        return httpx.Response(200, json={"embeddings": [[0.5, 0.25]]})

    http = httpx.Client(transport=httpx.MockTransport(handler))
    embedder = OllamaEmbedder("http://ollama", dimensions=2, http=http, timeout=70.0, query_timeout=7.0)
    embedder.embed(["a"])
    assert embedder.embed_query("a") == [0.5, 0.25]
    assert seen == [(70.0, False), (7.0, False)]


def test_stalled_embedder_falls_back_to_bm25_within_the_query_timeout() -> None:
    index = MemoryIndex()
    rag.build_index(index, HashingEmbedder())
    question = rag.questions()[0]
    with socket.create_server(("127.0.0.1", 0)) as server:  # accepts the connection and never answers
        url = f"http://127.0.0.1:{server.getsockname()[1]}"
        embedder = OllamaEmbedder(url, timeout=60.0, query_timeout=0.3)
        started = time.monotonic()
        found = retrieve(index, embedder, question.question, Scope("doctor", ("cardiology",)))
        elapsed = time.monotonic() - started
    assert 0.25 <= elapsed < 5.0
    assert found.mode == "keyword-only"


def test_slow_connect_plus_stalled_read_stops_at_the_query_deadline() -> None:
    limit = 0.5
    connect_delay = 0.4
    release = threading.Event()
    finished = threading.Event()

    def handler(request: httpx.Request) -> httpx.Response:
        assert request.extensions["timeout"]["connect"] == limit
        assert request.extensions["timeout"]["read"] == limit
        release.wait(connect_delay)
        release.wait(30.0)
        finished.set()
        return httpx.Response(200, json={"embeddings": [[0.5, 0.25]]})

    http = httpx.Client(transport=httpx.MockTransport(handler))
    embedder = OllamaEmbedder("http://ollama", dimensions=2, http=http, query_timeout=limit)
    started = time.monotonic()
    try:
        with pytest.raises(EmbeddingError, match="deadline"):
            embedder.embed_query("a")
        elapsed = time.monotonic() - started
        assert not finished.is_set()
        assert 0.45 <= elapsed < 5.0
    finally:
        release.set()


def test_in_flight_limit_rejects_excess_queries_until_stalled_calls_end() -> None:
    release = threading.Event()
    all_started = threading.Event()
    lock = threading.Lock()
    workers: list[threading.Thread] = []
    calls = 0

    def handler(request: httpx.Request) -> httpx.Response:
        nonlocal calls
        body = json.loads(request.content)
        if body["input"] == ["stall"]:
            with lock:
                calls += 1
                workers.append(threading.current_thread())
                if calls == MAX_IN_FLIGHT_QUERIES:
                    all_started.set()
            release.wait(30.0)
        else:
            with lock:
                calls += 1
        return httpx.Response(200, json={"embeddings": [[0.5, 0.25] for _ in body["input"]]})

    http = httpx.Client(transport=httpx.MockTransport(handler))
    embedder = OllamaEmbedder("http://ollama", dimensions=2, http=http, query_timeout=0.2)
    errors: list[BaseException] = []

    def run_stalled() -> None:
        try:
            embedder.embed_query("stall")
        except BaseException as exc:  # noqa: BLE001 - asserted below
            with lock:
                errors.append(exc)

    callers = [threading.Thread(target=run_stalled) for _ in range(MAX_IN_FLIGHT_QUERIES)]
    try:
        for caller in callers:
            caller.start()
        for caller in callers:
            caller.join(timeout=5.0)
            assert not caller.is_alive()
        assert all_started.wait(5.0)
        assert len(errors) == MAX_IN_FLIGHT_QUERIES
        assert all(isinstance(exc, EmbeddingError) and "deadline" in str(exc) for exc in errors)

        with pytest.raises(EmbeddingError, match="too many embeddings in flight"):
            embedder.embed_query("overflow")
        assert calls == MAX_IN_FLIGHT_QUERIES
        assert embedder.embed(["ingest"]) == [[0.5, 0.25]]
        assert calls == MAX_IN_FLIGHT_QUERIES + 1

        release.set()
        for worker in workers:
            worker.join(timeout=5.0)
            assert not worker.is_alive()

        assert embedder.embed_query("after") == [0.5, 0.25]
        assert calls == MAX_IN_FLIGHT_QUERIES + 2
    finally:
        release.set()
        for worker in workers:
            worker.join(timeout=5.0)


def test_failed_thread_start_releases_slot_and_raises_embedding_error(monkeypatch: pytest.MonkeyPatch) -> None:
    calls = 0

    def handler(request: httpx.Request) -> httpx.Response:
        nonlocal calls
        calls += 1
        return httpx.Response(200, json={"embeddings": [[0.5, 0.25]]})

    def fail_start(self: threading.Thread) -> None:
        raise RuntimeError("can't start new thread")

    http = httpx.Client(transport=httpx.MockTransport(handler))
    embedder = OllamaEmbedder("http://ollama", dimensions=2, http=http, query_timeout=1.0)

    monkeypatch.setattr(threading.Thread, "start", fail_start)
    for _ in range(MAX_IN_FLIGHT_QUERIES + 1):
        with pytest.raises(EmbeddingError, match="could not start"):
            embedder.embed_query("q")
    assert calls == 0

    monkeypatch.undo()
    assert embedder.embed_query("after") == [0.5, 0.25]
    assert calls == 1


def test_not_started_error_from_http_handler_releases_slot_once() -> None:
    def handler(request: httpx.Request) -> httpx.Response:
        raise NotStartedError("handler failure")

    http = httpx.Client(transport=httpx.MockTransport(handler))
    embedder = OllamaEmbedder("http://ollama", dimensions=2, http=http, query_timeout=1.0)

    with pytest.raises(EmbeddingError, match="NotStartedError"):
        embedder.embed_query("q")

    assert embedder._query_slots.acquire(blocking=False)
    try:
        with pytest.raises(EmbeddingError, match="NotStartedError"):
            embedder.embed_query("q")
        extra = 0
        try:
            while embedder._query_slots.acquire(blocking=False):
                extra += 1
            assert extra == MAX_IN_FLIGHT_QUERIES - 1
        finally:
            for _ in range(extra):
                embedder._query_slots.release()
    finally:
        embedder._query_slots.release()

    free = 0
    try:
        while embedder._query_slots.acquire(blocking=False):
            free += 1
        assert free == MAX_IN_FLIGHT_QUERIES
    finally:
        for _ in range(free):
            embedder._query_slots.release()


@pytest.fixture(scope="module")
def _kb_index() -> tuple[MemoryIndex, str]:
    index = MemoryIndex()
    rag.build_index(index, HashingEmbedder(dimensions=2))
    return index, rag.questions()[0].question


@pytest.mark.parametrize(
    ("body", "expected"),
    [
        (b"not json", "malformed ollama response"),
        (b"[]", "malformed ollama response"),
        (b"null", "malformed ollama response"),
        (b"{}", "malformed ollama response"),
        (b'{"embeddings": []}', "malformed ollama response"),
        (b'{"embeddings": [[0.5, 0.25], [0.5, 0.25]]}', "malformed ollama response"),
        (b'{"embeddings": ["ab"]}', "malformed ollama response"),
        (b'{"embeddings": [["0.5", 0.25]]}', "malformed ollama response"),
        (b'{"embeddings": [[true, 0.25]]}', "malformed ollama response"),
        (b'{"embeddings": [[NaN, 0.25]]}', "malformed ollama response"),
        (b'{"embeddings": [[Infinity, 0.25]]}', "malformed ollama response"),
        (b'{"embeddings": [[0.5]]}', "wrong embedding dimensions"),
    ],
)
def test_malformed_ollama_response_falls_back_to_bm25(
    _kb_index: tuple[MemoryIndex, str],
    body: bytes,
    expected: str,
) -> None:
    def handler(request: httpx.Request) -> httpx.Response:
        return httpx.Response(200, content=body, headers={"content-type": "application/json"})

    http = httpx.Client(transport=httpx.MockTransport(handler))
    embedder = OllamaEmbedder("http://ollama", dimensions=2, http=http, query_timeout=1.0)

    with pytest.raises(EmbeddingError) as exc_info:
        embedder.embed_query("q")
    assert str(exc_info.value) == expected

    index, question = _kb_index
    found = retrieve(index, embedder, question, Scope("doctor", ("cardiology",)))
    assert found.mode == "keyword-only"
