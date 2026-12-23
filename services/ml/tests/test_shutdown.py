"""Graceful shutdown budget of the image (CD-20).

The chart gives the pod a 10 s preStop sleep and a 60 s grace period, so the app has 20 s after SIGTERM. The image must
start uvicorn in exec form (uvicorn is PID 1 and receives SIGTERM) with `--timeout-graceful-shutdown 20`. The same
uvicorn behaviour is exercised by services/ai/tests/test_shutdown.py.
"""

import json
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
DOCKERFILE = ROOT / "Dockerfile"


def _entrypoint() -> list[str]:
    lines = [line for line in DOCKERFILE.read_text().splitlines() if line.startswith("ENTRYPOINT ")]
    assert len(lines) == 1, "the Dockerfile must have exactly one ENTRYPOINT line"
    argv = json.loads(lines[0].removeprefix("ENTRYPOINT "))
    assert isinstance(argv, list), "ENTRYPOINT must be exec form so that uvicorn receives SIGTERM"
    return argv


def test_image_limits_graceful_shutdown_to_20_seconds() -> None:
    argv = _entrypoint()
    assert argv[:2] == ["uvicorn", "shp_ml.main:app"]
    assert "--timeout-graceful-shutdown" in argv, "uvicorn runs without a shutdown limit"
    assert argv[argv.index("--timeout-graceful-shutdown") + 1] == "20"
