"""NFR-O1: the document-uploaded consumer continues the producer's trace in a CONSUMER span, and never runs untraced."""

import json
import uuid
from typing import Any

import pytest
from opentelemetry import trace
from opentelemetry.sdk.trace import TracerProvider
from opentelemetry.sdk.trace.export import SimpleSpanProcessor
from opentelemetry.sdk.trace.export.in_memory_span_exporter import InMemorySpanExporter

from shp_ai.deps import Deps
from shp_ai.extraction import DOC_TYPE_LAB_RESULT, EVENT_TYPE, ingest_document_uploaded
from shp_ai.extraction.service import make_consumer_handler
from shp_platform import events
from shp_platform.events import Outcome

PRODUCER_TRACE_ID = "4bf92f3577b34da6a3ce929d0e0e4736"
PRODUCER_SPAN_ID = "00f067aa0ba902b7"


def _provider() -> tuple[TracerProvider, InMemorySpanExporter]:
    exporter = InMemorySpanExporter()
    provider = TracerProvider()
    provider.add_span_processor(SimpleSpanProcessor(exporter))
    return provider, exporter


def _event(parent: Any = None) -> dict[str, Any]:
    doc_id = str(uuid.uuid4())
    data: dict[str, Any] = {
        "documentId": doc_id,
        "version": 1,
        "patientId": str(uuid.uuid4()),
        "type": DOC_TYPE_LAB_RESULT,
        "contentType": "image/png",
        "size": 1024,
        "uploadedBy": "dr-cardio",
        "availableAt": "2026-12-01T08:00:00Z",
    }
    evt = events.create("document", EVENT_TYPE, f"Document/{doc_id}", data)
    if parent is not None:
        evt["traceparent"] = parent
    return evt


def test_ingest_continues_the_producer_trace(make_deps: Any) -> None:
    deps = make_deps()
    provider, exporter = _provider()
    raw = json.dumps(_event(f"00-{PRODUCER_TRACE_ID}-{PRODUCER_SPAN_ID}-01")).encode()

    result, job_id = ingest_document_uploaded(deps.client, deps.db, "ai", raw, tracer=provider.get_tracer("shp.ai"))

    assert result.outcome is Outcome.PROCESSED
    assert job_id is not None
    (span,) = exporter.get_finished_spans()
    assert span.kind is trace.SpanKind.CONSUMER
    assert f"{span.context.trace_id:032x}" == PRODUCER_TRACE_ID
    assert span.parent is not None
    assert f"{span.parent.span_id:016x}" == PRODUCER_SPAN_ID
    provider.shutdown()


@pytest.mark.parametrize("parent", [None, "invalid", "00-" + "0" * 32 + "-" + "0" * 16 + "-01", 42])
def test_ingest_without_a_valid_parent_starts_a_new_root_consumer_span(make_deps: Any, parent: Any) -> None:
    deps = make_deps()
    provider, exporter = _provider()
    evt = _event()
    if parent is not None:
        evt["traceparent"] = parent

    result, job_id = ingest_document_uploaded(
        deps.client, deps.db, "ai", json.dumps(evt).encode(), tracer=provider.get_tracer("shp.ai")
    )

    assert result.outcome is Outcome.PROCESSED
    assert job_id is not None
    (span,) = exporter.get_finished_spans()
    assert span.kind is trace.SpanKind.CONSUMER
    assert span.parent is None
    assert span.context.is_valid
    provider.shutdown()


def test_ingest_requires_an_explicit_tracer(make_deps: Any) -> None:
    deps = make_deps()
    with pytest.raises(TypeError):
        ingest_document_uploaded(deps.client, deps.db, "ai", json.dumps(_event()).encode())  # type: ignore[call-arg]


def test_consumer_handler_runs_each_delivery_in_a_span_of_the_app_tracer(make_deps: Any) -> None:
    deps: Deps = make_deps()
    provider, exporter = _provider()
    deps.tracer = provider.get_tracer("shp.ai")
    handler = make_consumer_handler(deps)

    assert handler(json.dumps(_event(f"00-{PRODUCER_TRACE_ID}-{PRODUCER_SPAN_ID}-01")).encode(), 1) is Outcome.PROCESSED
    (span,) = exporter.get_finished_spans()
    assert span.kind is trace.SpanKind.CONSUMER
    provider.shutdown()


def test_consumer_handler_refuses_to_start_without_an_app_tracer(make_deps: Any) -> None:
    deps = make_deps()
    with pytest.raises(RuntimeError, match="tracer"):
        make_consumer_handler(deps)
