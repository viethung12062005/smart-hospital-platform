"""Self-test for the validators: a bad matrix must be caught. Run: python3 -I -m unittest discover -s tools/contracts -p 'test_*.py'"""
import copy
import sys
import unittest
from pathlib import Path

import yaml

sys.path.insert(0, str(Path(__file__).resolve().parent))
import validate_authz

DOC = yaml.safe_load((Path(__file__).resolve().parents[2] / "contracts/authz/matrix.yaml").read_text(encoding="utf-8"))


def mutated(rule: dict | None = None, drop: str | None = None) -> list[str]:
    d = copy.deepcopy(DOC)
    if drop:
        d["rules"] = [r for r in d["rules"] if r["id"] != drop]
    if rule:
        d["rules"].append(rule)
    return validate_authz.validate(d)


class AuthzMatrix(unittest.TestCase):
    def test_current_matrix_is_valid(self):
        self.assertEqual(validate_authz.validate(DOC), [])

    def test_admin_cannot_read_clinical_data(self):
        self.assertTrue(any("clinical" in e for e in mutated({"id": "X", "resource": "Patient", "action": "read", "role": "admin", "when": []})))

    def test_dpo_limited_to_audit(self):
        self.assertTrue(any("dpo" in e for e in mutated({"id": "X", "resource": "Slot", "action": "read", "role": "dpo", "when": []})))

    def test_audit_read_patient_is_dpo_only(self):
        for role in set(DOC["roles"]) - {"dpo"}:
            with self.subTest(role=role):
                rule = {"id": "X", "resource": "Audit", "action": "read-patient", "role": role, "when": []}
                self.assertIn("X: Audit/read-patient is only for dpo", mutated(rule))

    def test_audit_read_patient_requires_a_grant(self):
        self.assertIn("(Audit,read-patient): no rule and not in denyAll", mutated(drop="AUDIT-READ-PATIENT-DPO"))

        doc = copy.deepcopy(DOC)
        doc["rules"] = [rule for rule in doc["rules"] if rule["id"] != "AUDIT-READ-PATIENT-DPO"]
        doc["denyAll"].append({"resource": "Audit", "action": "read-patient"})
        self.assertIn("Audit/read-patient must grant dpo access", validate_authz.validate(doc))

    def test_audit_delete_is_forbidden(self):
        self.assertTrue(any("denyAll" in e for e in mutated({"id": "X", "resource": "Audit", "action": "delete", "role": "dpo", "when": []})))

    def test_unknown_predicate_and_duplicate_id(self):
        errs = mutated({"id": "PAT-READ-OWN", "resource": "Patient", "action": "read", "role": "patient", "when": ["nope"]})
        self.assertTrue(any("unknown predicate" in e for e in errs) and any("duplicate id" in e for e in errs))

    def test_missing_rule_for_declared_action_is_caught(self):
        self.assertTrue(any("(BreakGlass,start)" in e for e in mutated(drop="BG-START-DOC")))

    def test_breakglass_only_for_doctor(self):
        self.assertTrue(any("break-glass" in e for e in mutated({"id": "X", "resource": "Slot", "action": "read", "role": "nurse", "when": ["breakglass"]})))


if __name__ == "__main__":
    unittest.main()


class OpenApiPaths(unittest.TestCase):
    """ARC-06: a shorthand row in a design table must not turn into a fake endpoint such as `/{id}`."""

    def test_real_paths_pass(self):
        import validate_openapi

        ok = ["/fhir/Observation/{id}", "/api/v1/me/profiles", "/internal/v1/patients/{id}/contact"]
        self.assertEqual(validate_openapi.bad_paths(ok), [])

    def test_shorthand_path_is_reported(self):
        import validate_openapi

        errs = validate_openapi.bad_paths(["/fhir/Observation", "/{id}", "/Observation"])
        self.assertEqual(len(errs), 2)
        self.assertIn("/{id}", errs[0])

    def test_internal_endpoint_only_described_in_prose_is_reported(self):
        import validate_openapi

        doc = "| `GET /internal/v1/a/{id}/x` | `GET /internal/v1/b?patient={id}` (C9) | `POST /internal/v1/a/{id}/x` |"
        paths = {"/internal/v1/a/{key}/x": {"get": {}}, "/internal/v1/b": {"get": {}}}
        errs = validate_openapi.undeclared_internal(doc, paths)
        self.assertEqual(len(errs), 1)
        self.assertIn("POST /internal/v1/a/{id}/x", errs[0])

    def test_internal_operation_needs_a_schema_and_matching_examples(self):
        import validate_openapi

        def spec(content):
            responses = {"200": {"description": "Success", **({"content": {"application/json": content}} if content else {})}}
            return {"components": {"schemas": {"Band": {"type": "object", "required": ["ageBand"]}}},
                    "paths": {"/internal/v1/x": {"get": {"operationId": "C1", "responses": responses}}}}

        schema = {"$ref": "#/components/schemas/Band"}
        good = spec({"schema": schema, "examples": {"band": {"value": {"ageBand": "30-39"}}}})
        self.assertEqual(validate_openapi.bad_internal_bodies(good), [])
        wrong = spec({"schema": schema, "examples": {"band": {"value": {"band": "30-39"}}}})
        for bad in (spec(None), spec({"schema": schema}), wrong):
            self.assertEqual(len(validate_openapi.bad_internal_bodies(bad)), 1)

    def test_internal_example_format_is_checked(self):
        import validate_openapi

        def spec(valid_until):
            return {
                "components": {"schemas": {"Exp": {
                    "type": "object",
                    "required": ["validUntil"],
                    "properties": {"validUntil": {"type": "string", "format": "date-time"}},
                }}},
                "paths": {"/internal/v1/x": {"get": {"operationId": "C37", "responses": {"200": {
                    "description": "Success",
                    "content": {"application/json": {
                        "schema": {"$ref": "#/components/schemas/Exp"},
                        "examples": {"sample": {"value": {"validUntil": valid_until}}},
                    }},
                }}}}},
            }

        self.assertEqual(validate_openapi.bad_internal_bodies(spec("2026-12-31T00:00:00Z")), [])
        errs = validate_openapi.bad_internal_bodies(spec("invalid-timestamp"))
        self.assertEqual(len(errs), 1)
        self.assertIn("date-time", errs[0])

    def test_care_check_schema_enforces_both_variants(self):
        import validate_openapi

        clinical = yaml.safe_load(
            (Path(__file__).resolve().parents[2] / "contracts/openapi/clinical.yaml").read_text(encoding="utf-8")
        )

        def check(value):
            spec = {
                "components": clinical["components"],
                "paths": {"/internal/v1/care-relationships/check": {"get": {"operationId": "C37", "responses": {"200": {
                    "description": "Success",
                    "content": {"application/json": {
                        "schema": {"$ref": "#/components/schemas/CareCheck"},
                        "examples": {"sample": {"value": value}},
                    }},
                }}}}},
            }
            return validate_openapi.bad_internal_bodies(spec)

        self.assertEqual(check({"care": True, "via": "appointment", "validUntil": "2026-12-31T00:00:00Z"}), [])
        self.assertEqual(check({"care": False}), [])
        for invalid in (
            {"care": True},
            {"care": True, "via": "appointment"},
            {"care": True, "validUntil": "2026-12-31T00:00:00Z"},
            {"care": True, "via": "appointment", "validUntil": "invalid-timestamp"},
            {"care": False, "via": "appointment"},
            {"care": False, "validUntil": "2026-12-31T00:00:00Z"},
        ):
            with self.subTest(invalid=invalid):
                self.assertTrue(check(invalid))

    def test_clinical_internal_403_audit_descriptions(self):
        clinical = yaml.safe_load(
            (Path(__file__).resolve().parents[2] / "contracts/openapi/clinical.yaml").read_text(encoding="utf-8")
        )
        by_id = {op["operationId"]: op for item in clinical["paths"].values() for op in item.values()}
        for op_id in ("C30", "C37", "C38", "C40", "C41"):
            with self.subTest(op_id=op_id):
                self.assertEqual(by_id[op_id]["responses"]["403"]["description"], "Insufficient permission")
        self.assertEqual(by_id["C39"]["responses"]["403"]["description"], "Insufficient permission (audited)")
        self.assertEqual(by_id["C34"]["responses"]["403"]["description"], "Insufficient permission (audited)")
