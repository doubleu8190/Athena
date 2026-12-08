"""Unit tests for ExecutionMessageWriter, ProjectService, AthenaGuardrailValidator, and RunEventPublisher."""

from __future__ import annotations

import asyncio
from datetime import datetime, timezone
from unittest.mock import AsyncMock, MagicMock

import pytest
from config.athena_guardrail_validator import AthenaGuardrailValidator
from config.athena_properties import (
    AthenaProperties,
    FeishuProperties,
    GuardrailsProperties,
    RedisProperties,
    SandboxProperties,
)
from message.service.execution_message_writer import ExecutionMessageWriter
from project.entity.project_entity import ProjectEntity
from project.model.project_models import CreateProjectRequest, UpdateProjectRequest
from project.service.project_service import ProjectService
from run.service.run_event_publisher import RunEventPublisher
from web.domain_exception import DomainException


def test_execution_message_writer_and_run_event_publisher() -> None:
    repo = MagicMock()
    repo.next_sequence = AsyncMock(return_value=3)
    repo.insert = AsyncMock()

    writer = ExecutionMessageWriter(repo)
    msg = asyncio.run(
        writer.append(
            run_id="r1",
            session_id="s1",
            role="tool",
            parts=[{"type": "text", "text": "ok"}],
            tool_call_id="tc1",
            source_message_id="m1",
            thread_id="t1",
            metadata={"k": "v"},
        )
    )
    assert msg.sequence == 3
    repo.next_sequence.assert_awaited_once_with("s1")
    repo.insert.assert_awaited_once()

    # RunEventPublisher
    ev_repo = MagicMock()
    ev_repo.append = AsyncMock(return_value=7)
    redis = MagicMock()
    redis.publish = AsyncMock()

    pub = RunEventPublisher(ev_repo, redis)
    seq = asyncio.run(pub.publish_persisted("r1", "s1", "run_started", {"a": 1}))
    assert seq == 7
    redis.publish.assert_awaited_once()

    # Redis error swallowed
    redis.publish = AsyncMock(side_effect=RuntimeError("redis down"))
    asyncio.run(pub.publish_ephemeral("r1", {"type": "text_delta"}))

    # No redis
    pub_no_redis = RunEventPublisher(ev_repo, None)
    asyncio.run(pub_no_redis.publish_ephemeral("r1", {"type": "text_delta"}))


def test_project_service_crud() -> None:
    store: dict[str, ProjectEntity] = {}
    repo = MagicMock()

    async def _ins(e: ProjectEntity) -> None:
        store[e.id] = e

    repo.insert = AsyncMock(side_effect=_ins)
    repo.update_entity = AsyncMock(side_effect=_ins)
    repo.select_visible = AsyncMock(side_effect=lambda oid, pid: store.get(pid))
    repo.list_by_owner = AsyncMock(side_effect=lambda oid, offset=0, limit=50: list(store.values()))
    repo.count_by_owner = AsyncMock(side_effect=lambda oid: len(store))
    repo.soft_delete = AsyncMock(side_effect=lambda oid, pid, ts: store.pop(pid, None) is not None)

    svc = ProjectService(repo)
    p1 = asyncio.run(
        svc.create_project(
            "u1",
            CreateProjectRequest(
                name="  Alpha  ",
                description="  desc  ",
                instructions="  rules  ",
                default_skill_ids=["sk_1"],
            ),
        )
    )
    assert p1.name == "Alpha" and p1.default_skill_ids == ["sk_1"]
    assert asyncio.run(svc.list_projects("u1")).total == 1
    assert asyncio.run(svc.get_project("u1", p1.id)).id == p1.id

    with pytest.raises(DomainException):
        asyncio.run(svc.get_project("u1", "proj_missing"))

    p1_upd = asyncio.run(
        svc.update_project(
            "u1",
            p1.id,
            UpdateProjectRequest(
                name="Beta", description=None, instructions="new", default_skill_ids=["sk_2"]
            ),
        )
    )
    assert p1_upd.name == "Beta" and p1_upd.description is None

    with pytest.raises(DomainException):
        asyncio.run(svc.update_project("u1", "proj_missing", UpdateProjectRequest(name="X")))

    asyncio.run(svc.delete_project("u1", p1.id))
    with pytest.raises(DomainException):
        asyncio.run(svc.delete_project("u1", p1.id))


def test_athena_guardrail_validator_all_branches() -> None:
    # Disabled or non-production -> no-op
    AthenaGuardrailValidator(AthenaProperties(env="dev")).validate()
    AthenaGuardrailValidator(
        AthenaProperties(env="production", guardrails=GuardrailsProperties(enabled=False))
    ).validate()

    # auth_mock_enabled in prod
    with pytest.raises(RuntimeError, match="auth_mock_forbidden_in_production"):
        AthenaGuardrailValidator(
            AthenaProperties(env="production", auth_mock_enabled=True)
        ).validate()

    # missing redis
    with pytest.raises(RuntimeError, match="redis_required_in_production"):
        AthenaGuardrailValidator(
            AthenaProperties(
                env="production",
                auth_mock_enabled=False,
                redis=RedisProperties(url=""),
            )
        ).validate()

    # feishu incomplete
    with pytest.raises(RuntimeError, match="feishu_config_incomplete_in_production"):
        AthenaGuardrailValidator(
            AthenaProperties(
                env="production",
                auth_mock_enabled=False,
                redis=RedisProperties(url="redis://localhost:6379/0"),
                feishu=FeishuProperties(enabled=True, app_id="a", app_secret="", redirect_uri=""),
            )
        ).validate()

    # feishu without cookie_secure
    with pytest.raises(RuntimeError, match="cookie_secure_required_in_production"):
        AthenaGuardrailValidator(
            AthenaProperties(
                env="production",
                auth_mock_enabled=False,
                cookie_secure=False,
                redis=RedisProperties(url="redis://localhost:6379/0"),
                feishu=FeishuProperties(enabled=True, app_id="a", app_secret="s", redirect_uri="https://r"),
            )
        ).validate()

    # sandbox not remote
    with pytest.raises(RuntimeError, match="sandbox_remote_required_in_production"):
        AthenaGuardrailValidator(
            AthenaProperties(
                env="production",
                auth_mock_enabled=False,
                cookie_secure=True,
                redis=RedisProperties(url="redis://localhost:6379/0"),
                feishu=FeishuProperties(enabled=False),
                sandbox=SandboxProperties(mode="local"),
            )
        ).validate()

    # sandbox remote missing endpoint/token
    with pytest.raises(RuntimeError, match="sandbox_config_incomplete_in_production"):
        AthenaGuardrailValidator(
            AthenaProperties(
                env="production",
                auth_mock_enabled=False,
                cookie_secure=True,
                redis=RedisProperties(url="redis://localhost:6379/0"),
                feishu=FeishuProperties(enabled=False),
                sandbox=SandboxProperties(mode="remote", endpoint="", auth_token=""),
            )
        ).validate()

    # Fully valid production config
    AthenaGuardrailValidator(
        AthenaProperties(
            env="production",
            auth_mock_enabled=False,
            cookie_secure=True,
            redis=RedisProperties(url="redis://localhost:6379/0"),
            feishu=FeishuProperties(enabled=True, app_id="a", app_secret="s", redirect_uri="https://r"),
            sandbox=SandboxProperties(mode="remote", endpoint="https://sbx", auth_token="tok"),
        )
    ).validate()
