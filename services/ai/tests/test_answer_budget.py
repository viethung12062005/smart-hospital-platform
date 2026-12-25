"""One time budget for a whole assistant answer (AI-34): the reply leaves before the gateway gives up at 45 s."""

import threading
import time
from collections.abc import Sequence
from typing import Any

import httpx
import pytest

from shp_ai.assistant.service import AskResult, FinalEvent, ask, ask_stream
from shp_ai.eval import rag
from shp_ai.kb.embedding import EmbeddingError, HashingEmbedder, OllamaEmbedder
from shp_ai.kb.index import Hit, MemoryIndex, Scope
from shp_ai.llm_config import DEFAULT, build_router
from shp_ai.settings import Settings
from shp_platform.llm import ChatMessage, FakeProvider, LlmError, Router
from shp_platform.llm.provider import Completion

SCOPE = Scope("doctor", ("cardiology",))


class Timing(FakeProvider):
    """Spends the whole timeout it is given on the fake clock, then times out."""

    def __init__(self, name: str, now: list[float], given: list[float]) -> None:
        super().__init__(name, external=name != "ollama")
        self.now, self.given = now, given

    def complete(self, model: str, messages: Sequence[ChatMessage], *args: Any, **kwargs: Any) -> Completion:
        self.given.append(args[1])
        self.now[0] += args[1]
        raise LlmError("timeout", self.name)

    def stream(self, model: str, messages: Sequence[ChatMessage], *args: Any, **kwargs: Any) -> Any:
        yield self.complete(model, messages, *args)


class SlowIndex(MemoryIndex):
    def __init__(self, now: list[float]) -> None:
        super().__init__()
        self.now = now

    def keyword(self, query: str, scope: Scope, k: int) -> list[Hit]:
        self.now[0] += 2.0
        return super().keyword(query, scope, k)


class StalledEmbedder(HashingEmbedder):
    def __init__(self, now: list[float]) -> None:
        super().__init__()
        self.now = now

    def embed_query(self, text: str) -> list[float]:
        self.now[0] += 20.0
        raise EmbeddingError("deadline exceeded")


def _router(now: list[float], given: list[float]) -> Router:
    return build_router(DEFAULT, [Timing(n, now, given) for n in ("deepseek", "gemini", "ollama")], None)


@pytest.mark.parametrize("streaming", [False, True])
def test_stalled_embedding_and_failing_providers_stay_inside_the_budget(streaming: bool) -> None:
    now, given = [0.0], list[float]()
    index = SlowIndex(now)
    rag.build_index(index, HashingEmbedder())
    question = rag.questions()[0].question
    budget = Settings().answer_time_budget_seconds
    args = (_router(now, given), index, StalledEmbedder(now), question, SCOPE)
    if streaming:
        final = list(ask_stream(*args, clock=lambda: now[0], time_budget=budget))[-1]
        assert isinstance(final, FinalEvent)
        result: AskResult = final.result
    else:
        result = ask(*args, time_budget=budget, clock=lambda: now[0])
    assert given == [12.0, 6.0]  # 18 s left after retrieval; nothing left for the third model
    assert now[0] == budget == 40.0
    assert result.mode == "retrieval-only" and result.retrieval_mode == "keyword-only"
    assert result.citations and not result.answered


def test_without_a_budget_every_model_gets_the_task_timeout() -> None:
    now, given = [0.0], list[float]()
    index = SlowIndex(now)
    rag.build_index(index, HashingEmbedder())
    ask(_router(now, given), index, StalledEmbedder(now), rag.questions()[0].question, SCOPE)
    assert given == [12.0, 12.0, 12.0]


def test_slow_connect_plus_stalled_read_stops_at_the_query_deadline() -> None:
    release = threading.Event()

    def handler(request: httpx.Request) -> httpx.Response:
        release.wait(5)  # stands for a connect and a read that each stay within the HTTP client's per-phase timeout
        return httpx.Response(200, json={"embeddings": [[0.5, 0.25]]})

    http = httpx.Client(transport=httpx.MockTransport(handler))
    embedder = OllamaEmbedder("http://ollama", dimensions=2, http=http, query_timeout=0.2)
    started = time.monotonic()
    try:
        with pytest.raises(EmbeddingError, match="deadline"):
            embedder.embed_query("a")
        assert time.monotonic() - started < 2.0
    finally:
        release.set()
