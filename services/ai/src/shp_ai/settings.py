from pydantic import Field, SecretStr
from pydantic_settings import BaseSettings


class Settings(BaseSettings):
    """Configuration from environment variables (Helm values). LLM API keys come from Key Vault (CSI), never in the
    ConfigMap or repo."""

    service_name: str = "ai"
    version: str = "0.1.0"
    git_sha: str = "unknown"
    shp_env: str = "prod"

    mongodb_uri: str = ""
    mongodb_db: str = "ai"
    rabbitmq_url: str = ""
    consumer_name: str = "ai"

    # search: OpenSearch
    opensearch_url: str = ""
    opensearch_username: str = ""
    opensearch_password: SecretStr = SecretStr("")
    opensearch_ca_cert: str = ""
    search_index: str = "kb-chunks-v1"
    # embedding + LLM local
    ollama_url: str = ""
    ollama_embed_only: bool = True
    embedding_model: str = "bge-m3"
    embedding_dimensions: int = 1024
    embedding_num_thread: int = Field(default=2, ge=0)  # CPU threads per embedding call; 0 = send no option
    embedding_timeout_seconds: float = Field(default=90.0, gt=0)  # one ingest batch of up to 2 texts
    # One question. Above the 9 s local cold load of the model, below the gateway's 45 s, then BM25 only.
    embedding_query_timeout_seconds: float = Field(default=20.0, gt=0)
    # One assistant answer (retrieval and every model attempt; streaming: up to the first token). The gateway gives up
    # at 45 s; the rest is left for the reply to reach it.
    answer_time_budget_seconds: float = Field(default=40.0, gt=0)
    # Blob storage buckets
    kb_container: str = "kb"
    ocr_container: str = "ai-ocr"
    # Blob provider (ADR-0023): "s3" (OCI Object Storage S3 compatibility API, MinIO, AWS).
    # For S3 the containers above are private bucket names. The key pair is an OCI Customer Secret Key from Vault.
    blob_store_provider: str = "s3"
    s3_endpoint_url: str = ""  # e.g. https://<namespace>.compat.objectstorage.<region>.oraclecloud.com
    s3_region: str = "us-east-1"
    s3_path_style: bool = True
    s3_access_key_id: str = ""
    s3_secret_access_key: SecretStr = SecretStr("")
    s3_create_buckets: bool = False  # local MinIO only; cloud buckets come from Terraform

    # External LLM providers (ADR-0013); with an empty key the provider is not used
    deepseek_api_key: str = ""
    deepseek_base_url: str = "https://api.deepseek.com/v1"
    gemini_api_key: str = ""
    gemini_base_url: str = "https://generativelanguage.googleapis.com/v1beta/openai"
    allowed_llm_hosts: str = "api.deepseek.com,generativelanguage.googleapis.com"
    llm_config_path: str = ""  # ConfigMap: per-task model chains (06 §4); empty → built-in default config

    # calls to other services
    clinical_url: str = "http://clinical:8080"
    scheduling_url: str = "http://scheduling:8080"
    document_url: str = "http://document:8080"
    token_endpoint: str = ""  # <issuer>/protocol/openid-connect/token
    client_id: str = "svc-ai"
    client_secret: str = ""
    client_assertion_file: str = ""  # projected ServiceAccount token; preferred over client_secret (IAM-02)

    # Standard exchange uses the existing user audience as a dedicated client identity.
    exchange_client_secret: str = ""  # local only
    exchange_client_assertion_file: str = ""  # separate ServiceAccount binding for the exchange-only client

    daily_token_limit: int = 2_000_000

    @property
    def is_dev(self) -> bool:
        return self.shp_env.strip().lower() in {"dev", "local", "test"}

    @property
    def allowed_llm_host_set(self) -> frozenset[str]:
        return frozenset(h.strip().lower() for h in self.allowed_llm_hosts.split(",") if h.strip())
