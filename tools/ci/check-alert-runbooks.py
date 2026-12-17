#!/usr/bin/env python3
"""OBS-07 CI check: verify every Prometheus alert has a runbook_url pointing to an existing file."""

from __future__ import annotations

import pathlib
import re
import sys

REPO_ROOT = pathlib.Path(__file__).resolve().parents[2]
RUNBOOKS_DIR = REPO_ROOT / "docs" / "04-devops" / "runbooks"
DEFAULT_SCAN_DIRS = [
    REPO_ROOT / "docs" / "04-devops" / "observability",
]

ALERT_RE = re.compile(r"^\s*-\s*alert:\s*(\S+)\s*$")
RUNBOOK_RE = re.compile(r"^\s*runbook_url:\s*(\S+)\s*$")
RUNBOOK_PATH_RE = re.compile(r"docs/04-devops/runbooks/([A-Za-z0-9._-]+\.md)")


def check_file(path: pathlib.Path) -> tuple[int, list[str]]:
    errors: list[str] = []
    lines = path.read_text(encoding="utf-8").splitlines()
    alerts: list[tuple[str, int, str | None]] = []
    current_alert: str | None = None
    current_line = 0
    current_url: str | None = None

    for idx, line in enumerate(lines, start=1):
        m_alert = ALERT_RE.match(line)
        if m_alert:
            if current_alert is not None:
                alerts.append((current_alert, current_line, current_url))
            current_alert = m_alert.group(1)
            current_line = idx
            current_url = None
            continue
        if current_alert is not None:
            m_rb = RUNBOOK_RE.match(line)
            if m_rb:
                current_url = m_rb.group(1).strip("'\"")

    if current_alert is not None:
        alerts.append((current_alert, current_line, current_url))

    for name, lineno, url in alerts:
        if not url:
            errors.append(f"{path}:{lineno}: alert '{name}' is missing annotations.runbook_url")
            continue
        m_path = RUNBOOK_PATH_RE.search(url)
        if not m_path:
            errors.append(
                f"{path}:{lineno}: alert '{name}' runbook_url '{url}' does not reference docs/04-devops/runbooks/<file>.md"
            )
            continue
        target = RUNBOOKS_DIR / m_path.group(1)
        if not target.is_file():
            errors.append(
                f"{path}:{lineno}: alert '{name}' runbook file does not exist: {target.relative_to(REPO_ROOT)}"
            )
    return len(alerts), errors


def main(argv: list[str]) -> int:
    scan_paths = [pathlib.Path(a) for a in argv] if argv else DEFAULT_SCAN_DIRS
    total_alerts = 0
    all_errors: list[str] = []

    if not (RUNBOOKS_DIR / "VMDown.md").is_file():
        all_errors.append("Missing mandatory runbook: docs/04-devops/runbooks/VMDown.md")

    for base in scan_paths:
        if not base.exists():
            continue
        files = [base] if base.is_file() else sorted(base.rglob("*.yaml")) + sorted(base.rglob("*.yml"))
        for f in files:
            if f.name.endswith("_test.yaml") or f.name.endswith("_test.yml"):
                continue
            count, errs = check_file(f)
            total_alerts += count
            all_errors.extend(errs)

    if all_errors:
        for e in all_errors:
            print(f"ERROR: {e}", file=sys.stderr)
        return 1

    print(f"OK: {total_alerts} alert rule(s) verified; VMDown.md and all runbook_url targets exist.")
    return 0


if __name__ == "__main__":
    raise SystemExit(main(sys.argv[1:]))
