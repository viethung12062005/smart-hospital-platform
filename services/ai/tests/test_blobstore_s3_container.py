"""S3BlobStore against a real S3-compatible server (MinIO in a container), as ADR-0023 requires.

`SHP_TEST_S3_ENDPOINT` (+ `SHP_TEST_S3_ACCESS_KEY` / `SHP_TEST_S3_SECRET_KEY`) points at an existing server, for
example the local cluster; otherwise a MinIO container is started (`SHP_TEST_S3_IMAGE` overrides the image). Without
Docker the tests are skipped, not failed, like the MongoDB tests.
"""

import os
import time
import uuid
from collections.abc import Iterator

import pytest

from shp_ai.blobstore import BlobStoreError, S3BlobStore
from shp_platform.testing import docker_available

pytest.importorskip("boto3")

ACCESS, SECRET = "shp-test-access", "shp-test-secret-key"  # throwaway credentials of a throwaway container


@pytest.fixture(scope="module")
def s3_endpoint() -> Iterator[tuple[str, str, str]]:
    if os.environ.get("SHP_TEST_S3_ENDPOINT"):
        yield (
            os.environ["SHP_TEST_S3_ENDPOINT"],
            os.environ.get("SHP_TEST_S3_ACCESS_KEY", ACCESS),
            os.environ.get("SHP_TEST_S3_SECRET_KEY", SECRET),
        )
        return
    if not docker_available():
        pytest.skip("Docker or SHP_TEST_S3_ENDPOINT is required")
    import urllib.request

    from testcontainers.core.container import DockerContainer

    # MinIO 2025-05-24 repackaged by Bitnami (upstream tags are no longer pullable);
    # its entrypoint starts the server itself, so no command override is needed.
    image = os.environ.get("SHP_TEST_S3_IMAGE", "bitnamilegacy/minio:2025.5.24")
    c = (
        DockerContainer(image)
        .with_env("MINIO_ROOT_USER", ACCESS)
        .with_env("MINIO_ROOT_PASSWORD", SECRET)
        .with_exposed_ports(9000)
    )
    c.start()
    try:
        url = f"http://{c.get_container_host_ip()}:{c.get_exposed_port(9000)}"
        for _ in range(60):
            try:
                with urllib.request.urlopen(f"{url}/minio/health/ready", timeout=2) as r:  # noqa: S310 - local test URL
                    if r.status == 200:
                        break
            except OSError:
                time.sleep(1)
        yield url, ACCESS, SECRET
    finally:
        c.stop()


@pytest.fixture()
def store(s3_endpoint: tuple[str, str, str]) -> S3BlobStore:
    url, key, secret = s3_endpoint
    return S3BlobStore(url, "us-east-1", key, secret, path_style=True, create_buckets=True)


def bucket() -> str:
    return f"kb-{uuid.uuid4().hex[:12]}"


def test_roundtrip_binary_and_nested_path(store: S3BlobStore) -> None:
    b = bucket()
    data = bytes(range(256)) * 64
    store.put(b, "sources/2026/guide v1.pdf", data, "application/pdf")
    assert store.get(b, "sources/2026/guide v1.pdf") == data


def test_overwrite_is_refused_and_original_kept(store: S3BlobStore) -> None:
    b = bucket()
    store.put(b, "a.md", b"one", "text/markdown")
    with pytest.raises(BlobStoreError, match="already exists"):
        store.put(b, "a.md", b"two", "text/markdown")
    assert store.get(b, "a.md") == b"one"


def test_missing_object_raises_key_error(store: S3BlobStore) -> None:
    b = bucket()
    store.put(b, "present.md", b"x", "text/markdown")
    with pytest.raises(KeyError):
        store.get(b, "absent.md")


def test_bad_credentials_surface_a_provider_error_without_the_secret(s3_endpoint: tuple[str, str, str]) -> None:
    url, key, _ = s3_endpoint
    bad = S3BlobStore(url, "us-east-1", key, "wrong-secret-value", path_style=True)
    with pytest.raises(BlobStoreError) as e:
        bad.put("kb-does-not-matter", "a.md", b"x", "text/plain")
    assert "wrong-secret-value" not in str(e.value) and "wrong-secret-value" not in repr(e.value)


def test_missing_bucket_without_create_is_an_error(s3_endpoint: tuple[str, str, str]) -> None:
    url, key, secret = s3_endpoint
    plain = S3BlobStore(url, "us-east-1", key, secret, path_style=True, create_buckets=False)
    with pytest.raises(BlobStoreError):
        plain.put(bucket(), "a.md", b"x", "text/plain")
