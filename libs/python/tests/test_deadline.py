"""Wall-clock deadline helper (AI-34)."""

import threading
import time

import pytest

from shp_platform.deadline import NotStartedError, call_within


def test_call_within_returns_result() -> None:
    assert call_within(lambda: 42, 1.0) == 42


def test_call_within_propagates_exception() -> None:
    def boom() -> None:
        raise ValueError("bad input")

    with pytest.raises(ValueError, match="bad input"):
        call_within(boom, 1.0)


def test_call_within_raises_timeout_at_deadline() -> None:
    release = threading.Event()
    finished = threading.Event()

    def slow() -> None:
        release.wait(30.0)
        finished.set()

    started = time.monotonic()
    try:
        with pytest.raises(TimeoutError):
            call_within(slow, 0.2)
        elapsed = time.monotonic() - started
        assert not finished.is_set()
        assert 0.15 <= elapsed < 5.0
    finally:
        release.set()


def test_call_within_raises_not_started_when_thread_start_fails(monkeypatch: pytest.MonkeyPatch) -> None:
    ran = False

    def fail_start(self: threading.Thread) -> None:
        raise RuntimeError("can't start new thread")

    def work() -> int:
        nonlocal ran
        ran = True
        return 1

    monkeypatch.setattr(threading.Thread, "start", fail_start)
    with pytest.raises(NotStartedError):
        call_within(work, 1.0)
    assert not ran
