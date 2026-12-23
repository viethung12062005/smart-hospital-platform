"""Graceful shutdown budget of the image (CD-20).

The chart gives the pod a 10 s preStop sleep and a 60 s grace period, so the app has 20 s after SIGTERM. The image must
start uvicorn in exec form (uvicorn is PID 1 and receives SIGTERM) with `--timeout-graceful-shutdown 20`. The behaviour
tests run the same uvicorn with a slow in-flight request: it must finish after SIGTERM, and a request that outlives the
limit must not keep the process alive.
"""

import json
import signal
import socket
import subprocess
import sys
import threading
import time
from pathlib import Path

import httpx
import pytest

ROOT = Path(__file__).resolve().parents[1]
DOCKERFILE = ROOT / "Dockerfile"

SLOW_APP = """
import asyncio
from pathlib import Path


async def app(scope, receive, send):
    if scope["type"] == "lifespan":
        while True:
            message = await receive()
            if message["type"] == "lifespan.startup":
                await send({"type": "lifespan.startup.complete"})
            elif message["type"] == "lifespan.shutdown":
                await send({"type": "lifespan.shutdown.complete"})
                return
    path = scope["path"]
    seconds = 0 if path == "/ready" else int(path.rsplit("/", 1)[1])
    if path != "/ready":
        Path(MARKER).write_text("started")  # the test waits for this before it sends SIGTERM
    await asyncio.sleep(seconds)
    body = b"ok" if path == "/ready" else b"done"
    await send({"type": "http.response.start", "status": 200, "headers": [(b"content-type", b"text/plain")]})
    await send({"type": "http.response.body", "body": body})
"""


def _entrypoint() -> list[str]:
    lines = [line for line in DOCKERFILE.read_text().splitlines() if line.startswith("ENTRYPOINT ")]
    assert len(lines) == 1, "the Dockerfile must have exactly one ENTRYPOINT line"
    argv = json.loads(lines[0].removeprefix("ENTRYPOINT "))
    assert isinstance(argv, list), "ENTRYPOINT must be exec form so that uvicorn receives SIGTERM"
    return argv


def _configured_limit() -> str:
    argv = _entrypoint()
    assert "--timeout-graceful-shutdown" in argv, "uvicorn runs without a shutdown limit"
    return argv[argv.index("--timeout-graceful-shutdown") + 1]


def test_image_limits_graceful_shutdown_to_20_seconds() -> None:
    argv = _entrypoint()
    assert argv[:2] == ["uvicorn", "shp_ai.main:app"]
    assert _configured_limit() == "20"


def _write_app(app_dir: Path, marker: Path) -> None:
    (app_dir / "slowapp.py").write_text(f"MARKER = {str(marker)!r}\n" + SLOW_APP)


def _wait_for_marker(marker: Path, timeout: float = 5.0) -> None:
    deadline = time.monotonic() + timeout
    while not marker.exists():
        if time.monotonic() > deadline:
            raise AssertionError("the slow request never reached the app")
        time.sleep(0.05)


def _free_port() -> int:
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        return int(sock.getsockname()[1])


def _start_uvicorn(app_dir: Path, limit: str) -> tuple[subprocess.Popen[bytes], str]:
    port = _free_port()
    base = f"http://127.0.0.1:{port}"
    proc = subprocess.Popen(  # noqa: S603 - fixed argv, no untrusted input
        [
            sys.executable,
            "-m",
            "uvicorn",
            "slowapp:app",
            "--app-dir",
            str(app_dir),
            "--host",
            "127.0.0.1",
            "--port",
            str(port),
            "--timeout-graceful-shutdown",
            limit,
        ],
        stdout=subprocess.DEVNULL,
        stderr=subprocess.DEVNULL,
    )
    deadline = time.monotonic() + 5
    while True:
        try:
            if httpx.get(f"{base}/ready", timeout=0.5).status_code == 200:
                return proc, base
        except httpx.TransportError:
            pass
        if time.monotonic() > deadline or proc.poll() is not None:
            proc.kill()
            raise AssertionError("uvicorn did not start")
        time.sleep(0.1)


# uvicorn re-raises SIGTERM after its shutdown, so a clean stop shows up as -SIGTERM (or 0 when run without a signal).
CLEAN_EXIT = (0, -signal.SIGTERM)


def _call_in_background(url: str, timeout: float, result: dict[str, object]) -> threading.Thread:
    def call() -> None:
        try:
            response = httpx.get(url, timeout=timeout)
            result["status"] = response.status_code
            result["body"] = response.text
        except httpx.TransportError as exc:
            result["error"] = type(exc).__name__

    thread = threading.Thread(target=call, daemon=True)
    thread.start()
    return thread


@pytest.mark.skipif(sys.platform == "win32", reason="SIGTERM handling differs on Windows")
def test_in_flight_request_finishes_after_sigterm(tmp_path: Path) -> None:
    marker = tmp_path / "started"
    _write_app(tmp_path, marker)
    proc, base = _start_uvicorn(tmp_path, _configured_limit())
    try:
        result: dict[str, object] = {}
        caller = _call_in_background(f"{base}/slow/2", timeout=10, result=result)
        _wait_for_marker(marker)
        proc.send_signal(signal.SIGTERM)
        caller.join(10)
        assert proc.wait(timeout=10) in CLEAN_EXIT
    finally:
        if proc.poll() is None:
            proc.kill()
    assert result == {"status": 200, "body": "done"}


@pytest.mark.skipif(sys.platform == "win32", reason="SIGTERM handling differs on Windows")
def test_request_outliving_the_limit_does_not_hold_the_process(tmp_path: Path) -> None:
    marker = tmp_path / "started"
    _write_app(tmp_path, marker)
    proc, base = _start_uvicorn(tmp_path, "1")
    try:
        _call_in_background(f"{base}/slow/30", timeout=40, result={})
        _wait_for_marker(marker)
        started = time.monotonic()
        proc.send_signal(signal.SIGTERM)
        # Without the limit uvicorn would wait the full 30 s for the request; with it the process exits after about 1 s.
        assert proc.wait(timeout=6) in CLEAN_EXIT
        assert time.monotonic() - started < 6
    finally:
        if proc.poll() is None:
            proc.kill()
