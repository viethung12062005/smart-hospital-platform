"""Event bus for Python services (PY-03; 13-events §1).

RabbitMQ topic exchange `shp-events`, routing key = `type`. Each consumer has one quorum queue
`<consumer>`, `x-delivery-limit` = 4 (5 deliveries total); exceeding the limit or a permanent error →
dead-letter exchange `shp-events.dlx` → queue `<consumer>.dlq`.
Outcome decisions (done, duplicate, retry, DLQ) live in `shp_platform.events.consume`; this module only transports.
"""

import contextlib
import json
import logging
import threading
from collections.abc import Callable, Sequence
from typing import Any, Protocol

from shp_platform.events import MAX_ATTEMPTS, Outcome

EXCHANGE = "shp-events"
DLX = "shp-events.dlx"
# The body is the full structured CloudEvent, but it must be declared as plain JSON: with
# application/cloudevents+json, Spring Cloud Function (the Java consumers) unwraps the envelope into headers and the
# consumer then sees no id/type and rejects the event. Same choice as StreamEventPublisher.java (13-events §1.1).
CONTENT_TYPE = "application/json"
LOG = logging.getLogger("shp.bus")

Handler = Callable[[bytes, int], Outcome]  # (message body, delivery attempt starting at 1) -> decision


class Bus(Protocol):
    def publish(self, event: dict[str, Any]) -> None: ...

    def consume(self, consumer: str, types: Sequence[str], handler: Handler, stop: threading.Event) -> None: ...


def _body(event: dict[str, Any]) -> bytes:
    return json.dumps(event, ensure_ascii=False, separators=(",", ":")).encode()


class RabbitBus:
    def __init__(self, url: str) -> None:
        import pika

        self._pika = pika
        self._params = pika.URLParameters(url)
        self._lock = threading.Lock()
        self._conn: Any = None
        self._channel: Any = None

    def _declare(self, ch: Any) -> None:
        ch.exchange_declare(EXCHANGE, exchange_type="topic", durable=True)
        ch.exchange_declare(DLX, exchange_type="direct", durable=True)

    def _close_publisher(self) -> None:
        if self._conn is not None and self._conn.is_open:
            with contextlib.suppress(self._pika.exceptions.AMQPError, OSError):
                self._conn.close()
        self._conn = None
        self._channel = None

    def _connect_publisher(self) -> None:
        self._close_publisher()
        self._conn = self._pika.BlockingConnection(self._params)
        self._channel = self._conn.channel()
        self._channel.confirm_delivery()
        self._declare(self._channel)

    def _do_publish(self, event: dict[str, Any]) -> None:
        self._channel.basic_publish(
            EXCHANGE,
            event["type"],
            _body(event),
            self._pika.BasicProperties(
                content_type=CONTENT_TYPE, message_id=event["id"], delivery_mode=2, type=event["type"]
            ),
            mandatory=False,
        )

    def publish(self, event: dict[str, Any]) -> None:
        with self._lock:
            if self._channel is None or self._channel.is_closed or self._conn is None or self._conn.is_closed:
                self._connect_publisher()
            try:
                self._do_publish(event)
            except self._pika.exceptions.AMQPError:
                self._connect_publisher()
                self._do_publish(event)

    def consume(self, consumer: str, types: Sequence[str], handler: Handler, stop: threading.Event) -> None:
        conn = self._pika.BlockingConnection(self._params)
        ch = conn.channel()
        self._declare(ch)
        ch.queue_declare(f"{consumer}.dlq", durable=True, arguments={"x-queue-type": "quorum"})
        ch.queue_bind(f"{consumer}.dlq", DLX, routing_key=consumer)
        ch.queue_declare(
            consumer,
            durable=True,
            arguments={
                "x-queue-type": "quorum",
                "x-delivery-limit": MAX_ATTEMPTS - 1,  # redelivery count; total = MAX_ATTEMPTS
                "x-dead-letter-exchange": DLX,
                "x-dead-letter-routing-key": consumer,
                "x-single-active-consumer": True,
            },
        )
        for t in types:
            ch.queue_bind(consumer, EXCHANGE, routing_key=t)
        ch.basic_qos(prefetch_count=1)
        try:
            for method, props, body in ch.consume(queue=consumer, inactivity_timeout=0.5, auto_ack=False):
                if stop.is_set():
                    break
                if method is None or method.delivery_tag is None or body is None:
                    continue
                headers = (props.headers or {}) if props else {}
                attempt = int(headers.get("x-delivery-count", 0)) + 1
                outcome = handler(body, attempt)
                if outcome in (Outcome.PROCESSED, Outcome.DUPLICATE):
                    ch.basic_ack(method.delivery_tag)
                elif outcome is Outcome.RETRY:
                    ch.basic_nack(method.delivery_tag, requeue=True)
                else:
                    ch.basic_nack(method.delivery_tag, requeue=False)  # → DLX → <consumer>.dlq
        finally:
            with contextlib.suppress(self._pika.exceptions.AMQPError, OSError):
                ch.cancel()
            if conn.is_open:
                with contextlib.suppress(self._pika.exceptions.AMQPError, OSError):
                    conn.close()

    def close(self) -> None:
        with self._lock:
            self._close_publisher()


def start_consumer(
    bus: Bus,
    consumer: str,
    types: Sequence[str],
    handler: Handler,
    stop: threading.Event,
    reconnect_delay: float = 5.0,
) -> threading.Thread:
    """Run the consumer on a background thread; on connection failure log (without message content) and retry after
    `reconnect_delay` seconds."""

    def loop() -> None:
        while not stop.is_set():
            try:
                bus.consume(consumer, types, handler, stop)
            except Exception as exc:  # noqa: BLE001
                LOG.warning("consumer %s lost the bus connection: %s", consumer, type(exc).__name__)
                stop.wait(reconnect_delay)

    thread = threading.Thread(target=loop, name=f"consumer-{consumer}", daemon=True)
    thread.start()
    return thread
