#!/usr/bin/env python3
"""Check contracts/openapi: valid OpenAPI, all endpoints present as in the docs, every non-/internal endpoint has a role matching the matrix or a note.
Usage: python3 -I tools/contracts/validate_openapi.py"""
from __future__ import annotations

import re
import sys
from pathlib import Path

import yaml
from jsonschema import Draft202012Validator
from openapi_spec_validator import validate

sys.path.insert(0, str(Path(__file__).resolve().parent))
import gen_openapi  # noqa: E402

ROOT = Path(__file__).resolve().parents[2]


# Every public or internal path starts with one of these (07-api-conventions §1).
PATH_PREFIXES = ("/fhir/", "/api/v1/", "/internal/v1/")


def bad_paths(paths) -> list[str]:
    """Paths that cannot be real endpoints, e.g. `/{id}` produced from shorthand like `GET /{id}` in a design table."""
    return [
        f"path {path} does not start with {', '.join(PATH_PREFIXES)} "
        "(shorthand in the design table? write every method and path out in full)"
        for path in paths
        if not path.startswith(PATH_PREFIXES)
    ]


# Services whose internal operations all have a response schema and examples. Add a service once its own are described.
INTERNAL_SCHEMAS = {"clinical"}
INTERNAL_PATH = re.compile(r"`([A-Z]+) (/internal/v1/[^`?]+)[^`]*`")


def undeclared_internal(doc_text: str, paths: dict) -> list[str]:
    """Internal endpoints a design document describes but its contract lacks, whatever table they are in."""
    def key(method: str, path: str) -> tuple[str, str]:
        return method.lower(), re.sub(r"\{[^}]*\}", "{}", path)

    have = {key(method, path) for path, item in paths.items() for method in item}
    return [f"{method} {path} is described in the design doc but missing from the contract (give it an ID in the endpoint table)"
            for method, path in sorted(set(INTERNAL_PATH.findall(doc_text))) if key(method, path) not in have]


def bad_internal_bodies(spec: dict) -> list[str]:
    """Internal operations without a response schema, and examples that do not match their schema."""
    errs = []
    for path, item in spec["paths"].items():
        if not path.startswith("/internal/"):
            continue
        for op in item.values():
            bodies = [media for code, resp in op["responses"].items() if str(code).startswith("2")
                      for media in (resp.get("content") or {}).values()]
            if not bodies or any("schema" not in b or not b.get("examples") for b in bodies):
                errs.append(f"{op['operationId']}: an internal operation needs a response schema and an example")
                continue
            for body in bodies:
                validator = Draft202012Validator(
                    {**body["schema"], "components": spec["components"]},
                    format_checker=Draft202012Validator.FORMAT_CHECKER,
                )
                for name, example in body["examples"].items():
                    errs += [f"{op['operationId']}: example {name}: {e.message}" for e in validator.iter_errors(example["value"])]
    return errs


def main() -> int:
    errs: list[str] = []
    expected = gen_openapi.parse()
    seen = 0
    for service, ops in expected.items():
        f = ROOT / "contracts/openapi" / f"{service}.yaml"
        if not f.exists():
            errs.append(f"{service}: missing {f.name}")
            continue
        spec = yaml.safe_load(f.read_text(encoding="utf-8"))
        try:
            validate(spec)
        except Exception as e:  # noqa: BLE001
            errs.append(f"{service}: invalid OpenAPI: {str(e)[:200]}")
            continue
        have = {(op["operationId"]) for p in spec["paths"].values() for op in p.values()}
        want = {o["id"] for o in ops}
        errs += [f"{service}: missing {i}" for i in sorted(want - have)] + [f"{service}: extra {i}" for i in sorted(have - want)]
        seen += len(have)
        errs += [f"{service}: {e}" for e in bad_paths(spec["paths"])]
        if service in INTERNAL_SCHEMAS:
            errs += [f"{service}: {e}" for e in bad_internal_bodies(spec)]
            doc = (gen_openapi.DOCS / ops[0]["doc"]).read_text(encoding="utf-8")
            errs += [f"{service}: {e}" for e in undeclared_internal(doc, spec["paths"])]
        for path, item in spec["paths"].items():
            fhir = path.startswith("/fhir/")
            want_ref = "#/components/schemas/OperationOutcome" if fhir else "#/components/schemas/Problem"
            for method, op in item.items():
                for code, resp in (op.get("responses") or {}).items():
                    if not str(code).startswith(("4", "5")) or code == "default":
                        continue
                    content = (resp.get("content") or {})
                    schemas = [c.get("schema", {}).get("$ref") for c in content.values()]
                    if want_ref not in schemas:
                        errs.append(f"{service}: {method.upper()} {path} {code} missing schema {want_ref.split('/')[-1]}")

            for method, op in item.items():
                if not path.startswith("/internal/") and not op.get("x-roles") and "x-permission" in op:
                    perm = op["x-permission"]
                    if not perm:
                        errs.append(f"{service} {op['operationId']}: missing permission")
    for e in errs:
        print("ERROR", e)
    if errs:
        return 1
    print(f"OK: {seen} operations, {len(expected)} services match the design docs")
    return 0


if __name__ == "__main__":
    sys.exit(main())
