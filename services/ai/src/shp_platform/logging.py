"""One-line JSON logs with trace context and PII masking (NFR-O4, NFR-SEC13)."""

import json
import logging
from datetime import UTC, datetime

from opentelemetry import trace

from .pii import mask_pii


class PiiMaskingFormatter(logging.Formatter):
    """Format the interpolated message and exception with the same PII filter."""

    def __init__(self, service: str = "unknown") -> None:
        super().__init__()
        self.service = service

    def format(self, record: logging.LogRecord) -> str:
        context = trace.get_current_span().get_span_context()
        fields = {
            "timestamp": datetime.fromtimestamp(record.created, UTC).isoformat(),
            "level": record.levelname,
            "service": self.service,
            "logger": record.name,
            "message": mask_pii(record.getMessage()),
            "traceId": f"{context.trace_id:032x}" if context.is_valid else "",
            "spanId": f"{context.span_id:016x}" if context.is_valid else "",
        }
        # Grafana Loki derivedFields still extracts this spelling.
        fields["trace_id"] = fields["traceId"]
        if record.exc_info:
            fields["stackTrace"] = mask_pii(self.formatException(record.exc_info))
        if record.stack_info:
            fields["stackTrace"] = fields.get("stackTrace", "") + mask_pii(record.stack_info)
        # ensure_ascii=False keeps the text readable, but U+2028 and U+2029 would still break a line for readers that
        # use str.splitlines(); JSON allows them escaped, so the record stays one line and decodes to the same text.
        line = json.dumps(fields, ensure_ascii=False)
        return line.replace("\u2028", "\\u2028").replace("\u2029", "\\u2029")


def configure_logging(level: int = logging.INFO, *, service: str = "unknown") -> None:
    """Route application and uvicorn logs through the same formatter."""
    handler = logging.StreamHandler()
    handler.setFormatter(PiiMaskingFormatter(service))
    root = logging.getLogger()
    root.handlers = [handler]
    root.setLevel(level)
    for name in ("uvicorn", "uvicorn.error", "uvicorn.access"):
        logger = logging.getLogger(name)
        logger.handlers = []
        logger.propagate = True
