#!/usr/bin/env python3
"""OBS-07 CI check: every Prometheus alert has a runbook in docs/04-devops/runbooks/.

Usage: check-alert-runbooks.py --root <dir-or-file> [--root <dir-or-file> ...]

Each root is scanned recursively for *.yaml / *.yml (promtool unit tests `*_test.yaml` and Helm `templates/`
directories are skipped). A root that does not exist is an error, never a silent skip, so a missing checkout of
shp-gitops fails CI. Alert groups are found in plain rule files (`groups[].rules[]`), PrometheusRule objects
(`spec.groups[].rules[]`) and Helm values that embed rule groups (any nested mapping with a `groups` list of
`rules`). Every alert must carry `annotations.runbook_url` that ends with `docs/04-devops/runbooks/<file>.md`
(a repository-relative path or a GitHub URL) and that file must exist in this repository. `VMDown.md` is
mandatory: the external probe (external-probe.yml) has no Prometheus rule but points to it.
"""

from __future__ import annotations

import argparse
import pathlib
import re
import sys
from collections.abc import Iterator

import yaml

REPO_ROOT = pathlib.Path(__file__).resolve().parents[2]
RUNBOOKS_DIR = REPO_ROOT / "docs" / "04-devops" / "runbooks"
MANDATORY_RUNBOOKS = ("VMDown.md",)
RUNBOOK_URL_RE = re.compile(r"(?:^|/)docs/04-devops/runbooks/([A-Za-z0-9._-]+\.md)$")


def iter_rule_groups(node: object) -> Iterator[list]:
    """Yield every `groups` list (of mappings with a `rules` list) anywhere in a YAML document."""
    if isinstance(node, dict):
        groups = node.get("groups")
        if isinstance(groups, list) and any(isinstance(g, dict) and isinstance(g.get("rules"), list) for g in groups):
            yield groups
        for value in node.values():
            yield from iter_rule_groups(value)
    elif isinstance(node, list):
        for value in node:
            yield from iter_rule_groups(value)


def iter_alert_rules(doc: object) -> Iterator[dict]:
    for groups in iter_rule_groups(doc):
        for group in groups:
            if not isinstance(group, dict):
                continue
            for rule in group.get("rules") or []:
                if isinstance(rule, dict) and "alert" in rule:
                    yield rule


def yaml_files(root: pathlib.Path) -> list[pathlib.Path]:
    if root.is_file():
        return [root]
    files = sorted({*root.rglob("*.yaml"), *root.rglob("*.yml")})
    return [
        f
        for f in files
        if not f.name.endswith(("_test.yaml", "_test.yml"))
        and "templates" not in f.relative_to(root).parts
        and ".git" not in f.relative_to(root).parts
    ]


def check_file(path: pathlib.Path) -> tuple[int, list[str]]:
    errors: list[str] = []
    count = 0
    try:
        docs = list(yaml.safe_load_all(path.read_text(encoding="utf-8")))
    except yaml.YAMLError as exc:
        return 0, [f"{path}: invalid YAML: {exc}"]

    for doc in docs:
        for rule in iter_alert_rules(doc):
            count += 1
            name = str(rule.get("alert") or "<unnamed>")
            annotations = rule.get("annotations")
            url = annotations.get("runbook_url") if isinstance(annotations, dict) else None
            if not isinstance(url, str) or not url.strip():
                errors.append(f"{path}: alert '{name}' is missing annotations.runbook_url")
                continue
            match = RUNBOOK_URL_RE.search(url.strip())
            if not match:
                errors.append(
                    f"{path}: alert '{name}' runbook_url '{url}' does not end with docs/04-devops/runbooks/<file>.md"
                )
                continue
            target = RUNBOOKS_DIR / match.group(1)
            if not target.is_file():
                errors.append(f"{path}: alert '{name}' runbook does not exist: {target.relative_to(REPO_ROOT)}")
            elif not target.read_text(encoding="utf-8").strip():
                errors.append(f"{path}: alert '{name}' runbook is empty: {target.relative_to(REPO_ROOT)}")
    return count, errors


def main(argv: list[str]) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument(
        "--root",
        action="append",
        required=True,
        type=pathlib.Path,
        help="directory or file with alert rules; repeat for several roots; a missing root is an error",
    )
    args = parser.parse_args(argv)

    errors: list[str] = []
    for name in MANDATORY_RUNBOOKS:
        mandatory = RUNBOOKS_DIR / name
        if not mandatory.is_file() or not mandatory.read_text(encoding="utf-8").strip():
            errors.append(f"missing or empty mandatory runbook: docs/04-devops/runbooks/{name}")

    total = 0
    for root in args.root:
        if not root.exists():
            errors.append(f"root does not exist: {root}")
            continue
        root_count = 0
        for path in yaml_files(root):
            count, file_errors = check_file(path)
            root_count += count
            errors.extend(file_errors)
        print(f"{root}: {root_count} alert rule(s)")
        total += root_count

    if errors:
        for error in errors:
            print(f"ERROR: {error}", file=sys.stderr)
        return 1
    print(f"OK: {total} alert rule(s) have an existing runbook; mandatory runbooks present.")
    return 0


if __name__ == "__main__":
    raise SystemExit(main(sys.argv[1:]))
