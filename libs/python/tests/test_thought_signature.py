"""AI-34: Gemini thought signatures are kept and sent back with tool calls (OpenAI-compatible format).

https://docs.cloud.google.com/vertex-ai/generative-ai/docs/thought-signatures
"""

import json
from typing import Any

import httpx
import pytest

from shp_platform.llm import ChainStep, ChatMessage, Router, TaskConfig, ToolCall
from shp_platform.llm.provider import OpenAICompatibleProvider

DUMMY = "skip_thought_signature_validator"
SIGNATURE = "c2lnbmF0dXJlLTA5MTIzNDU2Nzg="


def _raw_call(call_id: str, extra: Any = None) -> dict[str, Any]:
    call: dict[str, Any] = {"id": call_id, "type": "function", "function": {"name": "search_slots", "arguments": "{}"}}
    if extra is not None:
        call["extra_content"] = extra
    return call


def _signed(signature: str) -> dict[str, Any]:
    return {"google": {"thought_signature": signature}}


def _provider(
    name: str, sent: list[dict[str, Any]], replies: list[list[dict[str, Any]]], thought_signatures: bool = False
) -> OpenAICompatibleProvider:
    """Answers each request with the next list of tool calls ([] = a text answer) and records the request bodies."""

    def handler(request: httpx.Request) -> httpx.Response:
        sent.append(json.loads(request.content))
        calls = replies.pop(0)
        message = {"content": None, "tool_calls": calls} if calls else {"content": "ok"}
        return httpx.Response(200, json={"choices": [{"message": message}]})

    http = httpx.Client(transport=httpx.MockTransport(handler))
    return OpenAICompatibleProvider(
        name, "https://api.example/v1", "k", True, http, thought_signatures=thought_signatures
    )


def _gemini(sent: list[dict[str, Any]], *replies: list[dict[str, Any]]) -> OpenAICompatibleProvider:
    return _provider("any-name", sent, list(replies), thought_signatures=True)


def _deepseek(sent: list[dict[str, Any]], *replies: list[dict[str, Any]]) -> OpenAICompatibleProvider:
    return _provider("deepseek", sent, list(replies))


def _round(p: OpenAICompatibleProvider, messages: list[ChatMessage]) -> None:
    """One model round: append the assistant tool-call message and one result per call, as the booking loop does."""
    c = p.complete("m", messages, 100, 5)
    messages.append(ChatMessage("assistant", c.text, tool_calls=c.tool_calls))
    messages.extend(ChatMessage("tool", "{}", tool_call_id=t.id) for t in c.tool_calls)


def _extras(body: dict[str, Any]) -> list[list[Any]]:
    """`extra_content` of every tool call in the request, one list per assistant message (None = absent)."""
    return [[c.get("extra_content") for c in m["tool_calls"]] for m in body["messages"] if "tool_calls" in m]


def test_gemini_signature_is_sent_back_in_the_next_rounds() -> None:
    sent: list[dict[str, Any]] = []
    p = _gemini(sent, [_raw_call("c1", _signed("sig-1"))], [_raw_call("c2", _signed("sig-2"))], [])
    messages = [ChatMessage("user", "x")]
    _round(p, messages)
    _round(p, messages)
    p.complete("m", messages, 100, 5)

    assert _extras(sent[1]) == [[_signed("sig-1")]]
    assert _extras(sent[2]) == [[_signed("sig-1")], [_signed("sig-2")]]


def test_call_made_by_deepseek_gets_the_dummy_value_for_gemini() -> None:
    first: list[dict[str, Any]] = []
    second: list[dict[str, Any]] = []
    messages = [ChatMessage("user", "x")]
    _round(_deepseek(first, [_raw_call("c1"), _raw_call("c2")]), messages)
    _gemini(second, []).complete("m", messages, 100, 5)

    assert _extras(second[0]) == [[_signed(DUMMY), None]]  # only the first call of a message needs one


def test_deepseek_never_receives_a_gemini_signature() -> None:
    first: list[dict[str, Any]] = []
    second: list[dict[str, Any]] = []
    messages = [ChatMessage("user", "x")]
    _round(_gemini(first, [_raw_call("c1", _signed("sig-1"))]), messages)
    _deepseek(second, []).complete("m", messages, 100, 5)

    assert _extras(second[0]) == [[None]]
    assert "sig-1" not in json.dumps(second[0])


def test_parallel_calls_keep_the_signature_on_the_first_only() -> None:
    sent: list[dict[str, Any]] = []
    p = _gemini(sent, [_raw_call("c1", _signed("sig-1")), _raw_call("c2")], [])
    messages = [ChatMessage("user", "x")]
    _round(p, messages)
    p.complete("m", messages, 100, 5)

    assert _extras(sent[1]) == [[_signed("sig-1"), None]]


@pytest.mark.parametrize(
    "extra",
    [
        "text",
        [],
        7,
        {},
        {"google": None},
        {"google": "text"},
        {"google": []},
        {"google": {}},
        {"google": {"thought_signature": None}},
        {"google": {"thought_signature": 7}},
        {"google": {"thought_signature": ""}},
    ],
)
def test_malformed_extra_content_reads_as_no_signature(extra: Any) -> None:
    sent: list[dict[str, Any]] = []
    c = _gemini(sent, [_raw_call("c1", extra)]).complete("m", [ChatMessage("user", "x")], 100, 5)

    assert c.tool_calls[0].thought_signature is None


def test_router_redaction_leaves_the_signature_unchanged_and_out_of_repr() -> None:
    sent: list[dict[str, Any]] = []
    call = ToolCall("c1", "book", '{"phone": "0912345678"}', thought_signature=SIGNATURE)
    router = Router(
        [_provider("gemini", sent, [[]], thought_signatures=True)],
        {"t": TaskConfig(chain=[ChainStep("gemini", "m")], final_fallback="booking-form")},
    )
    router.complete("t", [ChatMessage("assistant", "", tool_calls=(call,)), ChatMessage("user", "x")])

    assert "0912345678" not in json.dumps(sent[0])
    assert _extras(sent[0]) == [[_signed(SIGNATURE)]]
    assert SIGNATURE not in repr(call)
