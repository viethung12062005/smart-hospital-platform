"""Build real dependencies from configuration and run background tasks (consumers, outbox relay). If configuration
is missing, use local fallbacks (with a warning) so devs can run it; UAT/prod Helm values provide everything."""

import logging
import threading
from typing import Any
from urllib.parse import urlparse

from shp_ai import api_booking, api_summary, usage
from shp_ai.assistant import conversations
from shp_ai.blobstore import BlobStore, MemoryBlobStore, build_blob_store
from shp_ai.deps import Deps
from shp_ai.directory import ClinicalDirectory, Directory, StaticDirectory
from shp_ai.extraction import jobs as extraction_jobs
from shp_ai.kb.embedding import Embedder, HashingEmbedder, OllamaEmbedder
from shp_ai.kb.index import MemoryIndex, OpenSearchIndex, SearchIndex
from shp_ai.kb.service import ensure_indexes
from shp_ai.llm_config import build_router, load_config, providers_from
from shp_ai.settings import Settings
from shp_ai.usage import MongoTokenBudget
from shp_platform import idempotency, mongo
from shp_platform.bus import Bus, RabbitBus
from shp_platform.service_token import ServiceTokenProvider, StaticToken
from shp_platform.token_exchange import ExchangeSettings, TokenExchanger

LOG = logging.getLogger("shp.ai.wiring")
STARTERS: list[Any] = []  # (deps, bus, stop) -> None: each feature's consumer


def validate_production_settings(s: Settings) -> None:
    """Fail closed outside dev/local/test: require real infrastructure, TLS/auth, and allowlisted LLM hosts."""
    if s.is_dev:
        return
    violations: list[str] = []
    if not s.mongodb_uri.strip():
        violations.append("mongodb_uri must be set (offline_deps is dev-only)")
    if not s.rabbitmq_url.strip():
        violations.append("rabbitmq_url must be set (missing rabbitmq_url disables consumers and outbox relay)")
    if s.blob_store_provider.strip().lower() != "s3":
        violations.append("blob_store_provider must be 's3' (MemoryBlobStore is dev-only)")
    if not s.s3_endpoint_url.strip():
        violations.append("s3_endpoint_url must be set (MemoryBlobStore is dev-only)")
    elif not s.s3_endpoint_url.startswith("https://"):
        violations.append("s3_endpoint_url must use https://")
    if not s.s3_access_key_id.strip() or not s.s3_secret_access_key.get_secret_value().strip():
        violations.append("s3_access_key_id and s3_secret_access_key must be set")
    if not s.opensearch_url.strip():
        violations.append("opensearch_url must be set (MemoryIndex is dev-only)")
    elif not s.opensearch_url.startswith("https://"):
        violations.append("opensearch_url must use https://")
    if not s.opensearch_username.strip() or not s.opensearch_password.get_secret_value().strip():
        violations.append("opensearch_username and opensearch_password must be set")
    if not s.ollama_url.strip():
        violations.append("ollama_url must be set (HashingEmbedder is dev-only)")
    if s.embedding_model != "bge-m3":
        violations.append("embedding_model must be 'bge-m3' (Ollama runs bge-m3 embeddings only)")
    if not s.token_endpoint.strip():
        violations.append("token_endpoint must be set (StaticToken/StaticDirectory are dev-only)")
    if not (s.exchange_client_secret.strip() or s.exchange_client_assertion_file.strip()):
        violations.append(
            "exchange_client_secret or exchange_client_assertion_file must be set (OBO token exchange for shp-api)"
        )
    if not s.deepseek_api_key.strip() and not s.gemini_api_key.strip():
        violations.append("at least one of deepseek_api_key or gemini_api_key must be set")
    allowed = s.allowed_llm_host_set
    for name, key, base_url in (
        ("deepseek_base_url", s.deepseek_api_key, s.deepseek_base_url),
        ("gemini_base_url", s.gemini_api_key, s.gemini_base_url),
    ):
        if key.strip():
            parsed = urlparse(base_url)
            host = (parsed.hostname or "").lower()
            if parsed.scheme != "https" or not host or host not in allowed:
                violations.append(f"{name} must use https:// and a host in allowed_llm_hosts ({sorted(allowed)})")
    if violations:
        raise RuntimeError(f"AI production wiring violations (shp_env={s.shp_env!r}): " + "; ".join(violations))


def from_settings(s: Settings) -> Deps:  # pragma: no cover - real infrastructure
    from pymongo import MongoClient

    validate_production_settings(s)
    blobs: BlobStore = build_blob_store(s)
    if not s.is_dev and isinstance(blobs, MemoryBlobStore):
        raise RuntimeError("MemoryBlobStore is forbidden outside dev")
    if isinstance(blobs, MemoryBlobStore):
        LOG.warning("no Blob configured: using in-memory (dev only)")
    index: SearchIndex
    if s.opensearch_url:
        index = OpenSearchIndex(
            s.opensearch_url,
            s.search_index,
            s.embedding_dimensions,
            username=s.opensearch_username,
            password=s.opensearch_password.get_secret_value(),
            ca_cert=s.opensearch_ca_cert,
        )
    else:
        LOG.warning("no search index configured: using in-memory (dev only)")
        index = MemoryIndex()
    embedder: Embedder = (
        OllamaEmbedder(
            s.ollama_url,
            s.embedding_model,
            s.embedding_dimensions,
            num_thread=s.embedding_num_thread,
            timeout=s.embedding_timeout_seconds,
            query_timeout=s.embedding_query_timeout_seconds,
        )
        if s.ollama_url
        else HashingEmbedder(s.embedding_dimensions)
    )
    tokens = (
        ServiceTokenProvider(s.token_endpoint, s.client_id, s.client_secret, assertion_file=s.client_assertion_file)
        if s.token_endpoint
        else StaticToken()
    )
    directory: Directory = ClinicalDirectory(s.clinical_url, tokens) if s.token_endpoint else StaticDirectory()
    config = load_config(s.llm_config_path)
    client: MongoClient[dict[str, Any]] = MongoClient(s.mongodb_uri, tz_aware=True)
    budget = MongoTokenBudget(client[s.mongodb_db], s.daily_token_limit)  # shared by every replica
    router = build_router(config, providers_from(s), budget, usage.on_call, usage.on_first_delta)
    exchanger = TokenExchanger(
        ExchangeSettings(s.token_endpoint, "shp-api", s.exchange_client_secret, s.exchange_client_assertion_file)
    )
    extras = {"llm_config": config, "service_tokens": tokens, "exchanger": exchanger}
    return Deps(s, client, blobs, index, embedder, directory, router, extras)


def offline_deps(s: Settings) -> Deps:
    """No MongoDB: serve only the platform endpoints (health, info, metrics)."""
    config = load_config("")
    return Deps(
        s,
        None,
        MemoryBlobStore(),
        MemoryIndex(),
        HashingEmbedder(s.embedding_dimensions),
        StaticDirectory(),
        build_router(config, [], None),
        {"llm_config": config},
    )


def make_bus(s: Settings) -> Bus | None:  # pragma: no cover
    if s.rabbitmq_url:
        return RabbitBus(s.rabbitmq_url)
    return None


def start_background(deps: Deps, stop: threading.Event) -> None:  # pragma: no cover - real infrastructure
    ensure_indexes(deps.db)
    conversations.ensure_indexes(deps.db)
    usage.ensure_indexes(deps.db)
    idempotency.ensure_indexes(deps.db)
    api_summary.ensure_indexes(deps.db)
    api_booking.ensure_indexes(deps.db)
    extraction_jobs.ensure_indexes(deps.db)
    mongo.ensure_messaging_indexes(deps.db)
    try:
        deps.index.ensure()
    except Exception as exc:  # noqa: BLE001 - dev only: index not ready keeps local dev running
        if not deps.settings.is_dev:
            LOG.error("could not ensure search index: %s", type(exc).__name__)
            raise
        LOG.warning("could not create index: %s", type(exc).__name__)
    bus = make_bus(deps.settings)
    if bus is None:
        return
    for start in STARTERS:
        start(deps, bus, stop)

    def relay() -> None:
        while not stop.wait(1.0):
            try:
                mongo.relay_once(deps.db, bus)
            except Exception as exc:  # noqa: BLE001
                LOG.warning("outbox relay failed: %s", type(exc).__name__)

    threading.Thread(target=relay, name="outbox-relay", daemon=True).start()
