"""Docker E2E 后端 6 项缺陷修复回归测试。"""

from __future__ import annotations

from collections.abc import Callable
from datetime import UTC, datetime
from types import SimpleNamespace
from typing import Any
from unittest.mock import AsyncMock

import pytest
from fastapi import FastAPI, Request, Response
from fastapi.testclient import TestClient
from knowledge.api.project_knowledge_api import build_project_knowledge_router
from knowledge.entity.knowledge_base_entity import KnowledgeBaseEntity
from knowledge.entity.knowledge_document_version_entity import KnowledgeDocumentVersionEntity
from knowledge.entity.knowledge_job_entity import KnowledgeJobEntity
from knowledge.entity.knowledge_source_entity import KnowledgeSourceEntity
from knowledge.entity.project_knowledge_base_entity import ProjectKnowledgeBaseEntity
from knowledge.model.knowledge_models import CreateTextDocumentRequest
from knowledge.service.knowledge_document_service import KnowledgeDocumentService
from knowledge.service.knowledge_service import KnowledgeService
from llm.entity.llm_compression_policy_version_entity import LlmCompressionPolicyVersionEntity
from llm.entity.llm_current_compression_policy_entity import LlmCurrentCompressionPolicyEntity
from llm.entity.llm_default_model_profile_entity import LlmDefaultModelProfileEntity
from llm.entity.llm_model_profile_version_entity import LlmModelProfileVersionEntity
from llm.model.llm_models import CompressionPolicyRequest, CreateModelProfileRequest
from llm.repository.llm_current_compression_policy_repository import (
    LlmCurrentCompressionPolicyRepository,
)
from llm.repository.llm_default_model_profile_repository import LlmDefaultModelProfileRepository
from llm.service.model_profile_service import ModelProfileService
from message.entity.conversation_message_entity import ConversationMessageEntity
from run.entity.run_entity import RunEntity
from run.entity.run_reasoning_round_entity import RunRequestEntity
from run.model.run_models import RunSubmitRequest
from run.repository.run_repository import RunRepository
from run.service.run_service import RunService
from security.model.auth_context import AuthContext
from security.model.auth_user import AuthUser
from security.model.user_role import UserRole
from session.entity.session_entity import SessionEntity
from skill.entity.skill_entity import SkillEntity
from skill.entity.skill_version_entity import SkillVersionEntity
from skill.model.skill_models import CreateMarkdownSkillRequest
from skill.repository.skill_repository import SkillRepository
from skill.service.skill_service import SkillService
from sqlalchemy.dialects.postgresql import JSONB
from web.domain_exception import DomainException


class _FakeSession:
    def __init__(self) -> None:
        self.ops: list[tuple[str, object]] = []
        self.get_calls: list[tuple[object, object]] = []

    async def __aenter__(self) -> _FakeSession:
        return self

    async def __aexit__(self, *args: object) -> None:
        return None

    def begin(self) -> _FakeSession:
        return self

    def add(self, obj: object) -> None:
        snapshot = getattr(obj, "active_version_id", None)
        self.ops.append(("add", (type(obj).__name__, snapshot)))

    async def merge(self, obj: object) -> object:
        self.ops.append(("merge", type(obj).__name__))
        return obj

    async def flush(self) -> None:
        self.ops.append(("flush", None))

    async def get(self, model: object, key: object) -> None:
        self.get_calls.append((model, key))
        return None


def _make_sessionmaker(session: _FakeSession) -> Callable[[], _FakeSession]:
    return lambda: session


def _make_auth_ctx(user_id: str, role: UserRole) -> AuthContext:
    now = datetime.now(UTC)
    return AuthContext(
        user=AuthUser(
            id=user_id,
            email=f"{user_id}@example.com",
            display_name=user_id,
            status="active",
            role=role,
            auth_provider="local",
            avatar_url=None,
            job_title=None,
            created_at=now,
            updated_at=now,
        ),
        session_id="asess_1",
    )


@pytest.mark.anyio
async def test_singleton_id_uses_integer_one() -> None:
    session = _FakeSession()
    default_repository = LlmDefaultModelProfileRepository(_make_sessionmaker(session))  # type: ignore[arg-type]
    policy_repository = LlmCurrentCompressionPolicyRepository(_make_sessionmaker(session))  # type: ignore[arg-type]

    await default_repository.get_default()
    await policy_repository.get_current()

    assert session.get_calls[0][1] == 1
    assert session.get_calls[1][1] == 1

    upserted_defaults: list[LlmDefaultModelProfileEntity] = []
    upserted_policies: list[LlmCurrentCompressionPolicyEntity] = []

    profile_row = SimpleNamespace(
        profile_id="llm_1",
        id="llmv_1",
        version=1,
        name="gpt-4o",
        model="gpt-4o",
        base_url="https://api.example.com/v1",
        scenario_label=None,
        tokenizer_encoding="o200k_base",
        context_window_tokens=128000,
        max_output_tokens=4096,
        temperature=0.2,
        request_timeout_seconds=60,
        max_concurrency=4,
        supports_stream=True,
        supports_tools=True,
        supports_parallel_tool_calls=True,
        supports_vision=False,
        enabled=True,
        created_at=datetime.now(UTC),
    )
    fake_profile_repository = SimpleNamespace(
        select_latest_by_profile_id=AsyncMock(return_value=profile_row),
    )
    fake_default_repository = SimpleNamespace(
        upsert=AsyncMock(side_effect=lambda e: upserted_defaults.append(e)),
    )
    fake_policy_repository = SimpleNamespace(
        next_version=AsyncMock(return_value=1),
        insert=AsyncMock(),
    )
    fake_current_policy_repository = SimpleNamespace(
        upsert=AsyncMock(side_effect=lambda e: upserted_policies.append(e)),
    )
    svc = ModelProfileService(
        fake_profile_repository,  # type: ignore[arg-type]
        fake_default_repository,  # type: ignore[arg-type]
        fake_policy_repository,  # type: ignore[arg-type]
        fake_current_policy_repository,  # type: ignore[arg-type]
        secret_cipher=None,
    )
    admin_ctx = _make_auth_ctx("u_admin", UserRole.SUPER_ADMIN)

    await svc.set_default_profile(admin_ctx, "llm_1")
    await svc.save_compression_policy(
        admin_ctx,
        CompressionPolicyRequest(
            compression_model_profile_id="llm_1",
            trigger_tokens=64000,
            recent_ratio=0.5,
            recent_token_cap=8000,
            summary_ratio=0.2,
            summary_token_cap=2000,
        ),
    )

    assert upserted_defaults[0].singleton_id == 1
    assert upserted_policies[0].singleton_id == 1


@pytest.mark.anyio
async def test_create_profile_and_compression_policy_populate_not_null_columns() -> None:
    inserted_profiles: list[LlmModelProfileVersionEntity] = []
    inserted_policies: list[LlmCompressionPolicyVersionEntity] = []

    fake_cipher = SimpleNamespace(
        seal=lambda pid, purpose, payload: SimpleNamespace(
            ciphertext=b"cipher", nonce=b"0123456789ab", key_version=1
        )
    )
    fake_profile_repository = SimpleNamespace(
        insert=AsyncMock(side_effect=lambda e: inserted_profiles.append(e)),
        select_latest_by_profile_id=AsyncMock(
            side_effect=lambda pid: inserted_profiles[-1] if inserted_profiles else None
        ),
    )
    fake_default_repository = SimpleNamespace(upsert=AsyncMock())
    fake_policy_repository = SimpleNamespace(
        next_version=AsyncMock(return_value=1),
        insert=AsyncMock(side_effect=lambda e: inserted_policies.append(e)),
    )
    fake_current_policy_repository = SimpleNamespace(upsert=AsyncMock())

    svc = ModelProfileService(
        fake_profile_repository,  # type: ignore[arg-type]
        fake_default_repository,  # type: ignore[arg-type]
        fake_policy_repository,  # type: ignore[arg-type]
        fake_current_policy_repository,  # type: ignore[arg-type]
        secret_cipher=fake_cipher,  # type: ignore[arg-type]
    )
    admin_ctx = _make_auth_ctx("u_admin", UserRole.SUPER_ADMIN)

    await svc.create_profile(
        admin_ctx,
        CreateModelProfileRequest(
            name="Test Model",
            model="gpt-4o",
            base_url="https://api.example.com/v1",
            api_key="sk-test-1234",
            tokenizer_encoding="o200k_base",
            context_window_tokens=128000,
            max_output_tokens=4096,
            request_timeout_seconds=60,
            max_concurrency=4,
            supports_stream=True,
            supports_tools=True,
            supports_parallel_tool_calls=True,
            supports_vision=False,
            enabled=True,
        ),
    )

    assert len(inserted_profiles) == 1
    prof = inserted_profiles[0]
    assert prof.protocol == "chat_completions"
    assert prof.updated_at is not None
    assert prof.updated_at == prof.created_at

    await svc.save_compression_policy(
        admin_ctx,
        CompressionPolicyRequest(
            compression_model_profile_id=prof.id,
            trigger_tokens=64000,
            recent_ratio=0.5,
            recent_token_cap=8000,
            summary_ratio=0.2,
            summary_token_cap=2000,
        ),
    )
    assert len(inserted_policies) == 1
    pol = inserted_policies[0]
    assert pol.compression_model_profile_id == prof.id
    assert pol.trigger_tokens == 64000
    assert pol.recent_ratio == 0.5
    assert pol.recent_token_cap == 8000
    assert pol.summary_ratio == 0.2


@pytest.mark.anyio
async def test_submit_run_sets_non_null_context_turn_id() -> None:
    inserted_msgs: list[ConversationMessageEntity] = []
    sess = SimpleNamespace(next_message_sequence=1, updated_at=datetime.now(UTC))

    svc = RunService(
        run_repository=SimpleNamespace(insert=AsyncMock()),  # type: ignore[arg-type]
        run_request_repository=SimpleNamespace(  # type: ignore[arg-type]
            select_by_key=AsyncMock(return_value=None),
            insert=AsyncMock(),
        ),
        run_event_repository=SimpleNamespace(),  # type: ignore[arg-type]
        tool_call_repository=SimpleNamespace(),  # type: ignore[arg-type]
        input_request_repository=SimpleNamespace(),  # type: ignore[arg-type]
        reasoning_repository=SimpleNamespace(),  # type: ignore[arg-type]
        session_repository=SimpleNamespace(  # type: ignore[arg-type]
            select_visible=AsyncMock(return_value=sess),
            update_entity=AsyncMock(),
        ),
        conversation_message_repository=SimpleNamespace(  # type: ignore[arg-type]
            insert=AsyncMock(side_effect=lambda m: inserted_msgs.append(m))
        ),
        profile_repository=None,
        default_profile_repository=None,
    )

    resp = await svc.submit_run(
        "sess_1",
        "u_1",
        RunSubmitRequest(request_id="req_1", text="hello"),
    )

    assert len(inserted_msgs) == 1
    msg = inserted_msgs[0]
    assert msg.context_turn_id == resp.id
    assert msg.run_id == resp.id


@pytest.mark.anyio
async def test_submit_run_requires_configured_model_and_populates_prompt_versions() -> None:
    sess = SimpleNamespace(next_message_sequence=1, updated_at=datetime.now(UTC))
    unconfigured_svc = RunService(
        run_repository=SimpleNamespace(insert=AsyncMock()),  # type: ignore[arg-type]
        run_request_repository=SimpleNamespace(  # type: ignore[arg-type]
            select_by_key=AsyncMock(return_value=None),
            insert=AsyncMock(),
        ),
        run_event_repository=SimpleNamespace(),  # type: ignore[arg-type]
        tool_call_repository=SimpleNamespace(),  # type: ignore[arg-type]
        input_request_repository=SimpleNamespace(),  # type: ignore[arg-type]
        reasoning_repository=SimpleNamespace(),  # type: ignore[arg-type]
        session_repository=SimpleNamespace(  # type: ignore[arg-type]
            select_visible=AsyncMock(return_value=sess),
            update_entity=AsyncMock(),
        ),
        conversation_message_repository=SimpleNamespace(insert=AsyncMock()),  # type: ignore[arg-type]
        profile_repository=SimpleNamespace(  # type: ignore[arg-type]
            select_by_id=AsyncMock(return_value=None),
            select_latest_by_profile_id=AsyncMock(return_value=None),
        ),
        default_profile_repository=SimpleNamespace(  # type: ignore[arg-type]
            get_default=AsyncMock(return_value=None)
        ),
    )

    with pytest.raises(DomainException) as exc_info:
        await unconfigured_svc.submit_run(
            "sess_1",
            "u_1",
            RunSubmitRequest(request_id="req_unconfigured", text="hello"),
        )
    assert exc_info.value.status_code == 409
    assert exc_info.value.code == "default_model_not_configured"

    inserted_runs: list[RunEntity] = []
    inserted_requests: list[RunRequestEntity] = []
    profile_row = SimpleNamespace(
        id="llmv_1",
        profile_id="llm_1",
        model="gpt-4o",
        name="Default Model",
        scenario_label=None,
        supports_vision=False,
        version=1,
        enabled=True,
    )
    configured_svc = RunService(
        run_repository=SimpleNamespace(  # type: ignore[arg-type]
            insert=AsyncMock(side_effect=lambda r: inserted_runs.append(r))
        ),
        run_request_repository=SimpleNamespace(  # type: ignore[arg-type]
            select_by_key=AsyncMock(return_value=None),
            insert=AsyncMock(side_effect=lambda rq: inserted_requests.append(rq)),
        ),
        run_event_repository=SimpleNamespace(),  # type: ignore[arg-type]
        tool_call_repository=SimpleNamespace(),  # type: ignore[arg-type]
        input_request_repository=SimpleNamespace(),  # type: ignore[arg-type]
        reasoning_repository=SimpleNamespace(),  # type: ignore[arg-type]
        session_repository=SimpleNamespace(  # type: ignore[arg-type]
            select_visible=AsyncMock(return_value=sess),
            update_entity=AsyncMock(),
        ),
        conversation_message_repository=SimpleNamespace(insert=AsyncMock()),  # type: ignore[arg-type]
        profile_repository=SimpleNamespace(  # type: ignore[arg-type]
            select_by_id=AsyncMock(return_value=None),
            select_latest_by_profile_id=AsyncMock(return_value=profile_row),
        ),
        default_profile_repository=SimpleNamespace(  # type: ignore[arg-type]
            get_default=AsyncMock(return_value=SimpleNamespace(profile_id="llm_1"))
        ),
        system_prompt_service=SimpleNamespace(  # type: ignore[arg-type]
            resolve_active_version_id=AsyncMock(side_effect=lambda k: f"spv_{k}")
        ),
    )

    resp = await configured_svc.submit_run(
        "sess_1",
        "u_1",
        RunSubmitRequest(request_id="req_ok", text="hello"),
    )
    assert len(inserted_runs) == 1
    assert inserted_runs[0].model_config_version_id == "llmv_1"
    assert inserted_runs[0].main_prompt_version_id == "spv_main"
    assert inserted_runs[0].compression_prompt_version_id == "spv_compression"
    assert len(inserted_requests) == 1
    assert inserted_requests[0].operation == "submit"
    assert len(inserted_requests[0].fingerprint) == 64
    assert inserted_requests[0].result == {"run_id": resp.id}


@pytest.mark.anyio
async def test_run_repository_insert_submission_single_transaction_order() -> None:
    session = _FakeSession()
    repository = RunRepository(_make_sessionmaker(session))  # type: ignore[arg-type]
    now = datetime.now(UTC)
    sess = SessionEntity(
        id="sess_1",
        owner_id="u_1",
        title="t",
        next_message_sequence=2,
        created_at=now,
        updated_at=now,
    )
    msg = ConversationMessageEntity(
        id="cmsg_1",
        session_id="sess_1",
        sequence=1,
        role="user",
        parts=[{"type": "text", "text": "hi"}],
        context_turn_id="run_1",
        run_id="run_1",
        created_at=now,
    )
    run = RunEntity(
        id="run_1",
        session_id="sess_1",
        owner_id="u_1",
        status="queued",
        trigger_message_id="cmsg_1",
        context_cutoff_sequence=0,
        queued_at=now,
        created_at=now,
        updated_at=now,
    )
    req_entity = RunRequestEntity(
        id="rreq_1",
        session_id="sess_1",
        owner_id="u_1",
        request_id="req_1",
        run_id="run_1",
        created_at=now,
    )

    await repository.insert_submission(sess, msg, run, req_entity)

    assert session.ops == [
        ("merge", "SessionEntity"),
        ("add", ("RunEntity", None)),
        ("flush", None),
        ("add", ("ConversationMessageEntity", None)),
        ("add", ("RunRequestEntity", None)),
    ]


@pytest.mark.anyio
async def test_create_text_document_populates_storage_key_and_puts_bytes() -> None:
    inserted_sources: list[KnowledgeSourceEntity] = []
    inserted_versions: list[KnowledgeDocumentVersionEntity] = []
    inserted_jobs: list[KnowledgeJobEntity] = []
    put_calls: list[tuple[str, bytes, str]] = []

    async def fake_put_bytes(key: str, data: bytes, media_type: str) -> None:
        put_calls.append((key, data, media_type))

    svc = KnowledgeDocumentService(
        knowledge_service=SimpleNamespace(  # type: ignore[arg-type]
            require_manageable_base=AsyncMock(return_value=SimpleNamespace(id="kb_1"))
        ),
        document_repository=SimpleNamespace(  # type: ignore[arg-type]
            insert=AsyncMock(),
            update_entity=AsyncMock(),
        ),
        version_repository=SimpleNamespace(  # type: ignore[arg-type]
            insert=AsyncMock(side_effect=lambda v: inserted_versions.append(v))
        ),
        source_repository=SimpleNamespace(  # type: ignore[arg-type]
            insert=AsyncMock(side_effect=lambda s: inserted_sources.append(s))
        ),
        job_repository=SimpleNamespace(  # type: ignore[arg-type]
            insert=AsyncMock(side_effect=lambda j: inserted_jobs.append(j))
        ),
        embedding_client=SimpleNamespace(profile_id="emb_1"),  # type: ignore[arg-type]
        storage=SimpleNamespace(put_bytes=AsyncMock(side_effect=fake_put_bytes)),  # type: ignore[arg-type]
    )

    await svc.create_text_document(
        "u_1",
        "kb_1",
        CreateTextDocumentRequest(title="测试文档", text="hello knowledge"),
    )

    assert len(inserted_sources) == 1
    src = inserted_sources[0]
    assert src.storage_key
    assert src.filename == "测试文档.txt"
    assert src.media_type == "text/plain; charset=utf-8"
    assert len(inserted_versions) == 1
    assert inserted_versions[0].owner_id == "u_1"
    assert inserted_versions[0].content_hash == src.sha256
    assert len(inserted_jobs) == 1
    assert inserted_jobs[0].owner_id == "u_1"
    assert inserted_jobs[0].version_id == inserted_versions[0].id
    assert inserted_jobs[0].next_attempt_at == inserted_jobs[0].created_at
    assert len(put_calls) == 1
    assert put_calls[0][0] == src.storage_key
    assert put_calls[0][1] == b"hello knowledge"


@pytest.mark.anyio
async def test_skill_repository_two_phase_insert_avoids_fk_cycle() -> None:
    session = _FakeSession()
    repository = SkillRepository(_make_sessionmaker(session))  # type: ignore[arg-type]
    now = datetime.now(UTC)
    skill = SkillEntity(
        id="sk_1",
        slug="test-skill",
        visibility_scope="personal",
        owner_id="u_1",
        owner_department_id=None,
        active_version_id="skv_1",
        requires_approval=False,
        enabled=True,
        created_at=now,
        updated_at=now,
    )
    version = SkillVersionEntity(
        id="skv_1",
        skill_id="sk_1",
        version_label="v1",
        guide_markdown="# Test\nbody",
        manifest={"name": "Test", "description": "desc"},
        created_by="u_1",
        created_at=now,
    )

    await repository.insert_with_initial_version(skill, version)

    assert session.ops == [
        ("add", ("SkillEntity", None)),
        ("flush", None),
        ("add", ("SkillVersionEntity", None)),
        ("flush", None),
    ]
    assert skill.active_version_id == "skv_1"

    captured: list[tuple[SkillEntity, SkillVersionEntity]] = []
    skill_svc = SkillService(
        skill_repository=SimpleNamespace(  # type: ignore[arg-type]
            insert_with_initial_version=AsyncMock(side_effect=lambda s, v: captured.append((s, v)))
        ),
        version_repository=SimpleNamespace(),  # type: ignore[arg-type]
        access_policy=SimpleNamespace(),  # type: ignore[arg-type]
    )
    user_ctx = _make_auth_ctx("u_1", UserRole.MEMBER)
    resp = await skill_svc.create_markdown_skill(
        user_ctx,
        CreateMarkdownSkillRequest(
            name="My Skill",
            description="desc",
            visibility_scope="personal",
            guide="---\nname: My Skill\ndescription: desc\n---\n\nbody",
        ),
    )
    assert len(captured) == 1
    assert resp.id == captured[0][0].id
    created_ver = captured[0][1]
    assert isinstance(SkillVersionEntity.__table__.c.dependency_requirements.type, JSONB)
    assert created_ver.dependency_requirements == {}
    assert created_ver.dependency_check == {}
    assert created_ver.request_operation == "personal_create"
    assert created_ver.idempotency_key == created_ver.id


@pytest.mark.anyio
async def test_attach_to_project_sets_owner_id() -> None:
    now = datetime.now(UTC)
    kb = KnowledgeBaseEntity(
        id="kb_1",
        owner_id="u_1",
        name="KB One",
        description=None,
        visibility_scope="personal",
        owner_department_id=None,
        created_at=now,
        updated_at=now,
        deleted_time=None,
    )
    attached: list[ProjectKnowledgeBaseEntity] = []
    svc = KnowledgeService(
        base_repository=SimpleNamespace(select_by_id=AsyncMock(return_value=kb)),  # type: ignore[arg-type]
        project_kb_repository=SimpleNamespace(  # type: ignore[arg-type]
            attach=AsyncMock(side_effect=lambda e: attached.append(e))
        ),
        access_policy=SimpleNamespace(can_read=AsyncMock(return_value=True)),  # type: ignore[arg-type]
    )

    await svc.attach_to_project("u_1", "proj_1", "kb_1")

    assert len(attached) == 1
    assert attached[0].project_id == "proj_1"
    assert attached[0].knowledge_base_id == "kb_1"
    assert attached[0].owner_id == "u_1"


def test_project_knowledge_bases_endpoint_returns_list_of_objects() -> None:
    now = datetime.now(UTC)
    kb_active = KnowledgeBaseEntity(
        id="kb_1",
        owner_id="u_1",
        name="KB One",
        description="desc",
        visibility_scope="personal",
        owner_department_id=None,
        created_at=now,
        updated_at=now,
        deleted_time=None,
    )
    kb_deleted = KnowledgeBaseEntity(
        id="kb_2",
        owner_id="u_1",
        name="KB Deleted",
        description=None,
        visibility_scope="personal",
        owner_department_id=None,
        created_at=now,
        updated_at=now,
        deleted_time=now,
    )
    kb_map = {"kb_1": kb_active, "kb_2": kb_deleted}

    svc = KnowledgeService(
        base_repository=SimpleNamespace(  # type: ignore[arg-type]
            select_by_id=AsyncMock(side_effect=lambda bid: kb_map.get(bid))
        ),
        project_kb_repository=SimpleNamespace(  # type: ignore[arg-type]
            list_base_ids=AsyncMock(return_value=["kb_1", "kb_2"])
        ),
        access_policy=SimpleNamespace(can_read=AsyncMock(return_value=True)),  # type: ignore[arg-type]
    )

    app = FastAPI()

    @app.middleware("http")
    async def inject_auth(request: Request, call_next: Callable[[Request], Any]) -> Response:
        request.state.auth_context = _make_auth_ctx("u_1", UserRole.MEMBER)
        return await call_next(request)  # type: ignore[no-any-return]

    app.include_router(build_project_knowledge_router(svc))
    client = TestClient(app)

    res = client.get("/api/v1/projects/proj_1/knowledge-bases")
    assert res.status_code == 200
    data = res.json()
    assert isinstance(data, list)
    assert len(data) == 1
    assert data[0]["id"] == "kb_1"
    assert data[0]["name"] == "KB One"


@pytest.mark.anyio
async def test_subagent_run_coordinator_inherits_parent_trigger_message_id() -> None:
    """SubagentRunCoordinator 创建的子 Run 应继承父 Run 的 trigger_message_id 等非空列。"""
    from run.entity.run_entity import RunEntity
    from run.worker.subagent_run_coordinator import SubagentRunCoordinator

    now = datetime.now(UTC)
    parent_run = RunEntity(
        id="run_parent",
        session_id="sess_1",
        owner_id="u_1",
        status="running",
        trigger_message_id="msg_trigger_1",
        context_cutoff_sequence=12,
        model_snapshot_json={
            "id": "llm_1",
            "model": "gpt-4o",
            "name": "GPT-4o",
            "scenario_label": "general",
            "supports_vision": True,
            "version": 1,
        },
        main_prompt_version_id="spv_main_1",
        compression_policy_version_id="cpv_1",
        compression_prompt_version_id="spv_comp_1",
        execution_epoch=1,
        event_sequence=0,
        llm_request_count=1,
        depth=0,
        queued_at=now,
        created_at=now,
        updated_at=now,
    )
    subagent = SimpleNamespace(
        id="sub_1",
        slug="analyst",
        name="数据分析助手",
        system_prompt="You are an analyst.",
        model_profile_id=None,
        allowed_tool_ids=[],
        max_rounds=3,
        visibility_scope="company",
        owner_id="u_1",
        owner_department_id=None,
        enabled=True,
        deleted_time=None,
    )

    inserted_runs: list[RunEntity] = []

    async def _insert_run(run: RunEntity) -> None:
        run.status = "completed"
        run.report_message_id = "msg_report_1"
        inserted_runs.append(run)

    run_repo = SimpleNamespace(
        insert=AsyncMock(side_effect=_insert_run),
        select_by_id=AsyncMock(side_effect=lambda rid: inserted_runs[0] if inserted_runs else None),
    )
    subagent_repo = SimpleNamespace(list_active=AsyncMock(return_value=[subagent]))
    access_policy = SimpleNamespace(can_read=AsyncMock(return_value=True))
    report_msg = SimpleNamespace(parts=[{"type": "text", "text": "done"}])
    msg_repo = SimpleNamespace(select_by_id=AsyncMock(return_value=report_msg))

    coordinator = SubagentRunCoordinator(
        run_repository=run_repo,  # type: ignore[arg-type]
        subagent_repository=subagent_repo,  # type: ignore[arg-type]
        conversation_message_repository=msg_repo,  # type: ignore[arg-type]
        access_policy_service=access_policy,  # type: ignore[arg-type]
    )

    outcome = await coordinator.dispatch_subagent(
        parent_run=parent_run,
        tool_call_id="tc_sub_1",
        slug="analyst",
        task="分析Q3数据",
        should_cancel=AsyncMock(return_value=False),
    )

    assert outcome["status"] == "ok"
    assert len(inserted_runs) == 1
    child = inserted_runs[0]
    assert child.depth == 1
    assert child.parent_run_id == "run_parent"
    assert child.trigger_message_id == "msg_trigger_1"
    assert child.context_cutoff_sequence == 12
    assert child.execution_epoch == 1
    assert child.model_snapshot_json == parent_run.model_snapshot_json
    assert child.main_prompt_version_id == "spv_main_1"
    assert child.compression_policy_version_id == "cpv_1"
    assert child.compression_prompt_version_id == "spv_comp_1"


@pytest.mark.anyio
async def test_run_service_pending_approvals_projection_and_decide_by_tool_call_id() -> None:
    """验证 get_run 返回 pending_approvals 且 decide_tool_approval 支持按 tool_call_id 审批。"""
    from run.entity.run_tool_call_entity import RunToolCallEntity
    from run.model.run_models import RunToolApprovalRequest
    from run.service.tool_call_projection_helper import ToolCallProjectionHelper

    now = datetime.now(UTC)
    run = RunEntity(
        id="run_app_1",
        session_id="sess_1",
        owner_id="u_1",
        status="waiting_for_approval",
        trigger_message_id="msg_1",
        context_cutoff_sequence=1,
        execution_epoch=1,
        event_sequence=0,
        llm_request_count=1,
        input_file_ids=["file_1"],
        queued_at=now,
        created_at=now,
        updated_at=now,
    )
    tc = RunToolCallEntity(
        id="tc_pk_1",
        run_id=run.id,
        session_id="sess_1",
        tool_call_id="call_llm_sandbox_1",
        call_message_id="msg_call_1",
        ordinal=1,
        round=1,
        tool_id="builtin_sandbox_execute",
        tool_kind="builtin",
        model_name="sandbox_execute",
        execution_epoch=1,
        status="pending_approval",
        requires_approval=True,
        outcome={
            "arguments": {
                "runtime": "python",
                "purpose": "统计销售数据",
                "script": "print('hello')",
                "timeout_seconds": 30,
            }
        },
        started_at=now,
    )

    run_repo = SimpleNamespace(
        select_by_id_session_owner=AsyncMock(return_value=run),
        update_entity=AsyncMock(),
    )
    tc_repo = SimpleNamespace(
        list_by_run=AsyncMock(return_value=[tc]),
        select_by_id=AsyncMock(return_value=None),
        update_entity=AsyncMock(),
    )
    reason_repo = SimpleNamespace(find_run_ids_with_reasoning=AsyncMock(return_value=set()))

    svc = RunService(
        run_repo,  # type: ignore[arg-type]
        SimpleNamespace(),  # type: ignore[arg-type]
        SimpleNamespace(),  # type: ignore[arg-type]
        tc_repo,  # type: ignore[arg-type]
        SimpleNamespace(),  # type: ignore[arg-type]
        reason_repo,  # type: ignore[arg-type]
        SimpleNamespace(),  # type: ignore[arg-type]
        SimpleNamespace(),  # type: ignore[arg-type]
        projection_helper=ToolCallProjectionHelper(),
    )

    # 1. get_run 返回 pending_approvals 含 safe_sandbox_projection
    detail = await svc.get_run("sess_1", "u_1", run.id)
    assert detail.status == "waiting_for_approval"
    assert len(detail.pending_approvals) == 1
    card = detail.pending_approvals[0]
    assert card["call_id"] == "call_llm_sandbox_1"
    assert card["batch_message_id"] == "msg_call_1"
    assert card["display_name"] == "沙盒执行脚本"
    assert card["safe_sandbox_projection"] is not None
    assert card["safe_sandbox_projection"]["can_approve"] is True
    assert card["safe_sandbox_projection"]["script"] == "print('hello')"
    expected_sha = card["safe_sandbox_projection"]["payload_sha256"]
    assert isinstance(expected_sha, str) and len(expected_sha) == 64

    # 2. 若带了不匹配的 expected_script_sha256，应抛 409 sandbox_approval_hash_mismatch
    with pytest.raises(DomainException) as exc:
        await svc.decide_tool_approval(
            "sess_1",
            "u_1",
            run.id,
            "call_llm_sandbox_1",
            RunToolApprovalRequest(
                request_id="req_bad_sha",
                decision="approve",
                expected_script_sha256="0" * 64,
            ),
        )
    assert exc.value.status_code == 409
    assert exc.value.code == "sandbox_approval_hash_mismatch"

    # 3. 按 tool_call_id 审批 pending_approval，写入 approved_payload_sha256 并恢复 queued
    resumed = await svc.decide_tool_approval(
        "sess_1",
        "u_1",
        run.id,
        "call_llm_sandbox_1",
        RunToolApprovalRequest(
            request_id="req_ok",
            decision="approve",
            expected_script_sha256=expected_sha,
        ),
    )
    assert tc.status == "approved"
    assert tc.approved_payload_sha256 == expected_sha
    assert resumed.status == "queued"
    assert resumed.pending_approvals == []


@pytest.mark.anyio
async def test_process_resumed_tool_calls_uses_executing_status() -> None:
    """_process_resumed_tool_calls 恢复执行已审批工具调用时应置为 executing。"""
    from run.entity.run_tool_call_entity import RunToolCallEntity
    from run.service.tool_call_projection_helper import ToolCallProjectionHelper
    from run.worker.run_executor import RunExecutor
    from tool.runtime.athena_tool_execution_bridge import ResolvedRunTools

    now = datetime.now(UTC)
    run = RunEntity(
        id="run_exec_1",
        session_id="sess_1",
        owner_id="u_1",
        status="running",
        trigger_message_id="msg_1",
        context_cutoff_sequence=1,
        execution_epoch=1,
        event_sequence=0,
        llm_request_count=0,
        input_file_ids=[],
        queued_at=now,
        created_at=now,
        updated_at=now,
    )
    args = {"runtime": "python", "script": "print(1)"}
    approved_sha = ToolCallProjectionHelper.compute_expected_sandbox_approval_hash(args, [])
    tc = RunToolCallEntity(
        id="tc_1",
        run_id=run.id,
        session_id="sess_1",
        tool_call_id="call_1",
        ordinal=1,
        round=1,
        tool_id="builtin_sandbox_execute",
        tool_kind="builtin",
        model_name="sandbox_execute",
        execution_epoch=1,
        status="approved",
        requires_approval=True,
        approved_payload_sha256=approved_sha,
        outcome={"arguments": args},
        started_at=now,
    )

    observed_statuses: list[str] = []

    async def _update_tc(entity: RunToolCallEntity) -> None:
        observed_statuses.append(entity.status)

    tc_repo = SimpleNamespace(
        list_by_run=AsyncMock(return_value=[tc]),
        update_entity=AsyncMock(side_effect=_update_tc),
    )
    event_pub = SimpleNamespace(publish_persisted=AsyncMock())
    tool_bridge = SimpleNamespace(
        execute_tool=AsyncMock(return_value={"status": "ok", "summary": "done"}),
    )

    session_repo = SimpleNamespace(select_by_id=AsyncMock(return_value=None))
    executor = RunExecutor(
        SimpleNamespace(),  # type: ignore[arg-type]
        session_repo,  # type: ignore[arg-type]
        SimpleNamespace(),  # type: ignore[arg-type]
        SimpleNamespace(),  # type: ignore[arg-type]
        SimpleNamespace(),  # type: ignore[arg-type]
        SimpleNamespace(),  # type: ignore[arg-type]
        SimpleNamespace(),  # type: ignore[arg-type]
        SimpleNamespace(),  # type: ignore[arg-type]
        event_pub,  # type: ignore[arg-type]
        SimpleNamespace(),  # type: ignore[arg-type]
        tool_bridge=tool_bridge,  # type: ignore[arg-type]
        tool_call_repository=tc_repo,  # type: ignore[arg-type]
    )

    await executor._process_resumed_tool_calls(run, ResolvedRunTools())

    assert observed_statuses == ["executing", "completed"]
    assert "running" not in observed_statuses
    # 验证传给 tool_bridge.execute_tool 的 tool_call_id 为 run_tool_calls.id 主键
    assert tool_bridge.execute_tool.await_args is not None
    assert tool_bridge.execute_tool.await_args.kwargs["tool_call_id"] == tc.id
