"""AthenaProperties、HttpClientConfig 与 Athena_Infra 默认推导单元测试。"""

from __future__ import annotations

import pytest
from config.athena_guardrail_validator import AthenaGuardrailValidator
from config.athena_properties import AthenaProperties, HttpClientProperties
from config.http_client_config import HttpClientConfig, _resolve_timeout_and_limits


def test_direct_athena_properties_keeps_neutral_defaults() -> None:
    """直接构造 AthenaProperties() 应保持中性/空默认值，避免影响现有单测隔离。"""
    props = AthenaProperties()

    assert props.env == "development"
    assert props.log_level == "INFO"
    assert props.database.url == "postgresql+asyncpg://user:password@127.0.0.1:5432/athena"
    assert props.redis.url == ""
    assert props.mcp.secret_key == ""
    assert props.storage.endpoint == ""
    assert props.storage.access_key == ""
    assert props.storage.secret_key == ""
    assert props.storage.bucket == ""
    assert props.storage.secure is True
    assert props.sandbox.mode == "local"
    assert props.sandbox.endpoint == ""
    assert props.sandbox.auth_token == ""
    assert props.embedding.base_url == ""
    assert props.rerank.base_url == ""
    assert props.ocr.base_url == ""
    assert props.ocr.api_key == ""
    assert props.skill.python_executable == ""
    assert props.skill.temp_root == ""
    assert props.http_client.max_connections == 64


def test_from_environment_derives_athena_infra_defaults_on_localhost() -> None:
    """默认 development 模式下应自动推导 Athena_Infra 的 127.0.0.1 本地开发依赖。"""
    props = AthenaProperties.from_environment({})

    assert props.env == "development"
    assert props.is_production is False
    assert props.log_level == "INFO"
    assert (
        props.database.url
        == "postgresql+asyncpg://athena_dev:U8YYdE7qEHPnrsLDrVgpjqme_XzQQ3r7o_OYH2KGvEE@127.0.0.1:5432/athena_v2"
    )
    assert props.redis.url == "redis://127.0.0.1:6379/0"
    assert props.mcp.secret_key == "ckgccszE8YW/Rlgghn+30a+WcbWRoEo6AVDsmq6nyHk="
    assert props.storage.endpoint == "127.0.0.1:9000"
    assert props.storage.access_key == "athena_minio"
    assert props.storage.secret_key == "HTHG1kdUKzPhb4stReZBCowDqVUluDqDbpzLaa5LSUQ"
    assert props.storage.bucket == "athena-storage-dev"
    assert props.storage.secure is False
    assert props.sandbox.mode == "local"
    assert props.sandbox.endpoint == "http://127.0.0.1:8090"
    assert props.sandbox.auth_token == "t8ky83nDhey2fkzrgKW_wv1IWQm4AHySkQg3RTtlsJs"
    assert props.embedding.base_url == "http://127.0.0.1:11435/v1"
    assert props.embedding.model == "bge-m3"
    assert props.rerank.base_url == "http://127.0.0.1:11436/v1"
    assert props.rerank.model == "qllama/bge-reranker-v2-m3"
    assert props.ocr.base_url == "http://127.0.0.1:8095"
    assert props.ocr.api_key == "Yj-P7-XfGoa68ESbESbyvv1v-5syquKsyyNYHLiU8iM"


def test_from_environment_switches_host_for_docker_compose() -> None:
    """设置 ATHENA_HOST=host.docker.internal 时应统一切换所有基础设施端点主机。"""
    props = AthenaProperties.from_environment({"ATHENA_HOST": "host.docker.internal"})

    assert (
        props.database.url
        == "postgresql+asyncpg://athena_dev:U8YYdE7qEHPnrsLDrVgpjqme_XzQQ3r7o_OYH2KGvEE@host.docker.internal:5432/athena_v2"
    )
    assert props.redis.url == "redis://host.docker.internal:6379/0"
    assert props.storage.endpoint == "host.docker.internal:9000"
    assert props.sandbox.endpoint == "http://host.docker.internal:8090"
    assert props.embedding.base_url == "http://host.docker.internal:11435/v1"
    assert props.rerank.base_url == "http://host.docker.internal:11436/v1"
    assert props.ocr.base_url == "http://host.docker.internal:8095"


def test_from_environment_supports_explicit_overrides() -> None:
    """单项 ATHENA_* 环境变量应覆盖默认推导，包括空值禁用 rerank min_score。"""
    props = AthenaProperties.from_environment(
        {
            "ATHENA_HOST": "host.docker.internal",
            "ATHENA_LOG_LEVEL": "DEBUG",
            "ATHENA_DATABASE_URL": "postgresql+asyncpg://custom:pw@db.internal:5432/custom_db",
            "ATHENA_STORAGE_SECURE": "true",
            "ATHENA_RERANK_MIN_SCORE": "",
            "ATHENA_SKILL_PYTHON_EXECUTABLE": "/opt/venv/bin/python",
            "ATHENA_SKILL_TEMP_ROOT": "/app/var/skill-executions",
            "ATHENA_HTTP_CLIENT_MAX_CONNECTIONS": "128",
            "ATHENA_HTTP_CLIENT_MAX_KEEPALIVE_CONNECTIONS": "48",
            "ATHENA_HTTP_CLIENT_CONNECT_TIMEOUT_SECONDS": "5.5",
            "ATHENA_HTTP_CLIENT_READ_TIMEOUT_SECONDS": "90.0",
            "ATHENA_HTTP_CLIENT_WRITE_TIMEOUT_SECONDS": "25.0",
            "ATHENA_HTTP_CLIENT_POOL_TIMEOUT_SECONDS": "8.0",
        }
    )

    assert props.log_level == "DEBUG"
    assert props.database.url == "postgresql+asyncpg://custom:pw@db.internal:5432/custom_db"
    assert props.storage.secure is True
    assert props.rerank.min_score is None
    assert props.skill.python_executable == "/opt/venv/bin/python"
    assert props.skill.temp_root == "/app/var/skill-executions"
    assert props.http_client.max_connections == 128
    assert props.http_client.max_keepalive_connections == 48
    assert props.http_client.connect_timeout_seconds == 5.5
    assert props.http_client.read_timeout_seconds == 90.0
    assert props.http_client.write_timeout_seconds == 25.0
    assert props.http_client.pool_timeout_seconds == 8.0


def test_from_environment_production_isolates_dev_defaults_and_triggers_guardrail() -> None:
    """production 模式严禁注入任何开发默认凭据或端点，并由护栏校验器 Fail-Fast 阻断。"""
    props = AthenaProperties.from_environment(
        {
            "ATHENA_ENV": "production",
            "ATHENA_HOST": "host.docker.internal",
        }
    )

    assert props.is_production is True
    assert props.database.url == ""
    assert props.redis.url == ""
    assert props.mcp.secret_key == ""
    assert props.storage.endpoint == ""
    assert props.storage.access_key == ""
    assert props.storage.secret_key == ""
    assert props.storage.bucket == ""
    assert props.storage.secure is True
    assert props.sandbox.endpoint == ""
    assert props.sandbox.auth_token == ""
    assert props.embedding.base_url == ""
    assert props.rerank.base_url == ""
    assert props.ocr.base_url == ""
    assert props.ocr.api_key == ""

    with pytest.raises(RuntimeError, match="redis_required_in_production"):
        AthenaGuardrailValidator(props).validate()


def test_http_client_config_applies_custom_http_properties() -> None:
    """HttpClientConfig 传入自定义 HttpClientProperties 时应正确应用连接池与分段超时。"""
    http_props = HttpClientProperties(
        max_connections=100,
        max_keepalive_connections=40,
        connect_timeout_seconds=7.5,
        read_timeout_seconds=45.0,
        write_timeout_seconds=20.0,
        pool_timeout_seconds=12.0,
    )

    timeout, limits = _resolve_timeout_and_limits(
        timeout_seconds=30.0,
        http_props=http_props,
        default_max_connections=64,
        default_max_keepalive=32,
    )
    assert timeout.connect == 7.5
    assert timeout.read == 45.0
    assert timeout.write == 20.0
    assert timeout.pool == 12.0
    assert limits.max_connections == 100
    assert limits.max_keepalive_connections == 40

    async_client = HttpClientConfig.create_async_client(http_props=http_props)
    sync_client = HttpClientConfig.create_sync_client(http_props=http_props)
    try:
        assert async_client.timeout.connect == 7.5
        assert async_client.timeout.read == 45.0
        assert async_client.timeout.write == 20.0
        assert async_client.timeout.pool == 12.0

        assert sync_client.timeout.connect == 7.5
        assert sync_client.timeout.read == 45.0
        assert sync_client.timeout.write == 20.0
        assert sync_client.timeout.pool == 12.0
    finally:
        sync_client.close()
