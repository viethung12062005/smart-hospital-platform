"""S3BlobStore with a stubbed client (no SDK, no network) and the provider selection from configuration."""

import io
from typing import Any

import pytest

from shp_ai import blobstore
from shp_ai.blobstore import BlobStoreError, MemoryBlobStore, S3BlobStore, build_blob_store
from shp_ai.settings import Settings


class FakeClientError(Exception):
    """Same shape as botocore's ClientError."""

    def __init__(self, code: str) -> None:
        super().__init__(f"An error occurred ({code})")
        self.response = {"Error": {"Code": code}}


class FakeS3:
    def __init__(self, buckets: tuple[str, ...] = ("kb",)) -> None:
        self.buckets = set(buckets)
        self.objects: dict[tuple[str, str], tuple[bytes, str]] = {}
        self.calls: list[str] = []
        self.fail: dict[str, str] = {}  # operation -> error code

    def _enter(self, op: str) -> None:
        self.calls.append(op)
        if op in self.fail:
            raise FakeClientError(self.fail[op])

    def head_bucket(self, Bucket: str) -> None:  # noqa: N803
        self._enter("head_bucket")
        if Bucket not in self.buckets:
            raise FakeClientError("404")

    def create_bucket(self, Bucket: str) -> None:  # noqa: N803
        self._enter("create_bucket")
        self.buckets.add(Bucket)

    def head_object(self, Bucket: str, Key: str) -> dict[str, Any]:  # noqa: N803
        self._enter("head_object")
        if (Bucket, Key) not in self.objects:
            raise FakeClientError("404")
        return {}

    def put_object(self, Bucket: str, Key: str, Body: bytes, ContentType: str) -> None:  # noqa: N803
        self._enter("put_object")
        self.objects[(Bucket, Key)] = (Body, ContentType)

    def get_object(self, Bucket: str, Key: str) -> dict[str, Any]:  # noqa: N803
        self._enter("get_object")
        if (Bucket, Key) not in self.objects:
            raise FakeClientError("NoSuchKey")
        return {"Body": io.BytesIO(self.objects[(Bucket, Key)][0])}


def store(fake: FakeS3 | None = None, **kw: Any) -> tuple[S3BlobStore, FakeS3]:
    fake = fake or FakeS3()
    return S3BlobStore(client=fake, **kw), fake


def test_put_then_get_roundtrip_and_content_type() -> None:
    s, fake = store()
    s.put("kb", "docs/a.md", b"hello", "text/markdown")
    assert s.get("kb", "docs/a.md") == b"hello"
    assert fake.objects[("kb", "docs/a.md")] == (b"hello", "text/markdown")


def test_put_refuses_to_overwrite_like_the_azure_store() -> None:
    s, fake = store()
    s.put("kb", "a.md", b"1", "text/plain")
    with pytest.raises(BlobStoreError, match="already exists"):
        s.put("kb", "a.md", b"2", "text/plain")
    assert fake.objects[("kb", "a.md")][0] == b"1"


def test_get_missing_object_is_a_key_error_like_the_memory_store() -> None:
    s, _ = store()
    with pytest.raises(KeyError):
        s.get("kb", "missing.md")
    with pytest.raises(KeyError):
        MemoryBlobStore().get("kb", "missing.md")


@pytest.mark.parametrize("op", ["head_object", "put_object"])
def test_put_wraps_provider_errors_with_code_only(op: str) -> None:
    s, fake = store()
    fake.fail[op] = "AccessDenied"
    with pytest.raises(BlobStoreError, match="AccessDenied") as e:
        s.put("kb", "a.md", b"x", "text/plain")
    assert "kb" not in str(e.value)  # no bucket/key echo beyond the operation and code


def test_get_wraps_provider_errors() -> None:
    s, fake = store()
    fake.fail["get_object"] = "InternalError"
    with pytest.raises(BlobStoreError, match="InternalError"):
        s.get("kb", "a.md")


def test_non_client_errors_are_wrapped_by_type_name() -> None:
    s, fake = store()

    def boom(**_: Any) -> None:
        raise ConnectionError("endpoint unreachable")

    fake.put_object = boom  # type: ignore[assignment]
    with pytest.raises(BlobStoreError, match="ConnectionError"):
        s.put("kb", "a.md", b"x", "text/plain")


@pytest.mark.parametrize(
    "path",
    ["", "/abs.md", "../x", "a/../../x", "a/./b", "a//b", "a\\b", "a\x00b", "a\nb", "a/", "x" * 1025],
)
def test_unsafe_object_paths_are_rejected_before_any_call(path: str) -> None:
    s, fake = store()
    with pytest.raises(ValueError, match="invalid object path"):
        s.put("kb", path, b"x", "text/plain")
    with pytest.raises(ValueError, match="invalid object path"):
        s.get("kb", path)
    assert fake.calls == []


@pytest.mark.parametrize("bucket", ["", "kb/..", "-kb", "k..b", "kb bucket", "x" * 64, "kb\n", "../kb", "kb/x"])
def test_invalid_bucket_names_are_rejected(bucket: str) -> None:
    s, fake = store()
    with pytest.raises(ValueError, match="invalid bucket name"):
        s.get(bucket, "a.md")
    assert fake.calls == []


def test_buckets_are_not_created_by_default() -> None:
    s, fake = store(FakeS3(buckets=()))
    with pytest.raises(KeyError):
        s.get("kb", "a.md")
    assert "create_bucket" not in fake.calls and "head_bucket" not in fake.calls


def test_missing_bucket_is_created_once_when_enabled() -> None:
    s, fake = store(FakeS3(buckets=()), create_buckets=True)
    s.put("kb", "a.md", b"x", "text/plain")
    s.put("kb", "b.md", b"y", "text/plain")
    assert fake.calls.count("create_bucket") == 1
    assert fake.calls.count("head_bucket") == 1


def test_bucket_check_errors_other_than_not_found_surface() -> None:
    s, fake = store(create_buckets=True)
    fake.fail["head_bucket"] = "403"
    with pytest.raises(BlobStoreError, match="head_bucket failed: 403"):
        s.put("kb", "a.md", b"x", "text/plain")
    assert "create_bucket" not in fake.calls


def test_create_bucket_failure_is_wrapped() -> None:
    s, fake = store(FakeS3(buckets=()), create_buckets=True)
    fake.fail["create_bucket"] = "AccessDenied"
    with pytest.raises(BlobStoreError, match="create_bucket failed: AccessDenied"):
        s.put("kb", "a.md", b"x", "text/plain")


def test_half_configured_credentials_are_refused_without_echoing_them() -> None:
    with pytest.raises(ValueError, match="set together") as e:
        S3BlobStore(access_key_id="AKIAEXAMPLEKEY", secret_access_key="", client=FakeS3())
    assert "AKIAEXAMPLEKEY" not in str(e.value)
    with pytest.raises(ValueError, match="set together"):
        S3BlobStore(access_key_id="", secret_access_key="s3cr3t-value", client=FakeS3())  # noqa: S106


# --- configuration --------------------------------------------------------------------------------------------------


def test_default_provider_is_azure_and_nothing_changes() -> None:
    s = Settings()
    assert s.blob_store_provider == "azure"
    assert isinstance(build_blob_store(s), MemoryBlobStore)  # nothing configured: in-memory fallback as before


def test_azure_provider_still_builds_the_azure_store(monkeypatch: pytest.MonkeyPatch) -> None:
    seen: list[tuple[str, str]] = []

    class StubAzure:
        def __init__(self, connection_string: str = "", account_url: str = "") -> None:
            seen.append((connection_string, account_url))

    monkeypatch.setattr(blobstore, "AzureBlobStore", StubAzure)
    built = build_blob_store(Settings(azure_storage_account_url="https://acct.blob.example"))
    assert isinstance(built, StubAzure)
    assert seen == [("", "https://acct.blob.example")]


def test_s3_provider_passes_settings_through(monkeypatch: pytest.MonkeyPatch) -> None:
    captured: dict[str, Any] = {}

    class StubS3:
        def __init__(self, **kw: Any) -> None:
            captured.update(kw)

    monkeypatch.setattr(blobstore, "S3BlobStore", StubS3)
    s = Settings(
        blob_store_provider=" S3 ",
        s3_endpoint_url="http://minio:9000",
        s3_region="ap-singapore-1",
        s3_path_style=False,
        s3_access_key_id="ak",
        s3_secret_access_key="sk",  # type: ignore[arg-type]  # noqa: S106
        s3_create_buckets=True,
    )
    assert isinstance(build_blob_store(s), StubS3)
    assert captured == {
        "endpoint_url": "http://minio:9000",
        "region": "ap-singapore-1",
        "access_key_id": "ak",
        "secret_access_key": "sk",
        "path_style": False,
        "create_buckets": True,
    }


def test_s3_settings_come_from_environment(monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.setenv("BLOB_STORE_PROVIDER", "s3")
    monkeypatch.setenv("S3_ENDPOINT_URL", "https://ns.compat.objectstorage.ap-singapore-1.oraclecloud.com")
    monkeypatch.setenv("S3_ACCESS_KEY_ID", "ak")
    monkeypatch.setenv("S3_SECRET_ACCESS_KEY", "sk")
    s = Settings()
    assert s.blob_store_provider == "s3"
    assert s.s3_path_style is True and s.s3_create_buckets is False
    assert s.s3_secret_access_key.get_secret_value() == "sk"


def test_unknown_provider_fails_at_startup() -> None:
    with pytest.raises(ValueError, match="BLOB_STORE_PROVIDER"):
        build_blob_store(Settings(blob_store_provider="gcs"))


def test_secret_key_is_masked_in_settings_repr() -> None:
    s = Settings(s3_secret_access_key="very-secret-value")  # type: ignore[arg-type]  # noqa: S106
    assert "very-secret-value" not in repr(s)
    assert "very-secret-value" not in str(s.model_dump())
