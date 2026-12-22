"""Runs grant-ml-clinical.sh against a fake kcadm: no Keycloak and no network."""

import importlib.util
import json
import os
import subprocess
from pathlib import Path
from typing import Any

import pytest

_spec = importlib.util.spec_from_file_location(
    "realm", Path(__file__).with_name("realm.py")
)
assert _spec is not None and _spec.loader is not None
realm = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(realm)

SCRIPT = Path(__file__).with_name("grant-ml-clinical.sh")
POLICY = "shp-reject-call-clinical-plus-call-scheduling"
PASSWORD = "fake admin 'password' $1"

FAKE_KCADM = """#!/usr/bin/env bash
printf '%s\\n' "$*" >> "$FAKE_DIR/argv"
case "$1 $2" in
  "config credentials") printf '%s' "${KC_CLI_PASSWORD:-}" > "$FAKE_DIR/password" ;;
  "get clients") echo '[{"id": "ml-id"}]' ;;
  "get client-scopes") echo '[{"id": "scope-id", "name": "call-clinical"}]' ;;
  "get client-policies/policies") cat "$FAKE_DIR/policies.json" ;;
  "update client-policies/policies") cat > "$FAKE_DIR/updated.json" ;;
  get*) echo '[]' ;;
esac
"""


def generated_policy() -> dict[str, Any]:
    policies = realm.build("prod")["clientPolicies"]["policies"]
    return next(p for p in policies if p["name"] == POLICY)


def run(tmp_path: Path, policies: list[dict[str, Any]]) -> dict[str, Any] | None:
    fake = tmp_path / "kcadm.sh"
    fake.write_text(FAKE_KCADM, encoding="utf-8")
    fake.chmod(0o755)
    (tmp_path / "policies.json").write_text(json.dumps({"policies": policies}))
    env = {
        **os.environ,
        "FAKE_DIR": str(tmp_path),
        "KCADM_CMD": f"env {fake}",  # a prefix command, as with `kubectl exec ... -- kcadm.sh`
        "KEYCLOAK_ADMIN_PASSWORD": PASSWORD,
    }
    subprocess.run(["bash", str(SCRIPT)], env=env, check=True, capture_output=True)
    updated = tmp_path / "updated.json"
    return json.loads(updated.read_text()) if updated.exists() else None


def test_the_password_reaches_kcadm_without_a_terminal_and_not_in_its_arguments(
    tmp_path: Path,
) -> None:
    run(tmp_path, [])
    assert (tmp_path / "password").read_text() == PASSWORD
    assert PASSWORD not in (tmp_path / "argv").read_text()


@pytest.mark.parametrize("broken_first", [False, True])
def test_the_live_policy_becomes_the_generated_one(
    tmp_path: Path, broken_first: bool
) -> None:
    other = {"name": "other"}
    broken = json.loads(
        json.dumps(generated_policy()).replace("grant_types", "grant-types")
    )
    updated = run(tmp_path, [other, broken] if broken_first else [other])
    assert updated == {"policies": [other, generated_policy()]}


def test_a_correct_policy_is_left_alone(tmp_path: Path) -> None:
    live = {**generated_policy(), "description": "set by Keycloak"}
    assert run(tmp_path, [live]) is None
