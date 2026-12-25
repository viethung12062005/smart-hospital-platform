"""Wall-clock limit for a blocking call. An HTTP client timeout does not give one: httpx applies it to connect, write
and each read separately, so their sum can be much longer."""

import threading
from collections.abc import Callable
from concurrent.futures import Future
from contextvars import copy_context


class NotStartedError(RuntimeError):
    """The worker thread could not be started, so the call never ran."""


def call_within[T](fn: Callable[[], T], seconds: float) -> T:
    """`fn()`, waiting at most `seconds`, else `TimeoutError`. Raises `NotStartedError` if the thread cannot be
    started. The abandoned call cannot be interrupted: it goes on in its thread until its own timeouts end it."""
    future: Future[T] = Future()
    context = copy_context()

    def run() -> None:
        try:
            future.set_result(context.run(fn))
        except BaseException as exc:  # noqa: BLE001 - handed to the waiting caller
            future.set_exception(exc)

    thread = threading.Thread(target=run, name="call-within", daemon=True)
    try:
        thread.start()
    except RuntimeError as exc:
        raise NotStartedError("could not start call-within thread") from exc
    return future.result(seconds)
