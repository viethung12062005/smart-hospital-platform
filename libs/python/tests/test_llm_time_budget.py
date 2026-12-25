"""Time budget of a caller (`time_left`) and the wall-clock limit behind it."""

import math
import threading
import time
from collections.abc import Iterator, Sequence
from typing import Any

import pytest

from shp_platform.deadline import call_within
from shp_platform.llm import ChainStep, ChatMessage, FakeProvider, LlmError, Router, TaskConfig, router
from shp_platform.llm.provider import Completion
from shp_platform.llm.router import CircuitBreaker

ASK = [ChatMessage("user", "hello")]
TASKS = {"t": TaskConfig([ChainStep("a", "m"), ChainStep("b", "m")], "retrieval-only")}


class Timing(FakeProvider):
    """Records the timeout it is given, spends it on the fake clock and times out."""

    def __init__(self, name: str, now: list[float]) -> None:
        super().__init__(name)
        self.now, self.timeouts = now, list[float]()

    def complete(self, model: str, messages: Sequence[ChatMessage], *args: Any, **kwargs: Any) -> Completion:
        self.timeouts.append(args[1])
        self.now[0] += args[1]
        raise LlmError("timeout", self.name)

    def stream(
        self, model: str, messages: Sequence[ChatMessage], *args: Any, **kwargs: Any
    ) -> Iterator[str | Completion]:
        yield self.complete(model, messages, *args)


class Stalled(FakeProvider):
    """Never answers until released, whatever its timeout says."""

    def __init__(self, name: str) -> None:
        super().__init__(name)
        self.release, self.closed = threading.Event(), threading.Event()

    def complete(self, model: str, messages: Sequence[ChatMessage], *args: Any, **kwargs: Any) -> Completion:
        self.release.wait(5)
        raise LlmError("server", self.name)

    def stream(self, *args: Any, **kwargs: Any) -> Iterator[str | Completion]:
        try:
            self.release.wait(5)
            yield "late"
        finally:
            self.closed.set()


@pytest.mark.parametrize("streaming", [False, True])
def test_each_attempt_gets_what_is_left_and_a_step_without_time_is_skipped(streaming: bool) -> None:
    now = [0.0]
    a, b = Timing("a", now), Timing("b", now)
    breaker = CircuitBreaker(failure_threshold=1, clock=lambda: now[0])
    r = Router([a, b], TASKS, breaker=breaker)

    def left() -> float:
        return 13.0 - now[0]

    if streaming:
        stream = r.stream("t", ASK, time_left=left)
        list(stream)
        result = stream.result
    else:
        result = r.complete("t", ASK, time_left=left)
    assert (a.timeouts, b.timeouts) == ([12.0], [])  # 1 s left: not enough for b
    assert not result.answered and result.errors == ["a:timeout", "b:no-time"]
    assert not breaker.allow("a/m")  # a had its full time: that counts


def test_a_timeout_cut_short_by_the_budget_does_not_open_the_circuit() -> None:
    now = [0.0]
    breaker = CircuitBreaker(failure_threshold=1, clock=lambda: now[0])
    r = Router([Timing("a", now), Timing("b", now)], TASKS, breaker=breaker)
    r.complete("t", ASK, start_level=1, time_left=lambda: 5.0)
    assert breaker.allow("b/m")


@pytest.mark.parametrize("streaming", [False, True])
def test_a_provider_that_ignores_its_timeout_is_abandoned(monkeypatch: pytest.MonkeyPatch, streaming: bool) -> None:
    monkeypatch.setattr(router, "MIN_ATTEMPT_SECONDS", 0.05)
    a = Stalled("a")
    r = Router([a, FakeProvider("b")], TASKS)
    started = time.monotonic()
    deadline = started + 0.3
    if streaming:
        stream = r.stream("t", ASK, time_left=lambda: deadline - time.monotonic())
        list(stream)
        result = stream.result
    else:
        result = r.complete("t", ASK, time_left=lambda: deadline - time.monotonic())
    assert time.monotonic() - started < 2.0
    assert result.errors == ["a:timeout", "b:no-time"]
    a.release.set()
    if streaming:
        assert a.closed.wait(2)  # the abandoned stream is closed once it returns


def test_an_infinite_time_left_streams_as_without_a_budget() -> None:
    r = Router([FakeProvider("a"), FakeProvider("b")], TASKS)
    assert list(r.stream("t", ASK, time_left=lambda: math.inf)) == list(r.stream("t", ASK))


def test_call_within_passes_on_the_result_and_the_error() -> None:
    assert call_within(lambda: 7, 1.0) == 7
    with pytest.raises(ZeroDivisionError):
        call_within(lambda: 1 // 0, 1.0)
