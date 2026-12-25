"""Wall-clock limit for a blocking call. An HTTP client timeout does not give one: httpx applies it to connect, write
and each read separately, so their sum can be much longer."""

import threading
from collections.abc import Callable
from concurrent.futures import Future
from contextvars import copy_context


def call_within[T](fn: Callable[[], T], seconds: float, on_abandoned: Callable[[], None] | None = None) -> T:
    """`fn()`, waiting at most `seconds`, else `TimeoutError`. The abandoned call cannot be interrupted: it goes on in
    its thread until its own timeouts end it, then `on_abandoned` runs (release what `fn` was using)."""
    future: Future[T] = Future()
    context = copy_context()

    def run() -> None:
        try:
            future.set_result(context.run(fn))
        except BaseException as exc:  # noqa: BLE001 - handed to the waiting caller
            future.set_exception(exc)

    threading.Thread(target=run, name="call-within", daemon=True).start()
    try:
        return future.result(seconds)
    except TimeoutError:
        if on_abandoned is not None:
            future.add_done_callback(lambda _: on_abandoned())
        raise
