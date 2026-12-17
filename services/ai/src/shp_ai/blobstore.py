"""File store: an S3-compatible store (OCI Object Storage S3 Compatibility API, MinIO, AWS; ADR-0023) and an
in-memory fallback for unconfigured local/test runs."""

import re
from typing import TYPE_CHECKING, Any, Protocol

if TYPE_CHECKING:
    from shp_ai.settings import Settings


class BlobStoreError(RuntimeError):
    """A storage call failed. The message names the operation and the provider error code, never credentials."""


class BlobStore(Protocol):
    def put(self, container: str, path: str, data: bytes, content_type: str) -> None: ...

    def get(self, container: str, path: str) -> bytes: ...


class MemoryBlobStore:
    def __init__(self) -> None:
        self.items: dict[tuple[str, str], tuple[bytes, str]] = {}

    def put(self, container: str, path: str, data: bytes, content_type: str) -> None:
        self.items[(container, path)] = (data, content_type)

    def get(self, container: str, path: str) -> bytes:
        return self.items[(container, path)][0]


_BUCKET = re.compile(r"[A-Za-z0-9][A-Za-z0-9._-]{0,62}")  # lenient: OCI allows short names; the server checks more
_MAX_KEY_BYTES = 1024
_NOT_FOUND = {"NoSuchKey", "404", "NotFound"}


def _check_bucket(name: str) -> str:
    if not _BUCKET.fullmatch(name) or ".." in name:
        raise ValueError("invalid bucket name")
    return name


def _check_key(path: str) -> str:
    """Object keys are relative, forward-slash paths: no traversal, no absolute paths, no control characters."""
    if not path or len(path.encode("utf-8", "surrogatepass")) > _MAX_KEY_BYTES:
        raise ValueError("invalid object path")
    if path.startswith("/") or "\\" in path or any(ord(ch) < 32 or ord(ch) == 127 for ch in path):
        raise ValueError("invalid object path")
    if any(part in ("", ".", "..") for part in path.split("/")):
        raise ValueError("invalid object path")
    return path


def _error_code(exc: BaseException) -> str:
    """Provider error code of a botocore `ClientError` (duck-typed so the SDK is only needed at runtime)."""
    response = getattr(exc, "response", None)
    if isinstance(response, dict):
        err = response.get("Error", {})
        code = err.get("Code", "") if isinstance(err, dict) else ""
        return str(code)
    return ""


class S3BlobStore:
    """S3-compatible store: a `container` of the port is a private bucket. Credentials are optional so the SDK default
    chain (AWS role, etc.) still works; with OCI they are a Customer Secret Key. Buckets come from Terraform and are
    not created here unless `create_buckets` is set (local MinIO only)."""

    def __init__(
        self,
        endpoint_url: str = "",
        region: str = "us-east-1",
        access_key_id: str = "",
        secret_access_key: str = "",
        path_style: bool = True,
        create_buckets: bool = False,
        client: Any = None,
    ) -> None:
        if bool(access_key_id) != bool(secret_access_key):
            raise ValueError("S3 access key id and secret access key must be set together")
        if client is None:  # pragma: no cover - needs boto3; covered by the container test
            import boto3
            from botocore.config import Config

            client = boto3.client(
                "s3",
                endpoint_url=endpoint_url or None,
                region_name=region or None,
                aws_access_key_id=access_key_id or None,
                aws_secret_access_key=secret_access_key or None,
                config=Config(
                    signature_version="s3v4",
                    s3={"addressing_style": "path" if path_style else "virtual"},
                    # SDK default CRC checksums are not accepted by every S3-compatible API (ADR-0023).
                    request_checksum_calculation="when_required",
                    response_checksum_validation="when_required",
                    retries={"max_attempts": 3, "mode": "standard"},
                ),
            )
        self._s3 = client
        self._create = create_buckets
        self._ready: set[str] = set()

    def _bucket(self, name: str) -> str:
        _check_bucket(name)
        if self._create and name not in self._ready:
            try:
                self._s3.head_bucket(Bucket=name)
            except Exception as exc:  # noqa: BLE001
                if _error_code(exc) not in _NOT_FOUND:
                    raise BlobStoreError(f"S3 head_bucket failed: {_error_code(exc) or type(exc).__name__}") from exc
                try:
                    self._s3.create_bucket(Bucket=name)
                except Exception as exc2:  # noqa: BLE001
                    raise BlobStoreError(
                        f"S3 create_bucket failed: {_error_code(exc2) or type(exc2).__name__}"
                    ) from exc2
            self._ready.add(name)
        return name

    def _exists(self, bucket: str, key: str) -> bool:
        try:
            self._s3.head_object(Bucket=bucket, Key=key)
            return True
        except Exception as exc:  # noqa: BLE001
            code = _error_code(exc)
            if code in _NOT_FOUND:
                return False
            raise BlobStoreError(f"S3 head_object failed: {code or type(exc).__name__}") from exc

    def put(self, container: str, path: str, data: bytes, content_type: str) -> None:
        """Write a new object; refuses to overwrite an existing one."""
        key = _check_key(path)
        bucket = self._bucket(container)
        if self._exists(bucket, key):
            raise BlobStoreError("S3 put refused: object already exists")
        try:
            self._s3.put_object(Bucket=bucket, Key=key, Body=data, ContentType=content_type)
        except Exception as exc:  # noqa: BLE001
            raise BlobStoreError(f"S3 put_object failed: {_error_code(exc) or type(exc).__name__}") from exc

    def get(self, container: str, path: str) -> bytes:
        key = _check_key(path)
        bucket = self._bucket(container)
        try:
            body: bytes = self._s3.get_object(Bucket=bucket, Key=key)["Body"].read()
        except Exception as exc:  # noqa: BLE001
            code = _error_code(exc)
            if code in _NOT_FOUND:
                raise KeyError((container, path)) from exc  # same as MemoryBlobStore
            raise BlobStoreError(f"S3 get_object failed: {code or type(exc).__name__}") from exc
        return body


def build_blob_store(s: "Settings") -> BlobStore:
    """Pick the store from configuration: S3 when configured, in-memory otherwise; unknown provider is an error."""
    provider = s.blob_store_provider.strip().lower()
    if provider not in ("", "s3", "memory"):
        raise ValueError("BLOB_STORE_PROVIDER must be 's3' or 'memory'")
    if provider == "memory":
        return MemoryBlobStore()
    secret_key = s.s3_secret_access_key.get_secret_value()
    if s.s3_endpoint_url or s.s3_access_key_id or secret_key:
        return S3BlobStore(
            endpoint_url=s.s3_endpoint_url,
            region=s.s3_region,
            access_key_id=s.s3_access_key_id,
            secret_access_key=secret_key,
            path_style=s.s3_path_style,
            create_buckets=s.s3_create_buckets,
        )
    return MemoryBlobStore()
