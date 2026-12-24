#!/usr/bin/env python3
"""AUD-08 / TC-SEC-26: OCI Object Storage WORM smoke test.

Requires AWS CLI, OCI CLI, a dedicated test object, and a locked
bucket retention rule. Does not delete or alter real audit batches.
"""

import argparse
import datetime as dt
import hashlib
import json
import os
import re
import shutil
import subprocess
import sys
import tempfile
import uuid
from pathlib import Path

PREFIX = "aud-08-smoke/"
RETENTION_ERROR = re.compile(
    r"retention|immutable|immutability|"
    r"object.{0,40}locked|legal.?hold|"
    r"object.{0,40}protected",
    re.IGNORECASE,
)


def execute(args, *, allow_failure=False):
    result = subprocess.run(
        args, capture_output=True, text=True, check=False
    )
    if result.returncode and not allow_failure:
        raise RuntimeError(
            f"{args[0]} command failed; exit={result.returncode}"
        )
    return result


def json_command(args):
    result = execute(args)
    return json.loads(result.stdout)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument(
        "--run", action="store_true",
        help="Create a test object and attempt overwrite/delete",
    )
    args = parser.parse_args()

    endpoint = os.environ.get("S3_ENDPOINT", "")
    bucket = os.environ.get("S3_BUCKET", "")
    namespace = os.environ.get("OCI_NAMESPACE", "")

    if not endpoint.startswith("https://"):
        raise RuntimeError("S3_ENDPOINT must use HTTPS")
    if not bucket or not namespace:
        raise RuntimeError("S3_BUCKET and OCI_NAMESPACE are required")

    for cli in ("aws", "oci"):
        if not shutil.which(cli):
            raise RuntimeError(f"Missing required CLI: {cli}")

    aws_env = (
        "AWS_ACCESS_KEY_ID",
        "AWS_SECRET_ACCESS_KEY",
        "AWS_DEFAULT_REGION",
    )
    if any(not os.environ.get(k) for k in aws_env):
        raise RuntimeError("AWS credentials/region are not configured")

    print("AUD-08: checking bucket retention configuration")

    rules = json_command([
        "oci", "os", "retention-rule", "list",
        "--namespace-name", namespace,
        "--bucket-name", bucket,
        "--all",
    ])

    items = rules.get("data", {}).get("items", [])
    now = dt.datetime.now(dt.timezone.utc)
    locked = []

    for rule in items:
        locked_at = rule.get("time-rule-locked")
        if not locked_at:
            continue
        timestamp = dt.datetime.fromisoformat(
            locked_at.replace("Z", "+00:00")
        )
        if timestamp <= now:
            locked.append(rule)

    if not locked:
        raise RuntimeError(
            "No active locked retention rule. "
            "OCI WORM enforcement is not proven."
        )

    print(f"PASS: {len(locked)} locked retention rule(s)")
    print("Bucket:", bucket)

    if not args.run:
        print("PREFLIGHT PASS: no object was created or modified")
        print("Use --run after authorizing the smoke test")
        return

    key = PREFIX + uuid.uuid4().hex + ".txt"

    def aws(*params, allowed=False):
        return execute(
            ["aws", "--endpoint-url", endpoint,
             "s3api", *params],
            allow_failure=allowed,
        )

    with tempfile.TemporaryDirectory() as directory:
        original = Path(directory) / "original.txt"
        changed = Path(directory) / "changed.txt"
        downloaded = Path(directory) / "downloaded.txt"

        original.write_text(
            "AUD-08 immutable test object\n",
            encoding="utf-8",
        )
        changed.write_text(
            "AUD-08 unauthorized overwrite attempt\n",
            encoding="utf-8",
        )

        expected_hash = hashlib.sha256(
            original.read_bytes()
        ).hexdigest()

        print("Creating unique smoke-test object")

        aws(
            "put-object",
            "--bucket", bucket,
            "--key", key,
            "--body", str(original),
            "--if-none-match", "*",
        )

        print("Object created under aud-08-smoke/")

        def assert_original():
            downloaded.unlink(missing_ok=True)
            aws(
                "get-object",
                "--bucket", bucket,
                "--key", key,
                str(downloaded),
            )
            actual = hashlib.sha256(
                downloaded.read_bytes()
            ).hexdigest()
            if actual != expected_hash:
                raise RuntimeError(
                    "Object content changed: immutability FAILED"
                )

        assert_original()

        print("Testing overwrite rejection")

        overwrite = aws(
            "put-object",
            "--bucket", bucket,
            "--key", key,
            "--body", str(changed),
            allowed=True,
        )

        if overwrite.returncode == 0:
            raise RuntimeError(
                "FAIL: overwrite was accepted by Object Storage"
            )

        if not RETENTION_ERROR.search(overwrite.stderr):
            raise RuntimeError(
                "INCONCLUSIVE: overwrite rejected, "
                "but retention-specific reason was not confirmed"
            )

        assert_original()
        print("PASS: overwrite rejected by retention protection")

        print("Testing delete rejection")

        deletion = aws(
            "delete-object",
            "--bucket", bucket,
            "--key", key,
            allowed=True,
        )

        if deletion.returncode == 0:
            raise RuntimeError(
                "FAIL: delete request was accepted"
            )

        if not RETENTION_ERROR.search(deletion.stderr):
            raise RuntimeError(
                "INCONCLUSIVE: delete rejected, "
                "but retention-specific reason was not confirmed"
            )

        assert_original()
        print("PASS: delete rejected by retention protection")

        print("PASS: original SHA-256 remains unchanged")
        print("AUD-08 OCI WORM smoke test: PASS")
        print("Test object remains protected by retention policy")


if __name__ == "__main__":
    try:
        main()
    except (RuntimeError, ValueError, KeyError) as error:
        print(f"AUD-08 FAIL/INCONCLUSIVE: {error}", file=sys.stderr)
        sys.exit(1)
