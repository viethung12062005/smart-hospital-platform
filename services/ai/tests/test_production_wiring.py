"""Unit tests for AI-34 production wiring and fail-closed validation."""

from __future__ import annotations

import threading
from types import SimpleNamespace
from typing import Any

import httpx
import pytest
from pydantic import SecretStr

from shp_ai import api_booking, api_summary, main, usage, wiring
from shp_ai.assistant import conversations
from shp_ai.blobstore import MemoryBlobStore
from shp_ai.extraction import jobs as extraction_jobs
from shp_ai.kb.index import OpenSearchIndex
from shp_ai.llm_config import build_router, providers_from
from shp_ai.settings import Settings
from shp_ai.wiring import validate_production_settings
from shp_platform import idempotency, mongo


def _valid_prod_settings(**overrides: Any) -> Settings:
    base: dict[str, Any] = {
        "shp_env": "prod",
        "mongodb_uri": "mongodb://user:pass@mongodb-0.mongodb.data.svc.cluster.local:27017/ai?replicaSet=rs0",
        "rabbitmq_url": "amqp://user:pass@rabbitmq.data.svc.cluster.local:5672/",
        "blob_store_provider": "s3",
        "s3_endpoint_url": "https://ns.compat.objectstorage.ap-singapore-1.oraclecloud.com",
        "s3_access_key_id": "oci-access-key",
        "s3_secret_access_key": SecretStr("oci-secret-key"),
        "opensearch_url": "https://opensearch.data.svc.cluster.local:9200",
        "opensearch_username": "admin",
        "opensearch_password": SecretStr("s3cr3t"),
        "ollama_url": "http://ollama.data.svc.cluster.local:11434",
        "ollama_embed_only": True,
        "embedding_model": "bge-m3",
        "token_endpoint": "http://keycloak.shp-iam.svc.cluster.local:8080/realms/shp/protocol/openid-connect/token",
        "exchange_client_secret": "obo-exchange-secret",
        "deepseek_api_key": "sk-deepseek-test",
        "gemini_api_key": "",
    }
    base.update(overrides)
    return Settings(**base)


def test_settings_is_dev_and_allowed_hosts() -> None:
    for env in ("dev", "DEV", "local", "test", " test "):
        assert Settings(shp_env=env).is_dev is True
    for env in ("prod", "uat", "staging", ""):
        assert Settings(shp_env=env).is_dev is False

    default_hosts = Settings().allowed_llm_host_set
    assert default_hosts == frozenset({"api.deepseek.com", "generativelanguage.googleapis.com"})

    custom = Settings(allowed_llm_hosts=" API.DeepSeek.com , , example.org ")
    assert custom.allowed_llm_host_set == frozenset({"api.deepseek.com", "example.org"})


def test_validate_production_settings_passes_when_complete() -> None:
    validate_production_settings(_valid_prod_settings())
    validate_production_settings(_valid_prod_settings(deepseek_api_key="", gemini_api_key="gm-key"))
    validate_production_settings(
        _valid_prod_settings(
            exchange_client_secret="",
            exchange_client_assertion_file="/var/run/secrets/tokens/exchange-jwt",
        )
    )


@pytest.mark.parametrize("env", ["dev", "local", "test"])
def test_dev_modes_allow_empty_fallbacks(env: str) -> None:
    validate_production_settings(Settings(shp_env=env))


def test_validate_production_settings_lists_all_violations() -> None:
    s = Settings(shp_env="prod", embedding_model="nomic-embed-text")
    with pytest.raises(RuntimeError) as exc_info:
        validate_production_settings(s)
    msg = str(exc_info.value)
    assert "mongodb_uri" in msg
    assert "rabbitmq_url" in msg
    assert "s3_endpoint_url" in msg
    assert "s3_access_key_id" in msg
    assert "opensearch_url" in msg
    assert "opensearch_username" in msg
    assert "ollama_url" in msg
    assert "bge-m3" in msg
    assert "token_endpoint" in msg
    assert "exchange_client_secret" in msg
    assert "deepseek_api_key" in msg


@pytest.mark.parametrize(
    ("overrides", "expected"),
    [
        ({"mongodb_uri": ""}, "mongodb_uri"),
        ({"rabbitmq_url": ""}, "rabbitmq_url"),
        ({"blob_store_provider": "memory"}, "blob_store_provider"),
        ({"blob_store_provider": "  MEMORY  "}, "blob_store_provider"),
        ({"blob_store_provider": ""}, "blob_store_provider"),
        ({"s3_endpoint_url": ""}, "s3_endpoint_url"),
        ({"s3_endpoint_url": "http://minio.data.svc.cluster.local:9000"}, "https://"),
        ({"s3_access_key_id": ""}, "s3_access_key_id"),
        ({"s3_secret_access_key": SecretStr("")}, "s3_secret_access_key"),
        ({"opensearch_url": ""}, "opensearch_url"),
        ({"opensearch_url": "http://opensearch.data.svc.cluster.local:9200"}, "https://"),
        ({"opensearch_username": ""}, "opensearch_username"),
        ({"opensearch_password": SecretStr("")}, "opensearch_password"),
        ({"ollama_url": ""}, "ollama_url"),
        ({"embedding_model": "all-minilm"}, "bge-m3"),
        ({"token_endpoint": ""}, "token_endpoint"),
        (
            {"exchange_client_secret": "", "exchange_client_assertion_file": ""},
            "exchange_client_secret",
        ),
        (
            {"exchange_client_secret": "   ", "exchange_client_assertion_file": "  "},
            "exchange_client_secret",
        ),
        ({"deepseek_api_key": "", "gemini_api_key": ""}, "deepseek_api_key"),
        ({"deepseek_base_url": "http://api.deepseek.com/v1"}, "deepseek_base_url"),
        ({"deepseek_base_url": "https://evil.example.com/v1"}, "deepseek_base_url"),
        (
            {
                "deepseek_api_key": "",
                "gemini_api_key": "gm-key",
                "gemini_base_url": "http://generativelanguage.googleapis.com/v1",
            },
            "gemini_base_url",
        ),
        (
            {
                "deepseek_api_key": "",
                "gemini_api_key": "gm-key",
                "gemini_base_url": "https://evil.example.com/v1",
            },
            "gemini_base_url",
        ),
    ],
)
def test_validate_production_settings_each_violation(overrides: dict[str, Any], expected: str) -> None:
    with pytest.raises(RuntimeError, match=expected):
        validate_production_settings(_valid_prod_settings(**overrides))


def test_main_create_fails_closed_in_prod_and_allows_dev(monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.setenv("SHP_ENV", "prod")
    monkeypatch.delenv("MONGODB_URI", raising=False)
    with pytest.raises(RuntimeError, match="mongodb_uri"):
        main._create()

    for env in ("dev", "test"):
        monkeypatch.setenv("SHP_ENV", env)
        app = main._create()
        assert app is not None


def test_unset_shp_env_fails_closed_by_default(monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.delenv("SHP_ENV", raising=False)
    monkeypatch.delenv("MONGODB_URI", raising=False)
    s = Settings()
    assert s.shp_env == "prod"
    assert s.is_dev is False

    with pytest.raises(RuntimeError, match="mongodb_uri"):
        validate_production_settings(s)

    with pytest.raises(RuntimeError, match="mongodb_uri"):
        wiring.from_settings(s)

    # Strict fail-closed: unset SHP_ENV defaults to prod even when MONGODB_URI is empty
    with pytest.raises(RuntimeError, match="mongodb_uri"):
        main._create()

    # Setting MONGODB_URI while SHP_ENV is unset must also fail closed
    monkeypatch.setenv("MONGODB_URI", "mongodb://user:pass@mongodb:27017/ai")
    with pytest.raises(RuntimeError, match="rabbitmq_url"):
        main._create()


def test_start_background_propagates_index_ensure_failure_in_prod(monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.setattr(wiring, "ensure_indexes", lambda db: None)
    monkeypatch.setattr(conversations, "ensure_indexes", lambda db: None)
    monkeypatch.setattr(usage, "ensure_indexes", lambda db: None)
    monkeypatch.setattr(idempotency, "ensure_indexes", lambda db: None)
    monkeypatch.setattr(api_summary, "ensure_indexes", lambda db: None)
    monkeypatch.setattr(api_booking, "ensure_indexes", lambda db: None)
    monkeypatch.setattr(extraction_jobs, "ensure_indexes", lambda db: None)
    monkeypatch.setattr(mongo, "ensure_messaging_indexes", lambda db: None)
    monkeypatch.setattr(wiring, "make_bus", lambda s: None)

    class FailingIndex:
        def ensure(self) -> None:
            raise httpx.ConnectError("TLS verification failed")

    prod_deps: Any = SimpleNamespace(settings=_valid_prod_settings(), db=None, index=FailingIndex())
    with pytest.raises(httpx.ConnectError, match="TLS verification failed"):
        wiring.start_background(prod_deps, threading.Event())

    dev_deps: Any = SimpleNamespace(settings=Settings(shp_env="dev"), db=None, index=FailingIndex())
    wiring.start_background(dev_deps, threading.Event())


def test_opensearch_index_auth_and_tls_wiring(monkeypatch: pytest.MonkeyPatch) -> None:
    captured: list[dict[str, Any]] = []

    class DummyClient:
        def __init__(self, **kwargs: Any) -> None:
            captured.append(kwargs)

    monkeypatch.setattr(httpx, "Client", DummyClient)

    pw = "test-pw"
    OpenSearchIndex("https://opensearch:9200", username="admin", password=pw, ca_cert="/etc/ssl/ca.crt")
    assert captured[-1] == {"timeout": 15.0, "auth": ("admin", pw), "verify": "/etc/ssl/ca.crt"}

    OpenSearchIndex("https://opensearch:9200")
    assert captured[-1] == {"timeout": 15.0, "auth": None, "verify": True}


def test_from_settings_passes_opensearch_credentials_and_ca(monkeypatch: pytest.MonkeyPatch) -> None:
    calls: dict[str, Any] = {}

    class FakeOpenSearchIndex:
        def __init__(self, url: str, name: str, dimensions: int, **kwargs: Any) -> None:
            calls["url"] = url
            calls["name"] = name
            calls["dimensions"] = dimensions
            calls.update(kwargs)

    class FakeMongoClient:
        def __init__(self, *args: Any, **kwargs: Any) -> None:
            pass

        def __getitem__(self, item: str) -> Any:
            return object()

    monkeypatch.setattr(wiring, "OpenSearchIndex", FakeOpenSearchIndex)
    monkeypatch.setattr(wiring, "build_blob_store", lambda s: object())
    monkeypatch.setattr(wiring, "MongoTokenBudget", lambda db, limit: None)
    import pymongo

    monkeypatch.setattr(pymongo, "MongoClient", FakeMongoClient)

    s = _valid_prod_settings(opensearch_ca_cert="/etc/ssl/certs/internal-ca.crt")
    wiring.from_settings(s)
    assert calls == {
        "url": "https://opensearch.data.svc.cluster.local:9200",
        "name": "kb-chunks-v1",
        "dimensions": 1024,
        "username": "admin",
        "password": "s3cr3t",
        "ca_cert": "/etc/ssl/certs/internal-ca.crt",
    }


def test_the_daily_token_budget_defaults_to_two_million_and_reaches_the_budget(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    """TC-AC-11.3: the configured daily limit is 2,000,000 tokens and it is the one the budget enforces."""
    monkeypatch.delenv("SHP_DAILY_TOKEN_LIMIT", raising=False)
    monkeypatch.delenv("DAILY_TOKEN_LIMIT", raising=False)
    assert Settings().daily_token_limit == 2_000_000

    limits: list[int] = []
    budget = object()
    routed: list[object] = []

    def fake_budget(db: Any, limit: int) -> object:
        limits.append(limit)
        return budget

    def spy_router(config: Any, providers: Any, used: Any, *args: Any) -> Any:
        routed.append(used)
        return build_router(config, providers, used, *args)

    class FakeMongoClient:
        def __init__(self, uri: str, **kwargs: Any) -> None:
            pass

        def __getitem__(self, item: str) -> Any:
            return object()

    monkeypatch.setattr(wiring, "OpenSearchIndex", lambda *args, **kwargs: object())
    monkeypatch.setattr(wiring, "build_blob_store", lambda s: object())
    monkeypatch.setattr(wiring, "MongoTokenBudget", fake_budget)
    monkeypatch.setattr(wiring, "build_router", spy_router)
    import pymongo

    monkeypatch.setattr(pymongo, "MongoClient", FakeMongoClient)

    wiring.from_settings(_valid_prod_settings(opensearch_ca_cert="/etc/ssl/certs/internal-ca.crt"))
    assert limits == [2_000_000]
    assert routed == [budget]


def test_from_settings_rejects_memory_blob_store_outside_dev(monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.setattr(wiring, "build_blob_store", lambda s: MemoryBlobStore())
    with pytest.raises(RuntimeError, match="MemoryBlobStore is forbidden outside dev"):
        wiring.from_settings(_valid_prod_settings())


def test_providers_from_ollama_embed_only() -> None:
    prod_s = _valid_prod_settings(ollama_embed_only=False)
    assert [p.name for p in providers_from(prod_s)] == ["deepseek"]

    dev_default = Settings(shp_env="dev", ollama_url="http://localhost:11434")
    assert [p.name for p in providers_from(dev_default)] == []

    dev_opt_in = Settings(shp_env="dev", ollama_url="http://localhost:11434", ollama_embed_only=False)
    assert [p.name for p in providers_from(dev_opt_in)] == ["ollama"]

    both_cloud = _valid_prod_settings(deepseek_api_key="ds-k", gemini_api_key="gm-k")
    assert [p.name for p in providers_from(both_cloud)] == ["deepseek", "gemini"]


def test_production_embedder_gets_the_thread_count_and_timeout(monkeypatch: pytest.MonkeyPatch) -> None:
    built: list[tuple[tuple[Any, ...], dict[str, Any]]] = []

    class StopError(Exception):
        pass

    def spy(*args: Any, **kwargs: Any) -> None:
        built.append((args, kwargs))
        raise StopError

    monkeypatch.setattr(wiring, "OpenSearchIndex", lambda *args, **kwargs: object())
    monkeypatch.setattr(wiring, "build_blob_store", lambda s: object())
    monkeypatch.setattr(wiring, "OllamaEmbedder", spy)
    s = _valid_prod_settings(embedding_num_thread=3, embedding_timeout_seconds=150, embedding_query_timeout_seconds=12)
    with pytest.raises(StopError):
        wiring.from_settings(s)
    assert built == [((s.ollama_url, "bge-m3", 1024), {"num_thread": 3, "timeout": 150.0, "query_timeout": 12.0})]
