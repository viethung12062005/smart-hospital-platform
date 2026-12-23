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
config=""
args=("$@")
for i in "${!args[@]}"; do
  if [[ "${args[$i]}" == "--config" ]]; then config="${args[$((i + 1))]}"; fi
done
[[ -n "$config" ]] || { echo "no --config: the token would stay in the home directory" >&2; exit 1; }
if [[ "$1 $2" != "config credentials" && ! -f "$config" ]]; then echo "not logged in" >&2; exit 1; fi
case "$1 $2" in
  "config credentials") printf '%s' "${KC_CLI_PASSWORD:-}" > "$FAKE_DIR/password"; echo token > "$config" ;;
  "get clients") echo "$FAKE_CLIENTS" ;;
  "get client-scopes") echo '[{"id": "scope-id", "name": "call-clinical"}]' ;;
  "get client-policies/policies") cat "$FAKE_DIR/policies.json" ;;
  "update client-policies/policies") cat > "$FAKE_DIR/updated.json" ;;
  get*) echo '[]' ;;
esac
"""

# Stands for `kubectl exec ... --`: it logs and runs the command it is given.
FAKE_PREFIX = """#!/usr/bin/env bash
printf '%s\\n' "$*" >> "$FAKE_DIR/prefix_argv"
exec "$@"
"""


def generated_policy() -> dict[str, Any]:
    policies = realm.build("prod")["clientPolicies"]["policies"]
    return next(p for p in policies if p["name"] == POLICY)


def start(
    tmp_path: Path,
    policies: list[dict[str, Any]],
    *args: str,
    prefix: str | None = None,  # default: FAKE_PREFIX; "" for a one-word KCADM_CMD
    clients: str = '[{"id": "ml-id"}]',
) -> subprocess.CompletedProcess[str]:
    fake = tmp_path / "kcadm.sh"
    fake.write_text(FAKE_KCADM, encoding="utf-8")
    fake.chmod(0o755)
    if prefix is None:
        wrapper = tmp_path / "in-pod"
        wrapper.write_text(FAKE_PREFIX, encoding="utf-8")
        wrapper.chmod(0o755)
        prefix = f"{wrapper} "
    (tmp_path / "policies.json").write_text(json.dumps({"policies": policies}))
    (tmp_path / "config").mkdir()
    env = {
        **os.environ,
        "FAKE_DIR": str(tmp_path),
        "FAKE_CLIENTS": clients,
        "KCADM_CMD": f"{prefix}{fake}",
        "KCADM_CONFIG_DIR": str(tmp_path / "config"),
        "KEYCLOAK_ADMIN_PASSWORD": PASSWORD,
    }
    return subprocess.run(
        ["bash", str(SCRIPT), *args], env=env, capture_output=True, text=True
    )


def run(
    tmp_path: Path,
    policies: list[dict[str, Any]],
    *args: str,
    prefix: str | None = None,
) -> dict[str, Any] | None:
    result = start(tmp_path, policies, *args, prefix=prefix)
    assert result.returncode == 0, result.stderr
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


def test_a_one_word_kcadm_command_works(tmp_path: Path) -> None:
    assert run(tmp_path, [], prefix="") == {"policies": [generated_policy()]}
    assert (tmp_path / "password").read_text() == PASSWORD


@pytest.mark.parametrize("prefix", ["", None])
def test_a_dry_run_changes_nothing_and_leaves_no_token(
    tmp_path: Path, prefix: str | None
) -> None:
    assert run(tmp_path, [], "--dry-run", prefix=prefix) is None
    calls = (tmp_path / "argv").read_text().splitlines()
    assert calls[0].startswith("config credentials ")
    assert all(c.startswith(("get ", "get-roles ")) for c in calls[1:])
    assert list((tmp_path / "config").iterdir()) == []


@pytest.mark.parametrize("clients, code", [('[{"id": "ml-id"}]', 0), ("[]", 1)])
def test_the_token_file_is_removed_after_success_and_after_failure(
    tmp_path: Path, clients: str, code: int
) -> None:
    assert start(tmp_path, [], clients=clients).returncode == code
    assert (tmp_path / "password").exists()  # it did log in
    assert list((tmp_path / "config").iterdir()) == []
    # The file is in the pod, so rm must go through the prefix, for the path kcadm logged in with.
    login = (tmp_path / "argv").read_text().splitlines()[0]
    config = login.split("--config ")[1]
    in_pod = (tmp_path / "prefix_argv").read_text().splitlines()
    assert in_pod[-1] == f"rm -f {config}"
