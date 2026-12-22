"""Fetch the caller's names while the request does its other work, so masking them adds no latency of its own."""

from collections.abc import Callable
from concurrent.futures import ThreadPoolExecutor
from contextvars import copy_context

from shp_ai.directory import Directory
from shp_platform.security import Principal

Names = Callable[[], tuple[str, ...]]

_POOL = ThreadPoolExecutor(max_workers=32, thread_name_prefix="names")


def start(directory: Directory, principal: Principal) -> Names:
    """Start the lookup now. The returned function waits for the names, or raises the lookup's `ShpError`: the caller
    must then not call an LLM provider."""
    return _POOL.submit(copy_context().run, directory.names, principal).result
