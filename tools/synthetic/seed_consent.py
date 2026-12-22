"""Idempotent synthetic demo consent seeder (AC-CS.1, C32/C33).

Records AI-processing consent version 1 for an explicit manifest of synthetic demo patients ONLY,
visibly marked via ``termsVersion`` (must start with ``synthetic-seed-``). Calls the public clinical
API (C32/C33) with each demo patient's own bearer token so authorization, ``Consent:update`` audit
records, and ``shp.clinical.consent-changed.v1`` (E13) events are all produced through the real
service path.

Safety invariants:
- Never enumerates patients from the database or API; only explicit manifest entries are touched.
- Requires ``syntheticSeed: true`` and ``termsVersion`` starting with ``synthetic-seed-``.
- Requires at least one synthetic demo patient with ``grant: false`` so at least one demo patient
  remains without consent.
- Idempotent: checks C32 first and sends ``If-Match: W/"0"``; existing records (version >= 1) are
  never overwritten or re-granted.
- Must be run AFTER clinical is deployed and BEFORE ai and ml switch to consent enforcement.
"""

from __future__ import annotations

import argparse
import json
import os
import sys
import uuid
from collections.abc import Callable, Mapping
from dataclasses import dataclass
from pathlib import Path
from typing import Any
from urllib import error, parse, request

SYNTHETIC_TERMS_PREFIX = "synthetic-seed-"
DEFAULT_TERMS_VERSION = "synthetic-seed-v1"
PURPOSE_AI = "ai-processing"


class SeedConsentError(Exception):
    """Configuration or API error during synthetic consent seeding."""


@dataclass(frozen=True)
class PatientSpec:
    patient_id: str
    grant: bool
    token_env: str | None = None


@dataclass(frozen=True)
class Manifest:
    terms_version: str
    patients: tuple[PatientSpec, ...]


@dataclass(frozen=True)
class HttpResult:
    status: int
    body: Any


HttpFn = Callable[[str, str, str, Mapping[str, str] | None, Any], HttpResult]


def validate_base_url(base_url: str, *, allow_http: bool = False) -> str:
    parsed = parse.urlparse(base_url)
    if parsed.scheme not in ("http", "https") or not parsed.netloc:
        raise SeedConsentError(f"Invalid --base-url: {base_url!r}")
    if parsed.scheme == "http" and not allow_http:
        host = (parsed.hostname or "").lower()
        if host not in ("localhost", "127.0.0.1", "::1"):
            raise SeedConsentError(
                "Refusing plain HTTP for a non-local --base-url; use HTTPS or pass --allow-http."
            )
    return base_url.rstrip("/")


def load_manifest(path: Path) -> Manifest:
    try:
        raw = json.loads(path.read_text(encoding="utf-8"))
    except (OSError, ValueError) as exc:
        raise SeedConsentError(f"Cannot read manifest {path}: {exc}") from exc
    return parse_manifest(raw)


def parse_manifest(raw: Any) -> Manifest:
    if not isinstance(raw, dict):
        raise SeedConsentError("Manifest must be a JSON object.")
    if raw.get("syntheticSeed") is not True:
        raise SeedConsentError(
            'Manifest must explicitly set "syntheticSeed": true to prevent accidental use on real patients.'
        )
    terms = str(raw.get("termsVersion") or DEFAULT_TERMS_VERSION).strip()
    if not terms.startswith(SYNTHETIC_TERMS_PREFIX) or len(terms) > 64:
        raise SeedConsentError(
            f'termsVersion must start with "{SYNTHETIC_TERMS_PREFIX}" and be <= 64 chars (got {terms!r}).'
        )
    entries = raw.get("patients")
    if not isinstance(entries, list) or not entries:
        raise SeedConsentError('Manifest "patients" must be a non-empty list.')

    specs: list[PatientSpec] = []
    seen: set[str] = set()
    for idx, entry in enumerate(entries):
        if not isinstance(entry, dict):
            raise SeedConsentError(f"patients[{idx}] must be an object.")
        pid = str(entry.get("patientId") or "").strip()
        try:
            uuid.UUID(pid)
        except ValueError as exc:
            raise SeedConsentError(
                f"patients[{idx}].patientId must be a valid UUID (got {pid!r})."
            ) from exc
        if pid in seen:
            raise SeedConsentError(f"Duplicate patientId in manifest: {pid}")
        seen.add(pid)
        grant = entry.get("grant")
        if not isinstance(grant, bool):
            raise SeedConsentError(f"patients[{idx}].grant must be a boolean.")
        token_env = entry.get("tokenEnv")
        if token_env is not None and (
            not isinstance(token_env, str) or not token_env.strip()
        ):
            raise SeedConsentError(
                f"patients[{idx}].tokenEnv must be a non-empty env var name."
            )
        if grant and not token_env:
            raise SeedConsentError(
                f"patients[{idx}] has grant=true and must specify tokenEnv."
            )
        specs.append(
            PatientSpec(
                patient_id=pid,
                grant=grant,
                token_env=token_env.strip() if token_env else None,
            )
        )

    if not any(s.grant for s in specs):
        raise SeedConsentError(
            "Manifest must include at least one synthetic patient with grant=true."
        )
    if not any(not s.grant for s in specs):
        raise SeedConsentError(
            "Manifest must keep at least one synthetic patient with grant=false (without consent)."
        )
    return Manifest(terms_version=terms, patients=tuple(specs))


def _urllib_http(
    method: str,
    url: str,
    token: str,
    extra_headers: Mapping[str, str] | None = None,
    body: Any = None,
) -> HttpResult:
    headers = {
        "Accept": "application/json",
        "Authorization": f"Bearer {token}",
    }
    if extra_headers:
        headers.update(extra_headers)
    data: bytes | None = None
    if body is not None:
        headers["Content-Type"] = "application/json"
        data = json.dumps(body).encode("utf-8")
    req = request.Request(url, data=data, headers=headers, method=method)
    try:
        with request.urlopen(req, timeout=30.0) as resp:
            raw = resp.read()
            parsed = json.loads(raw.decode("utf-8")) if raw else None
            return HttpResult(status=resp.status, body=parsed)
    except error.HTTPError as exc:
        raw = exc.read()
        try:
            parsed = json.loads(raw.decode("utf-8")) if raw else None
        except ValueError:
            parsed = raw.decode("utf-8", "replace")
        return HttpResult(status=exc.code, body=parsed)
    except error.URLError as exc:
        raise SeedConsentError(f"HTTP {method} {url} failed: {exc.reason}") from exc


def seed_consents(
    manifest: Manifest,
    base_url: str,
    env: Mapping[str, str],
    *,
    dry_run: bool = False,
    http: HttpFn = _urllib_http,
) -> dict[str, str]:
    """Run idempotent consent seeding; returns {patientId: outcome}."""
    outcomes: dict[str, str] = {}
    for spec in manifest.patients:
        url = f"{base_url}/api/v1/clinical/patients/{spec.patient_id}/consents"
        token = env.get(spec.token_env, "").strip() if spec.token_env else ""
        if not spec.grant:
            if token:
                res = http("GET", f"{url}?purpose={PURPOSE_AI}", token, None, None)
                if res.status != 200 or not isinstance(res.body, dict):
                    raise SeedConsentError(
                        f"GET {url} for excluded patient {spec.patient_id} returned HTTP {res.status}"
                    )
                cur = (res.body.get("current") or {}).get(PURPOSE_AI)
                outcomes[spec.patient_id] = (
                    "kept-without-consent"
                    if cur is None
                    else "excluded-already-has-record"
                )
            else:
                outcomes[spec.patient_id] = "excluded-no-grant"
            continue

        if not token:
            raise SeedConsentError(
                f"Missing bearer token in env var {spec.token_env} for synthetic patient {spec.patient_id}"
            )
        get_res = http("GET", f"{url}?purpose={PURPOSE_AI}", token, None, None)
        if get_res.status != 200 or not isinstance(get_res.body, dict):
            raise SeedConsentError(
                f"GET {url} for patient {spec.patient_id} returned HTTP {get_res.status}"
            )
        cur = (get_res.body.get("current") or {}).get(PURPOSE_AI)
        if cur is not None:
            outcomes[spec.patient_id] = "already-recorded"
            continue
        if dry_run:
            outcomes[spec.patient_id] = "would-grant"
            continue

        post_res = http(
            "POST",
            url,
            token,
            {"If-Match": 'W/"0"'},
            {
                "purpose": PURPOSE_AI,
                "status": "granted",
                "termsVersion": manifest.terms_version,
            },
        )
        if post_res.status == 201:
            outcomes[spec.patient_id] = "granted"
        elif post_res.status == 412:
            outcomes[spec.patient_id] = "already-recorded"
        else:
            raise SeedConsentError(
                f"POST {url} for patient {spec.patient_id} returned HTTP {post_res.status}"
            )
    return outcomes


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(
        description="Idempotently seed AI-processing consent v1 for synthetic demo patients only."
    )
    parser.add_argument(
        "--base-url",
        required=True,
        help="Gateway or clinical API base URL (HTTPS in clusters).",
    )
    parser.add_argument(
        "--manifest",
        required=True,
        type=Path,
        help="Path to synthetic demo consent manifest JSON.",
    )
    parser.add_argument(
        "--dry-run",
        action="store_true",
        help="Inspect current state without posting consents.",
    )
    parser.add_argument(
        "--allow-http",
        action="store_true",
        help="Allow plain HTTP for non-localhost URLs.",
    )
    args = parser.parse_args(argv)

    try:
        base_url = validate_base_url(args.base_url, allow_http=args.allow_http)
        manifest = load_manifest(args.manifest)
        outcomes = seed_consents(manifest, base_url, os.environ, dry_run=args.dry_run)
    except SeedConsentError as exc:
        print(f"ERROR: {exc}", file=sys.stderr)
        return 2

    for pid, outcome in outcomes.items():
        print(f"{pid}: {outcome}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
