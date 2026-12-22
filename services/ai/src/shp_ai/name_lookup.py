"""Fetch the caller's names while the request does its other work, so masking them adds no latency of its own."""

from concurrent.futures import Future, ThreadPoolExecutor
from contextvars import copy_context

from shp_ai.directory import Directory
from shp_platform.errors import ShpError
from shp_platform.security import Principal

_POOL = ThreadPoolExecutor(max_workers=32, thread_name_prefix="names")

# Stored instead of a question whose names could not be masked; its owner sees it in the conversation history.
QUESTION_WITHHELD = "[Câu hỏi không được lưu vì chưa tra cứu được tên cần che]"


class NameLookup:
    """A running lookup. Calling it waits for the names (at most `timeout` seconds), or raises a `ShpError` when the
    lookup failed or took too long: the caller must then not call an LLM provider."""

    def __init__(self, future: Future[tuple[str, ...]]) -> None:
        self._future = future

    def __call__(self, timeout: float | None = None) -> tuple[str, ...]:
        try:
            return self._future.result(timeout)
        except TimeoutError:
            self.cancel()
            raise ShpError("dependency-unavailable") from None

    def ready(self) -> tuple[str, ...] | None:
        """The names without waiting; None while the lookup runs, and when it failed or was cancelled."""
        f = self._future
        return f.result() if f.done() and not f.cancelled() and f.exception() is None else None

    def cancel(self) -> None:
        """Nobody needs the names any more: do not start the lookup if it is still queued."""
        self._future.cancel()


def start(directory: Directory, principal: Principal) -> NameLookup:
    return NameLookup(_POOL.submit(copy_context().run, directory.names, principal))
