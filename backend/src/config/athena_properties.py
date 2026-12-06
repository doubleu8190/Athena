"""统一全局配置属性模型（对应 com.athena.config.AthenaProperties）。"""

from __future__ import annotations

import os
from collections.abc import Mapping

from pydantic import BaseModel, Field


def _env(source: Mapping[str, str], key: str, default: str = "") -> str:
    val = source.get(key)
    return val.strip() if val is not None and val.strip() else default


def _env_bool(source: Mapping[str, str], key: str, default: bool = False) -> bool:
    raw = source.get(key)
    if raw is None or not raw.strip():
        return default
    return raw.strip().lower() in {"1", "true", "yes", "on"}


def _env_int(source: Mapping[str, str], key: str, default: int) -> int:
    raw = source.get(key)
    if raw is None or not raw.strip():
        return default
    try:
        return int(raw.strip())
    except ValueError:
        return default


def _env_float(source: Mapping[str, str], key: str, default: float) -> float:
    raw = source.get(key)
    if raw is None or not raw.strip():
        return default
    try:
        return float(raw.strip())
    except ValueError:
        return default


class DatabaseProperties(BaseModel):
    url: str = "postgresql+asyncpg://user:password@127.0.0.1:5432/athena"
    pool_size: int = 5
    max_overflow: int = 10


class RedisProperties(BaseModel):
    url: str = ""


class FeishuProperties(BaseModel):
    enabled: bool = False
    app_id: str = ""
    app_secret: str = ""
    redirect_uri: str = ""
    base_url: str = "https://open.feishu.cn"


class McpProperties(BaseModel):
    secret_key: str = ""
    secret_key_version: int = 1
    stdio_base_env_names: str = ""


class StorageProperties(BaseModel):
    endpoint: str = ""
    access_key: str = ""
    secret_key: str = ""
    bucket: str = ""
    secure: bool = True


class EmbeddingProperties(BaseModel):
    base_url: str = ""
    api_key: str = ""
    model: str = "BAAI/bge-m3"
    dimensions: int = 1024
    send_dimensions: bool = True
    timeout_seconds: float = 30.0
    batch_size: int = 32


class RerankProperties(BaseModel):
    base_url: str = ""
    api_key: str = ""
    model: str = "BAAI/bge-reranker-v2-m3"
    candidate_limit: int = 32
    min_score: float | None = 0.2
    timeout_seconds: float = 15.0
    max_retries: int = 1


class OcrProperties(BaseModel):
    base_url: str = ""
    api_key: str = ""
    timeout_seconds: float = 120.0
    max_pages_per_batch: int = 20
    min_text_chars: int = 20


class SandboxProperties(BaseModel):
    mode: str = "local"
    endpoint: str = ""
    auth_token: str = ""
    tool_enabled: bool = True
    tool_requires_approval: bool = True
    timeout_seconds: int = 60
    max_timeout_seconds: int = 180
    max_input_total_bytes: int = 30 * 1024 * 1024
    max_artifacts: int = 10
    max_artifact_bytes: int = 20 * 1024 * 1024
    max_artifacts_total_bytes: int = 50 * 1024 * 1024


class RunWorkerProperties(BaseModel):
    enabled: bool = True
    concurrency: int = 4
    lease_seconds: int = 30
    heartbeat_seconds: int = 5
    execution_seconds: int = 300
    cancel_poll_seconds: int = 1
    queue_poll_seconds: int = 1
    reclaim_seconds: int = 5
    tool_timeout_seconds: int = 30
    tool_concurrency: int = 4


class KnowledgeWorkerProperties(BaseModel):
    enabled: bool = True
    concurrency: int = 2
    owner_concurrency: int = 2
    semantic_min_score: float = 0.35


class WorkersProperties(BaseModel):
    run: RunWorkerProperties = Field(default_factory=RunWorkerProperties)
    knowledge: KnowledgeWorkerProperties = Field(default_factory=KnowledgeWorkerProperties)


class GuardrailsProperties(BaseModel):
    enabled: bool = True


class SecurityProperties(BaseModel):
    identity_bound_params: dict[str, str] = Field(
        default_factory=lambda: {
            "operator_no": "employee_no",
            "auditor_no": "employee_no",
            "applicant_no": "employee_no",
            "requester_no": "employee_no",
        }
    )
    identity_spoofing_policy: str = "override"


class AthenaProperties(BaseModel):
    """汇总全部 ATHENA_* 环境变量的根配置对象。"""

    env: str = "development"
    cookie_secure: bool = False
    public_origin: str = ""
    auth_mock_enabled: bool = False
    database: DatabaseProperties = Field(default_factory=DatabaseProperties)
    redis: RedisProperties = Field(default_factory=RedisProperties)
    feishu: FeishuProperties = Field(default_factory=FeishuProperties)
    mcp: McpProperties = Field(default_factory=McpProperties)
    storage: StorageProperties = Field(default_factory=StorageProperties)
    embedding: EmbeddingProperties = Field(default_factory=EmbeddingProperties)
    rerank: RerankProperties = Field(default_factory=RerankProperties)
    ocr: OcrProperties = Field(default_factory=OcrProperties)
    sandbox: SandboxProperties = Field(default_factory=SandboxProperties)
    workers: WorkersProperties = Field(default_factory=WorkersProperties)
    guardrails: GuardrailsProperties = Field(default_factory=GuardrailsProperties)
    security: SecurityProperties = Field(default_factory=SecurityProperties)

    @property
    def is_production(self) -> bool:
        return self.env.strip().lower() == "production"

    @classmethod
    def from_environment(cls, environ: Mapping[str, str] | None = None) -> AthenaProperties:
        src = os.environ if environ is None else environ
        raw_min_score = src.get("ATHENA_RERANK_MIN_SCORE")
        rerank_min_score: float | None = (
            None
            if raw_min_score is not None and not raw_min_score.strip()
            else _env_float(src, "ATHENA_RERANK_MIN_SCORE", 0.2)
        )
        return cls(
            env=_env(src, "ATHENA_ENV", "development"),
            cookie_secure=_env_bool(src, "ATHENA_COOKIE_SECURE", False),
            public_origin=_env(src, "ATHENA_PUBLIC_ORIGIN", ""),
            auth_mock_enabled=_env_bool(src, "ATHENA_AUTH_MOCK_ENABLED", False),
            database=DatabaseProperties(
                url=_env(
                    src,
                    "ATHENA_DATABASE_URL",
                    "postgresql+asyncpg://user:password@127.0.0.1:5432/athena",
                ),
                pool_size=_env_int(src, "ATHENA_DATABASE_POOL_SIZE", 5),
                max_overflow=_env_int(src, "ATHENA_DATABASE_MAX_OVERFLOW", 10),
            ),
            redis=RedisProperties(url=_env(src, "ATHENA_REDIS_URL", "")),
            feishu=FeishuProperties(
                enabled=_env_bool(src, "ATHENA_FEISHU_ENABLED", False),
                app_id=_env(src, "ATHENA_FEISHU_APP_ID", ""),
                app_secret=_env(src, "ATHENA_FEISHU_APP_SECRET", ""),
                redirect_uri=_env(src, "ATHENA_FEISHU_REDIRECT_URI", ""),
                base_url=_env(src, "ATHENA_FEISHU_BASE_URL", "https://open.feishu.cn"),
            ),
            mcp=McpProperties(
                secret_key=_env(src, "ATHENA_MCP_SECRET_KEY", ""),
                secret_key_version=_env_int(src, "ATHENA_MCP_SECRET_KEY_VERSION", 1),
                stdio_base_env_names=_env(src, "ATHENA_MCP_STDIO_BASE_ENV_NAMES", ""),
            ),
            storage=StorageProperties(
                endpoint=_env(src, "ATHENA_STORAGE_ENDPOINT", ""),
                access_key=_env(src, "ATHENA_STORAGE_ACCESS_KEY", ""),
                secret_key=_env(src, "ATHENA_STORAGE_SECRET_KEY", ""),
                bucket=_env(src, "ATHENA_STORAGE_BUCKET", ""),
                secure=_env_bool(src, "ATHENA_STORAGE_SECURE", True),
            ),
            embedding=EmbeddingProperties(
                base_url=_env(src, "ATHENA_EMBEDDING_BASE_URL", ""),
                api_key=_env(src, "ATHENA_EMBEDDING_API_KEY", ""),
                model=_env(src, "ATHENA_EMBEDDING_MODEL", "BAAI/bge-m3"),
                dimensions=_env_int(src, "ATHENA_EMBEDDING_DIMENSIONS", 1024),
                send_dimensions=_env_bool(src, "ATHENA_EMBEDDING_SEND_DIMENSIONS", True),
                timeout_seconds=_env_float(src, "ATHENA_EMBEDDING_TIMEOUT_SECONDS", 30.0),
                batch_size=_env_int(src, "ATHENA_EMBEDDING_BATCH_SIZE", 32),
            ),
            rerank=RerankProperties(
                base_url=_env(src, "ATHENA_RERANK_BASE_URL", ""),
                api_key=_env(src, "ATHENA_RERANK_API_KEY", ""),
                model=_env(src, "ATHENA_RERANK_MODEL", "BAAI/bge-reranker-v2-m3"),
                candidate_limit=_env_int(src, "ATHENA_RERANK_CANDIDATE_LIMIT", 32),
                min_score=rerank_min_score,
                timeout_seconds=_env_float(src, "ATHENA_RERANK_TIMEOUT_SECONDS", 15.0),
                max_retries=_env_int(src, "ATHENA_RERANK_MAX_RETRIES", 1),
            ),
            ocr=OcrProperties(
                base_url=_env(src, "ATHENA_OCR_BASE_URL", ""),
                api_key=_env(src, "ATHENA_OCR_API_KEY", ""),
                timeout_seconds=_env_float(src, "ATHENA_OCR_TIMEOUT_SECONDS", 120.0),
                max_pages_per_batch=max(1, _env_int(src, "ATHENA_OCR_MAX_PAGES_PER_BATCH", 20)),
                min_text_chars=max(0, _env_int(src, "ATHENA_OCR_MIN_TEXT_CHARS", 20)),
            ),
            sandbox=SandboxProperties(
                mode=_env(src, "ATHENA_SANDBOX_MODE", "local"),
                endpoint=_env(src, "ATHENA_SANDBOX_ENDPOINT", ""),
                auth_token=_env(src, "ATHENA_SANDBOX_AUTH_TOKEN", ""),
                tool_enabled=_env_bool(src, "ATHENA_SANDBOX_TOOL_ENABLED", True),
                tool_requires_approval=_env_bool(
                    src, "ATHENA_SANDBOX_TOOL_REQUIRES_APPROVAL", True
                ),
                timeout_seconds=_env_int(src, "ATHENA_SANDBOX_TIMEOUT_SECONDS", 60),
                max_timeout_seconds=_env_int(src, "ATHENA_SANDBOX_MAX_TIMEOUT_SECONDS", 180),
                max_input_total_bytes=_env_int(
                    src, "ATHENA_SANDBOX_MAX_INPUT_TOTAL_BYTES", 30 * 1024 * 1024
                ),
                max_artifacts=_env_int(src, "ATHENA_SANDBOX_MAX_ARTIFACTS", 10),
                max_artifact_bytes=_env_int(
                    src, "ATHENA_SANDBOX_MAX_ARTIFACT_BYTES", 20 * 1024 * 1024
                ),
                max_artifacts_total_bytes=_env_int(
                    src, "ATHENA_SANDBOX_MAX_ARTIFACTS_TOTAL_BYTES", 50 * 1024 * 1024
                ),
            ),
            workers=WorkersProperties(
                run=RunWorkerProperties(
                    enabled=_env_bool(src, "ATHENA_RUN_WORKER_ENABLED", True),
                    concurrency=_env_int(src, "ATHENA_RUN_WORKER_CONCURRENCY", 4),
                    lease_seconds=_env_int(src, "ATHENA_RUN_LEASE_SECONDS", 30),
                    heartbeat_seconds=_env_int(src, "ATHENA_RUN_HEARTBEAT_SECONDS", 5),
                    execution_seconds=_env_int(src, "ATHENA_RUN_EXECUTION_SECONDS", 300),
                    cancel_poll_seconds=_env_int(src, "ATHENA_RUN_CANCEL_POLL_SECONDS", 1),
                    queue_poll_seconds=_env_int(src, "ATHENA_RUN_QUEUE_POLL_SECONDS", 1),
                    reclaim_seconds=_env_int(src, "ATHENA_RUN_RECLAIM_SECONDS", 5),
                    tool_timeout_seconds=_env_int(src, "ATHENA_RUN_TOOL_TIMEOUT_SECONDS", 30),
                    tool_concurrency=_env_int(src, "ATHENA_RUN_TOOL_CONCURRENCY", 4),
                ),
                knowledge=KnowledgeWorkerProperties(
                    enabled=_env_bool(src, "ATHENA_KNOWLEDGE_WORKER_ENABLED", True),
                    concurrency=_env_int(src, "ATHENA_KNOWLEDGE_WORKER_CONCURRENCY", 2),
                    owner_concurrency=_env_int(src, "ATHENA_KNOWLEDGE_OWNER_CONCURRENCY", 2),
                    semantic_min_score=_env_float(src, "ATHENA_KNOWLEDGE_SEMANTIC_MIN_SCORE", 0.35),
                ),
            ),
            guardrails=GuardrailsProperties(
                enabled=_env_bool(src, "ATHENA_GUARDRAILS_ENABLED", True),
            ),
            security=SecurityProperties(
                identity_spoofing_policy=_env(
                    src, "ATHENA_SECURITY_IDENTITY_SPOOFING_POLICY", "override"
                ),
            ),
        )
