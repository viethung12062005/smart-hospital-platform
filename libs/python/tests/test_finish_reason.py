"""The router says why the provider stopped, so a caller can tell a cut-off answer from a complete one."""

import json
from typing import Any

import httpx
import pytest

from shp_platform.llm import ChainStep, ChatMessage, Router, TaskConfig
from shp_platform.llm.provider import OpenAICompatibleProvider

TASKS = {"t": TaskConfig(chain=[ChainStep("deepseek", "m")], final_fallback="none")}
ASK = [ChatMessage("user", "xin chao")]


def _router(**response: Any) -> Router:
    transport = httpx.MockTransport(lambda _: httpx.Response(200, **response))
    provider = OpenAICompatibleProvider("deepseek", "http://llm.test", "", True, http=httpx.Client(transport=transport))
    return Router([provider], TASKS)


@pytest.mark.parametrize("reason", ["length", "stop", None])
def test_complete_reports_the_finish_reason(reason: str | None) -> None:
    choice = {"message": {"content": "chao"}} | ({"finish_reason": reason} if reason else {})
    assert _router(json={"choices": [choice]}).complete("t", ASK).finish_reason == reason


def test_stream_reports_the_finish_reason() -> None:
    events = [
        {"choices": [{"delta": {"content": "chao"}, "finish_reason": None}]},
        {"choices": [{"delta": {}, "finish_reason": "length"}]},
    ]
    body = "".join(f"data: {json.dumps(e)}\n\n" for e in events) + "data: [DONE]\n\n"
    stream = _router(text=body).stream("t", ASK)
    list(stream)
    assert stream.result.finish_reason == "length"
