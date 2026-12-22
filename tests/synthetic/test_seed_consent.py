"""Tests for the idempotent synthetic demo consent seeder (tools/synthetic/seed_consent.py)."""

from __future__ import annotations

import unittest
from collections.abc import Mapping
from typing import Any

from tools.synthetic.seed_consent import (
    HttpResult,
    SeedConsentError,
    parse_manifest,
    seed_consents,
    validate_base_url,
)

P1 = "11111111-1111-4111-8111-111111111111"
P2 = "22222222-2222-4222-8222-222222222222"


class FakeConsentApi:
    """In-memory C32/C33 stub matching clinical's If-Match W/"0" semantics."""

    def __init__(self) -> None:
        self.records: dict[str, dict[str, Any]] = {}
        self.calls: list[tuple[str, str, Mapping[str, str] | None, Any]] = []

    def __call__(
        self,
        method: str,
        url: str,
        token: str,
        headers: Mapping[str, str] | None,
        body: Any,
    ) -> HttpResult:
        self.calls.append((method, url, headers, body))
        pid = url.split("/patients/")[1].split("/")[0]
        if method == "GET":
            cur = self.records.get(pid)
            return HttpResult(
                200,
                {
                    "patientId": pid,
                    "current": {"ai-processing": cur},
                    "history": [cur] if cur else [],
                },
            )
        if method == "POST":
            if (headers or {}).get("If-Match") != 'W/"0"':
                return HttpResult(428, {"code": "precondition-required"})
            if pid in self.records:
                return HttpResult(412, {"code": "version-conflict"})
            rec = {
                "patientId": pid,
                "purpose": body["purpose"],
                "status": body["status"],
                "termsVersion": body["termsVersion"],
                "version": 1,
            }
            self.records[pid] = rec
            return HttpResult(201, rec)
        return HttpResult(405, None)


class SeedConsentTest(unittest.TestCase):
    def test_requires_synthetic_flag_prefix_and_excluded_patient(self) -> None:
        base = {
            "syntheticSeed": True,
            "termsVersion": "synthetic-seed-v1",
            "patients": [
                {"patientId": P1, "tokenEnv": "T1", "grant": True},
                {"patientId": P2, "tokenEnv": "T2", "grant": False},
            ],
        }
        m = parse_manifest(base)
        self.assertEqual(m.terms_version, "synthetic-seed-v1")

        # Missing syntheticSeed
        bad1 = {**base, "syntheticSeed": False}
        with self.assertRaises(SeedConsentError):
            parse_manifest(bad1)

        # termsVersion not visibly marked as synthetic seed
        bad2 = {**base, "termsVersion": "2026-12-v1"}
        with self.assertRaises(SeedConsentError):
            parse_manifest(bad2)

        # No synthetic patient left without consent
        bad3 = {
            **base,
            "patients": [{"patientId": P1, "tokenEnv": "T1", "grant": True}],
        }
        with self.assertRaises(SeedConsentError):
            parse_manifest(bad3)

    def test_idempotent_grant_and_excluded_patient_never_granted(self) -> None:
        manifest = parse_manifest(
            {
                "syntheticSeed": True,
                "termsVersion": "synthetic-seed-v1",
                "patients": [
                    {"patientId": P1, "tokenEnv": "T1", "grant": True},
                    {"patientId": P2, "tokenEnv": "T2", "grant": False},
                ],
            }
        )
        api = FakeConsentApi()
        env = {"T1": "tok-1", "T2": "tok-2"}

        first = seed_consents(manifest, "http://localhost:8080", env, http=api)
        self.assertEqual(first, {P1: "granted", P2: "kept-without-consent"})
        self.assertEqual(api.records[P1]["termsVersion"], "synthetic-seed-v1")
        self.assertNotIn(P2, api.records)

        # Second run is completely idempotent: no POST issued
        post_count_before = sum(1 for m, *_ in api.calls if m == "POST")
        second = seed_consents(manifest, "http://localhost:8080", env, http=api)
        self.assertEqual(second, {P1: "already-recorded", P2: "kept-without-consent"})
        post_count_after = sum(1 for m, *_ in api.calls if m == "POST")
        self.assertEqual(post_count_before, post_count_after)

    def test_dry_run_makes_no_writes(self) -> None:
        manifest = parse_manifest(
            {
                "syntheticSeed": True,
                "termsVersion": "synthetic-seed-v1",
                "patients": [
                    {"patientId": P1, "tokenEnv": "T1", "grant": True},
                    {"patientId": P2, "grant": False},
                ],
            }
        )
        api = FakeConsentApi()
        out = seed_consents(
            manifest, "http://localhost:8080", {"T1": "tok-1"}, dry_run=True, http=api
        )
        self.assertEqual(out, {P1: "would-grant", P2: "excluded-no-grant"})
        self.assertEqual(api.records, {})

    def test_rejects_plain_http_for_remote_hosts(self) -> None:
        self.assertEqual(
            validate_base_url("http://localhost:8080"), "http://localhost:8080"
        )
        self.assertEqual(
            validate_base_url("https://demo.example.org/"), "https://demo.example.org"
        )
        with self.assertRaises(SeedConsentError):
            validate_base_url("http://demo.example.org")


if __name__ == "__main__":
    unittest.main()
