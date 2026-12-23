"""RabbitMQ qualification tests for Python RabbitBus + events.consume (ADR-0024).

Verifies all 6 ADR-0024 qualification criteria against a real RabbitMQ 4.x broker:
1. Topic routing across 2 distinct services.
2. Quorum queue + DLQ + x-single-active-consumer: true via `rabbitmqctl list_queues --formatter json`.
3. Publisher confirms enabled and working.
4. Retry -> DLQ on persistent handler error.
5. Inbox deduplication + InMemoryVersionTracker stale version skipping & monotonic recording.
6. Broker restart (`rabbitmqctl stop_app` + `start_app`) reconnects both publisher and consumer.

Skips cleanly when Docker is unavailable. Override the broker image with SHP_TEST_RABBITMQ_IMAGE
(default: `mirror.gcr.io/library/rabbitmq:4.1`, matching `shp_platform.testing.rabbitmq`).
"""

from __future__ import annotations

import json
import os
import threading
import time
import uuid
from collections.abc import Callable, Iterator
from dataclasses import dataclass
from pathlib import Path
from typing import Any

import pika
import pytest
from opentelemetry import trace
from opentelemetry.sdk.trace import TracerProvider
from opentelemetry.sdk.trace.export import SimpleSpanProcessor
from opentelemetry.sdk.trace.export.in_memory_span_exporter import InMemorySpanExporter

from shp_platform import events
from shp_platform.bus import DLX, EXCHANGE, RabbitBus, start_consumer
from shp_platform.events import InMemoryInbox, InMemoryVersionTracker, Outcome
from shp_platform.testing import docker_available

ROOT = Path(__file__).resolve().parents[3]
TRACER = TracerProvider().get_tracer("qualification")
DEFAULT_RABBITMQ_IMAGE = "mirror.gcr.io/library/rabbitmq:4.1"
APPOINTMENT_BOOKED_TYPE = "shp.scheduling.appointment-booked.v1"
NO_SHOW_SCORED_TYPE = "shp.ml.no-show-scored.v1"


@dataclass(frozen=True)
class RabbitCluster:
    container: Any
    url: str

    def exec_rabbitmqctl(self, *args: str) -> str:
        code, raw = self.container.exec(["rabbitmqctl", *args])
        output = raw.decode("utf-8", errors="replace") if isinstance(raw, bytes) else str(raw)
        if code != 0:
            raise RuntimeError(f"rabbitmqctl {' '.join(args)} failed (exit {code}): {output}")
        return output

    def list_queues(self) -> list[dict[str, Any]]:
        raw = self.exec_rabbitmqctl("-q", "list_queues", "--formatter", "json", "name", "type", "durable", "arguments")
        data = json.loads(raw)
        assert isinstance(data, list)
        return [item for item in data if isinstance(item, dict)]

    def list_bindings(self) -> list[dict[str, Any]]:
        raw = self.exec_rabbitmqctl(
            "-q",
            "list_bindings",
            "--formatter",
            "json",
            "source_name",
            "destination_name",
            "routing_key",
        )
        data = json.loads(raw)
        assert isinstance(data, list)
        return [item for item in data if isinstance(item, dict)]

    def list_channels(self) -> list[dict[str, Any]]:
        raw = self.exec_rabbitmqctl("-q", "list_channels", "--formatter", "json", "confirm")
        data = json.loads(raw)
        assert isinstance(data, list)
        return [item for item in data if isinstance(item, dict)]


def _parse_queue_args(raw: Any) -> dict[str, Any]:
    """Normalize rabbitmqctl list_queues `arguments` (dict or list of [key, type, value] triples)."""
    if isinstance(raw, dict):
        return dict(raw)
    if isinstance(raw, list):
        parsed: dict[str, Any] = {}
        for entry in raw:
            if isinstance(entry, list) and len(entry) >= 3 and isinstance(entry[0], str):
                parsed[entry[0]] = entry[2]
        return parsed
    return {}


def _wait_for_amqp(url: str, timeout: float = 90.0) -> None:
    deadline = time.monotonic() + timeout
    last_err: Exception | None = None
    while time.monotonic() < deadline:
        try:
            conn = pika.BlockingConnection(pika.URLParameters(url))
            conn.close()
            return
        except Exception as exc:  # noqa: BLE001
            last_err = exc
            time.sleep(0.5)
    raise TimeoutError(f"RabbitMQ did not accept AMQP connections within {timeout}s: {last_err}")


def _wait_until(predicate: Callable[[], bool], timeout: float = 20.0, interval: float = 0.1, desc: str = "") -> None:
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        if predicate():
            return
        time.sleep(interval)
    raise TimeoutError(f"Timed out after {timeout}s waiting for {desc or 'condition'}")


def _wait_for_binding(cluster: RabbitCluster, queue_name: str, routing_key: str, timeout: float = 15.0) -> None:
    def _bound() -> bool:
        return any(
            b.get("source_name") == EXCHANGE
            and b.get("destination_name") == queue_name
            and b.get("routing_key") == routing_key
            for b in cluster.list_bindings()
        )

    _wait_until(_bound, timeout=timeout, interval=0.2, desc=f"binding {EXCHANGE} -> {queue_name} ({routing_key})")


def _booked_event(subject: str | None = None, version: int = 1) -> dict[str, Any]:
    data = json.loads((ROOT / "contracts/events/scheduling/appointment-booked.v1.example.json").read_text("utf-8"))
    data["version"] = version
    return events.create(
        "scheduling",
        APPOINTMENT_BOOKED_TYPE,
        subject or f"Appointment/{uuid.uuid4()}",
        data,
    )


def _scored_event(subject: str | None = None) -> dict[str, Any]:
    return events.create(
        "ml",
        NO_SHOW_SCORED_TYPE,
        subject or f"Appointment/{uuid.uuid4()}",
        {
            "appointmentId": str(uuid.uuid4()),
            "patientId": str(uuid.uuid4()),
            "start": "2026-12-03T01:15:00Z",
            "score": 0.42,
            "threshold": 0.30,
            "highRisk": True,
            "modelName": "no-show-xgb",
            "modelVersion": "1",
            "scoredAt": "2026-11-20T02:15:03Z",
        },
    )


@pytest.fixture(scope="module")
def rabbit_cluster() -> Iterator[RabbitCluster]:
    if not docker_available():
        pytest.skip("Docker is required for RabbitMQ qualification tests")
    from testcontainers.core.container import DockerContainer

    image = os.environ.get("SHP_TEST_RABBITMQ_IMAGE", DEFAULT_RABBITMQ_IMAGE)
    container = (
        DockerContainer(image)
        .with_env("RABBITMQ_DEFAULT_USER", "shp")
        .with_env("RABBITMQ_DEFAULT_PASS", "shp-test")
        .with_exposed_ports(5672)
    )
    container.start()
    try:
        url = f"amqp://shp:shp-test@{container.get_container_host_ip()}:{container.get_exposed_port(5672)}/%2F"
        _wait_for_amqp(url)
        yield RabbitCluster(container=container, url=url)
    finally:
        container.stop()


def test_01_topic_routing_across_two_distinct_services(rabbit_cluster: RabbitCluster) -> None:
    """Criterion 1: Topic exchange routes events selectively across 2 distinct services."""
    bus = RabbitBus(rabbit_cluster.url)
    svc_a = f"qual-svc-a-{uuid.uuid4().hex[:8]}"
    svc_b = f"qual-svc-b-{uuid.uuid4().hex[:8]}"
    seen_a: list[str] = []
    seen_b: list[str] = []
    stop = threading.Event()

    def handle_a(body: bytes, _attempt: int) -> Outcome:
        seen_a.append(json.loads(body)["id"])
        return Outcome.PROCESSED

    def handle_b(body: bytes, _attempt: int) -> Outcome:
        seen_b.append(json.loads(body)["id"])
        return Outcome.PROCESSED

    t_a = start_consumer(bus, svc_a, [APPOINTMENT_BOOKED_TYPE], handle_a, stop, reconnect_delay=0.2)
    t_b = start_consumer(bus, svc_b, [NO_SHOW_SCORED_TYPE], handle_b, stop, reconnect_delay=0.2)
    try:
        _wait_for_binding(rabbit_cluster, svc_a, APPOINTMENT_BOOKED_TYPE)
        _wait_for_binding(rabbit_cluster, svc_b, NO_SHOW_SCORED_TYPE)

        evt_booked = _booked_event()
        evt_scored = _scored_event()
        bus.publish(evt_booked)
        bus.publish(evt_scored)

        _wait_until(
            lambda: evt_booked["id"] in seen_a and evt_scored["id"] in seen_b,
            timeout=15.0,
            desc="both services to receive their respective events",
        )
        # Allow a brief window to confirm no cross-routing occurs.
        time.sleep(0.8)
        assert seen_a == [evt_booked["id"]]
        assert seen_b == [evt_scored["id"]]
    finally:
        stop.set()
        t_a.join(timeout=10)
        t_b.join(timeout=10)
        bus.close()


def test_02_quorum_queue_dlq_and_single_active_consumer(rabbit_cluster: RabbitCluster) -> None:
    """Criterion 2: Quorum queue + DLQ + x-single-active-consumer: true verified via rabbitmqctl."""
    bus = RabbitBus(rabbit_cluster.url)
    consumer = f"qual-quorum-{uuid.uuid4().hex[:8]}"
    dlq_name = f"{consumer}.dlq"
    stop = threading.Event()

    def noop(_body: bytes, _attempt: int) -> Outcome:
        return Outcome.PROCESSED

    thread = start_consumer(bus, consumer, [APPOINTMENT_BOOKED_TYPE], noop, stop, reconnect_delay=0.2)
    try:
        _wait_for_binding(rabbit_cluster, consumer, APPOINTMENT_BOOKED_TYPE)

        queues_by_name = {q["name"]: q for q in rabbit_cluster.list_queues()}
        assert consumer in queues_by_name
        assert dlq_name in queues_by_name

        main_q = queues_by_name[consumer]
        assert main_q["type"] == "quorum"
        assert main_q["durable"] is True
        main_args = _parse_queue_args(main_q["arguments"])
        assert main_args["x-queue-type"] == "quorum"
        assert main_args["x-single-active-consumer"] is True
        assert main_args["x-dead-letter-exchange"] == DLX
        assert main_args["x-dead-letter-routing-key"] == consumer
        assert main_args["x-delivery-limit"] == events.MAX_ATTEMPTS - 1

        dlq = queues_by_name[dlq_name]
        assert dlq["type"] == "quorum"
        assert dlq["durable"] is True
        assert _parse_queue_args(dlq["arguments"])["x-queue-type"] == "quorum"
    finally:
        stop.set()
        thread.join(timeout=10)
        bus.close()


def test_03_publisher_confirms_enabled_and_working(rabbit_cluster: RabbitCluster) -> None:
    """Criterion 3: Publisher confirms are enabled on the broker channel and confirm published events."""
    bus = RabbitBus(rabbit_cluster.url)
    consumer = f"qual-confirm-{uuid.uuid4().hex[:8]}"
    received: list[str] = []
    stop = threading.Event()

    def handle(body: bytes, _attempt: int) -> Outcome:
        received.append(json.loads(body)["id"])
        return Outcome.PROCESSED

    thread = start_consumer(bus, consumer, [APPOINTMENT_BOOKED_TYPE], handle, stop, reconnect_delay=0.2)
    try:
        _wait_for_binding(rabbit_cluster, consumer, APPOINTMENT_BOOKED_TYPE)

        published = [_booked_event() for _ in range(3)]
        for evt in published:
            bus.publish(evt)

        channels = rabbit_cluster.list_channels()
        assert any(ch.get("confirm") is True for ch in channels), f"No confirm-mode channel found: {channels}"

        expected_ids = [evt["id"] for evt in published]
        _wait_until(
            lambda: len(received) == len(expected_ids),
            timeout=15.0,
            desc="all confirmed events to be delivered",
        )
        assert sorted(received) == sorted(expected_ids)
    finally:
        stop.set()
        thread.join(timeout=10)
        bus.close()


def test_04_retry_to_dlq_on_persistent_handler_error(rabbit_cluster: RabbitCluster) -> None:
    """Criterion 4: Persistent handler errors retry MAX_ATTEMPTS times then route to DLQ."""
    bus = RabbitBus(rabbit_cluster.url)
    consumer = f"qual-dlq-{uuid.uuid4().hex[:8]}"
    inbox = InMemoryInbox()
    attempts: list[int] = []
    outcomes: list[Outcome] = []
    stop = threading.Event()

    def failing_handler(_evt: dict[str, Any]) -> None:
        raise RuntimeError("persistent downstream failure")

    def bus_handler(body: bytes, attempt: int) -> Outcome:
        attempts.append(attempt)
        res = events.consume(body, consumer, failing_handler, inbox, attempt, tracer=TRACER)
        outcomes.append(res.outcome)
        return res.outcome

    thread = start_consumer(bus, consumer, [APPOINTMENT_BOOKED_TYPE], bus_handler, stop, reconnect_delay=0.2)
    try:
        _wait_for_binding(rabbit_cluster, consumer, APPOINTMENT_BOOKED_TYPE)

        poison = _booked_event()
        bus.publish(poison)

        _wait_until(
            lambda: len(attempts) >= events.MAX_ATTEMPTS,
            timeout=30.0,
            desc=f"{events.MAX_ATTEMPTS} delivery attempts",
        )

        assert attempts[: events.MAX_ATTEMPTS] == list(range(1, events.MAX_ATTEMPTS + 1))
        assert outcomes[: events.MAX_ATTEMPTS] == [Outcome.RETRY] * (events.MAX_ATTEMPTS - 1) + [Outcome.DEAD_LETTER]
        assert not inbox.seen(consumer, poison["id"])

        conn = pika.BlockingConnection(pika.URLParameters(rabbit_cluster.url))
        try:
            ch = conn.channel()
            dead_body: bytes | None = None

            def _fetch_dlq() -> bool:
                nonlocal dead_body
                _, _, body = ch.basic_get(f"{consumer}.dlq", auto_ack=True)
                if body is not None:
                    dead_body = body
                    return True
                return False

            _wait_until(_fetch_dlq, timeout=15.0, interval=0.2, desc="dead-lettered message in DLQ")
            assert dead_body is not None
            assert json.loads(dead_body)["id"] == poison["id"]
        finally:
            conn.close()
    finally:
        stop.set()
        thread.join(timeout=10)
        bus.close()


def test_05_inbox_deduplication_and_version_tracker(rabbit_cluster: RabbitCluster) -> None:
    """Criterion 5: Inbox deduplication + InMemoryVersionTracker stale version skipping & monotonic recording."""
    bus = RabbitBus(rabbit_cluster.url)
    consumer = f"qual-dedup-{uuid.uuid4().hex[:8]}"
    inbox = InMemoryInbox()
    tracker = InMemoryVersionTracker()
    processed_versions: list[int] = []
    results: list[tuple[str, Outcome, str]] = []
    stop = threading.Event()

    def handle_event(evt: dict[str, Any]) -> None:
        processed_versions.append(int(evt["data"]["version"]))

    def bus_handler(body: bytes, attempt: int) -> Outcome:
        res = events.consume(body, consumer, handle_event, inbox, attempt, version_tracker=tracker, tracer=TRACER)
        results.append((json.loads(body)["id"], res.outcome, res.reason))
        return res.outcome

    thread = start_consumer(bus, consumer, [APPOINTMENT_BOOKED_TYPE], bus_handler, stop, reconnect_delay=0.2)
    try:
        _wait_for_binding(rabbit_cluster, consumer, APPOINTMENT_BOOKED_TYPE)

        subject = f"Appointment/{uuid.uuid4()}"
        evt_v2 = _booked_event(subject=subject, version=2)
        evt_v1_stale = _booked_event(subject=subject, version=1)
        evt_v2_stale = _booked_event(subject=subject, version=2)
        evt_v3 = _booked_event(subject=subject, version=3)

        # 1) Initial delivery at version 2 -> processed.
        bus.publish(evt_v2)
        _wait_until(lambda: len(results) == 1, timeout=15.0, desc="v2 processed")

        # 2) Exact duplicate (same event id) -> skipped by inbox.
        bus.publish(evt_v2)
        _wait_until(lambda: len(results) == 2, timeout=15.0, desc="v2 duplicate skipped")

        # 3) Lower version (v1 < v2) -> skipped by version tracker.
        bus.publish(evt_v1_stale)
        _wait_until(lambda: len(results) == 3, timeout=15.0, desc="v1 stale skipped")

        # 4) Equal version with new event id (v2 <= v2) -> skipped by version tracker.
        bus.publish(evt_v2_stale)
        _wait_until(lambda: len(results) == 4, timeout=15.0, desc="v2 equal stale skipped")

        # 5) Higher version (v3 > v2) -> processed and recorded monotonically.
        bus.publish(evt_v3)
        _wait_until(lambda: len(results) == 5, timeout=15.0, desc="v3 processed")

        assert processed_versions == [2, 3]
        assert tracker.last_processed_version(subject) == 3
        assert inbox.seen(consumer, evt_v2["id"]) is True
        assert inbox.seen(consumer, evt_v3["id"]) is True
        assert inbox.seen(consumer, evt_v1_stale["id"]) is False
        assert inbox.seen(consumer, evt_v2_stale["id"]) is False
        assert results == [
            (evt_v2["id"], Outcome.PROCESSED, ""),
            (evt_v2["id"], Outcome.DUPLICATE, ""),
            (evt_v1_stale["id"], Outcome.DUPLICATE, "stale version"),
            (evt_v2_stale["id"], Outcome.DUPLICATE, "stale version"),
            (evt_v3["id"], Outcome.PROCESSED, ""),
        ]
    finally:
        stop.set()
        thread.join(timeout=10)
        bus.close()


def test_06_broker_restart_reconnects_publisher_and_consumer(rabbit_cluster: RabbitCluster) -> None:
    """Criterion 6: Broker restart reconnects both RabbitBus.publish and start_consumer."""
    bus = RabbitBus(rabbit_cluster.url)
    consumer = f"qual-restart-{uuid.uuid4().hex[:8]}"
    received: list[str] = []
    stop = threading.Event()

    def handle(body: bytes, _attempt: int) -> Outcome:
        received.append(json.loads(body)["id"])
        return Outcome.PROCESSED

    thread = start_consumer(bus, consumer, [APPOINTMENT_BOOKED_TYPE], handle, stop, reconnect_delay=0.2)
    try:
        _wait_for_binding(rabbit_cluster, consumer, APPOINTMENT_BOOKED_TYPE)

        before = _booked_event()
        bus.publish(before)
        _wait_until(lambda: before["id"] in received, timeout=15.0, desc="pre-restart event delivery")

        # Simulate broker restart while keeping the same RabbitBus publisher and consumer thread alive.
        rabbit_cluster.exec_rabbitmqctl("stop_app")
        rabbit_cluster.exec_rabbitmqctl("start_app")
        _wait_for_amqp(rabbit_cluster.url, timeout=60.0)

        # Publish on the same RabbitBus instance (stale connection must be retried transparently).
        after = _booked_event()
        bus.publish(after)

        _wait_until(lambda: after["id"] in received, timeout=30.0, desc="post-restart event delivery")
        assert before["id"] in received
        assert after["id"] in received
    finally:
        stop.set()
        thread.join(timeout=10)
        bus.close()


def test_trace_context_survives_rabbitmq(rabbit_cluster: RabbitCluster) -> None:
    bus = RabbitBus(rabbit_cluster.url)
    consumer = f"trace-{uuid.uuid4().hex[:8]}"
    stop = threading.Event()
    exporter = InMemorySpanExporter()
    provider = TracerProvider()
    provider.add_span_processor(SimpleSpanProcessor(exporter))
    tracer = provider.get_tracer("test")
    inbox = InMemoryInbox()

    def handle(body: bytes, attempt: int) -> Outcome:
        return events.consume(body, consumer, lambda _: None, inbox, attempt, tracer=tracer).outcome

    thread = start_consumer(bus, consumer, [APPOINTMENT_BOOKED_TYPE], handle, stop, reconnect_delay=0.2)
    try:
        _wait_for_binding(rabbit_cluster, consumer, APPOINTMENT_BOOKED_TYPE)
        with tracer.start_as_current_span("producer") as producer:
            evt = _booked_event()
        bus.publish(evt)
        _wait_until(lambda: len(exporter.get_finished_spans()) == 2)
        child = exporter.get_finished_spans()[-1]
        assert child.kind is trace.SpanKind.CONSUMER
        assert child.parent is not None
        assert child.parent.span_id == producer.get_span_context().span_id
        assert child.context.trace_id == producer.get_span_context().trace_id
    finally:
        stop.set()
        thread.join(timeout=10)
        bus.close()
        provider.shutdown()
