"""Guard: ai-service must build every audit event with audit.to_event, never events.create(..., EVENT_TYPE, ...).

events.create() takes a fresh envelope id, while the audit record carries its own eventId; the audit service rejects a
record whose envelope id differs from it (US-047 / AUD-01).
"""

import ast
from pathlib import Path

SRC = Path(__file__).resolve().parents[1] / "src" / "shp_ai"
AUDIT_LITERAL = "shp.audit.recorded.v1"


def _is_audit_type(node: ast.expr) -> bool:
    if isinstance(node, ast.Constant):
        return node.value == AUDIT_LITERAL
    return (
        isinstance(node, ast.Attribute)
        and node.attr == "EVENT_TYPE"
        and isinstance(node.value, ast.Name)
        and node.value.id == "audit"
    )


def test_no_events_create_with_audit_type() -> None:
    offenders = []
    for path in sorted(SRC.rglob("*.py")):
        for node in ast.walk(ast.parse(path.read_text(encoding="utf-8"), str(path))):
            if not isinstance(node, ast.Call) or not isinstance(node.func, ast.Attribute):
                continue
            if (
                node.func.attr != "create"
                or not isinstance(node.func.value, ast.Name)
                or node.func.value.id != "events"
            ):
                continue
            args = [*node.args, *(kw.value for kw in node.keywords)]
            if any(_is_audit_type(a) for a in args):
                offenders.append(f"{path.relative_to(SRC.parent)}:{node.lineno}")
    assert offenders == [], f"build audit events with audit.to_event, not events.create: {offenders}"
