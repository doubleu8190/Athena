"""针对 E2E 发现的 P0-P2 前后端契约与业务缺陷修复的回归单元测试。"""

from __future__ import annotations

from datetime import UTC, datetime
from types import SimpleNamespace
from unittest.mock import AsyncMock

import pytest
from auth.model.auth_models import LoginRequest, UpdateMeRequest
from auth.service.auth_service import AuthService
from config.athena_properties import AthenaProperties
from preference.model.preference_models import UpdateWorkProfileRequest
from preference.service.preference_service import PreferenceService
from project.entity.project_entity import ProjectEntity
from project.model.project_models import CreateProjectRequest, UpdateProjectRequest
from project.service.project_service import ProjectService
from run.entity.run_entity import RunEntity
from run.model.run_models import RunSubmitRequest
from run.service.run_service import RunService
from run.worker.run_executor import RunExecutor
from security.model.auth_context import AuthContext
from security.model.auth_user import AuthUser
from security.model.user_role import UserRole
from session.entity.session_entity import SessionEntity
from session.repository.session_repository import _escape_like_pattern
from session.service.session_service import SessionService
from systemprompt.entity.system_prompt_setting_entity import SystemPromptSettingEntity
from systemprompt.entity.system_prompt_version_entity import SystemPromptVersionEntity
from systemprompt.model.system_prompt_models import (
    RestoreSystemPromptRequest,
    SaveSystemPromptRequest,
)
from systemprompt.service.system_prompt_service import (
    DEFAULT_COMPRESSION_SYSTEM_PROMPT,
    DEFAULT_MAIN_SYSTEM_PROMPT,
    SystemPromptService,
)
from web.domain_exception import DomainException


def _now() -> datetime:
    return datetime(2026, 12, 5, 10, 0, 0, tzinfo=UTC)


def _admin_ctx() -> AuthContext:
    now = _now()
    return AuthContext(
        user=AuthUser(
            id="usr_admin",
            email="admin@athena.local",
            display_name="系统管理员",
            status="active",
            role=UserRole.SUPER_ADMIN,
            auth_provider="mock",
            avatar_url=None,
            job_title=None,
            created_at=now,
            updated_at=now,
        ),
        session_id="asess_1",
    )


@pytest.mark.anyio
async def test_auth_providers_and_user_org_fields() -> None:
    now = _now()
    user_entity = SimpleNamespace(
        id="usr_admin",
        email="admin@athena.local",
        display_name="系统管理员",
        status="active",
        role="super_admin",
        auth_provider="mock",
        employee_no="E001",
        avatar_url=None,
        job_title="管理员",
        password_hash="",
        deleted_time=None,
        created_at=now,
        updated_at=now,
    )
    user_repository = SimpleNamespace(
        select_by_id=AsyncMock(return_value=user_entity),
        list_users=AsyncMock(return_value=[user_entity]),
        upsert=AsyncMock(),
    )
    user_dept_repository = SimpleNamespace(
        list_by_user_id=AsyncMock(
            return_value=[SimpleNamespace(department_id="dept_1", is_primary=True)]
        )
    )
    dept_repository = SimpleNamespace(
        select_by_id=AsyncMock(
            return_value=SimpleNamespace(id="dept_1", name="研发部", path="/root/dept_1")
        )
    )
    dept_admin_repository = SimpleNamespace(
        list_by_user_id=AsyncMock(return_value=[SimpleNamespace(department_id="dept_1")])
    )
    props = AthenaProperties(env="development", auth_mock_enabled=True)
    svc = AuthService(
        props,
        user_repository,  # type: ignore[arg-type]
        SimpleNamespace(),  # type: ignore[arg-type]
        SimpleNamespace(),  # type: ignore[arg-type]
        SimpleNamespace(),  # type: ignore[arg-type]
        SimpleNamespace(),  # type: ignore[arg-type]
        user_department_repository=user_dept_repository,  # type: ignore[arg-type]
        department_repository=dept_repository,  # type: ignore[arg-type]
        dept_admin_scope_repository=dept_admin_repository,  # type: ignore[arg-type]
    )

    providers = svc.providers()
    assert providers.local_login_enabled is True
    assert providers.mock_enabled is True
    assert LoginRequest(email="a@b.com", password="secret", remember_me=True).remember_me is True

    me = await svc.get_me(_admin_ctx())
    assert me.managed_department_ids == ["dept_1"]
    assert len(me.departments) == 1
    assert me.departments[0].id == "dept_1"
    assert me.departments[0].path == "/root/dept_1"
    assert me.departments[0].is_primary is True

    updated = await svc.update_me(_admin_ctx(), UpdateMeRequest(display_name=None))
    assert updated.display_name == ""

    mock_list = await svc.list_mock_users()
    assert mock_list.items[0].managed_department_ids == ["dept_1"]
    assert mock_list.items[0].departments[0].id == "dept_1"


@pytest.mark.anyio
async def test_project_default_skill_ids_and_pagination() -> None:
    store: dict[str, ProjectEntity] = {}

    async def _insert(entity: ProjectEntity) -> None:
        store[entity.id] = entity

    async def _select_visible(owner_id: str, project_id: str) -> ProjectEntity | None:
        item = store.get(project_id)
        return item if item and item.owner_id == owner_id else None

    async def _list_by_owner(owner_id: str, *, offset: int = 0, limit: int = 50):
        rows = [p for p in store.values() if p.owner_id == owner_id]
        return rows[offset : offset + limit]

    async def _count_by_owner(owner_id: str) -> int:
        return sum(1 for p in store.values() if p.owner_id == owner_id)

    async def _update_entity(entity: ProjectEntity) -> None:
        store[entity.id] = entity

    repository = SimpleNamespace(
        insert=_insert,
        select_visible=_select_visible,
        list_by_owner=_list_by_owner,
        count_by_owner=_count_by_owner,
        update_entity=_update_entity,
    )
    svc = ProjectService(repository)  # type: ignore[arg-type]

    created = await svc.create_project(
        "usr_1",
        CreateProjectRequest(name="企业助手", default_skill_ids=["skill_a", "skill_b"]),
    )
    assert created.default_skill_ids == ["skill_a", "skill_b"]

    listed = await svc.list_projects("usr_1", page=1, page_size=20)
    assert listed.total == 1
    assert listed.page == 1
    assert listed.page_size == 20
    assert listed.items[0].default_skill_ids == ["skill_a", "skill_b"]

    updated = await svc.update_project(
        "usr_1", created.id, UpdateProjectRequest(default_skill_ids=[])
    )
    assert updated.default_skill_ids == []


@pytest.mark.anyio
async def test_preference_custom_instructions_and_memory_quota() -> None:
    profile_row: list[object] = []

    async def _select_profile(user_id: str):
        return profile_row[0] if profile_row else None

    async def _upsert_profile(entity) -> None:
        profile_row.clear()
        profile_row.append(entity)

    profile_repository = SimpleNamespace(
        select_by_user_id=_select_profile,
        upsert=_upsert_profile,
    )
    memory_repository = SimpleNamespace(
        list_by_user_id=AsyncMock(return_value=[]),
    )
    svc = PreferenceService(profile_repository, memory_repository)  # type: ignore[arg-type]

    empty_profile = await svc.get_profile("usr_1")
    assert empty_profile.custom_instructions == ""
    assert empty_profile.memory_enabled is True

    saved = await svc.update_profile(
        "usr_1",
        UpdateWorkProfileRequest(custom_instructions="先给结论，金额用万元", memory_enabled=False),
    )
    assert saved.custom_instructions == "先给结论，金额用万元"
    assert saved.memory_enabled is False

    prompt_block = await svc.build_preference_prompt_context("usr_1")
    assert prompt_block is not None
    assert "先给结论，金额用万元" in prompt_block

    memories = await svc.list_memories("usr_1")
    assert memories.total == 0
    assert memories.limit == PreferenceService.MAX_MEMORIES


@pytest.mark.anyio
async def test_run_response_model_snapshot_and_executor_error_code() -> None:
    now = _now()
    sess = SimpleNamespace(
        id="sess_1", owner_id="usr_1", next_message_sequence=1, updated_at=now
    )
    inserted_runs: list[RunEntity] = []

    async def _insert_run(entity: RunEntity) -> None:
        inserted_runs.append(entity)

    profile_entity = SimpleNamespace(
        id="llmv_1",
        profile_id="llm_1",
        model="gpt-4.1",
        name="旗舰模型",
        scenario_label="日常办公",
        supports_vision=True,
        version=2,
    )
    run_service = RunService(
        SimpleNamespace(insert=_insert_run),  # type: ignore[arg-type]
        SimpleNamespace(
            select_by_key=AsyncMock(return_value=None), insert=AsyncMock()
        ),  # type: ignore[arg-type]
        SimpleNamespace(),  # type: ignore[arg-type]
        SimpleNamespace(),  # type: ignore[arg-type]
        SimpleNamespace(),  # type: ignore[arg-type]
        SimpleNamespace(),  # type: ignore[arg-type]
        SimpleNamespace(
            select_visible=AsyncMock(return_value=sess), update_entity=AsyncMock()
        ),  # type: ignore[arg-type]
        SimpleNamespace(insert=AsyncMock()),  # type: ignore[arg-type]
        profile_repository=SimpleNamespace(
            select_by_id=AsyncMock(return_value=None),
            select_latest_by_profile_id=AsyncMock(return_value=profile_entity),
        ),  # type: ignore[arg-type]
        default_profile_repository=SimpleNamespace(
            get_default=AsyncMock(return_value=SimpleNamespace(profile_id="llm_1"))
        ),  # type: ignore[arg-type]
    )

    resp = await run_service.submit_run(
        "sess_1",
        "usr_1",
        RunSubmitRequest(request_id="req_1", text="你好"),
    )
    assert resp.model_snapshot.scenario_label == "日常办公"
    assert resp.model_snapshot.name == "旗舰模型"
    assert resp.model_snapshot.supports_vision is True
    assert resp.usage.complete is False

    # 无模型快照的历史 Run 仍返回非空安全兜底对象
    fallback_entity = RunEntity(
        id="run_legacy",
        session_id="sess_1",
        owner_id="usr_1",
        status="failed",
        queued_at=now,
        created_at=now,
        updated_at=now,
    )
    fallback_resp = RunService._to_response(fallback_entity, has_reasoning=False)
    assert fallback_resp.model_snapshot is not None
    assert fallback_resp.model_snapshot.scenario_label is None
    assert fallback_resp.model_snapshot.name == "未配置模型"

    # RunExecutor 错误码规范化
    assert (
        RunExecutor._resolve_safe_error_code(RuntimeError("model_profile_not_configured"))
        == "model_profile_not_configured"
    )
    assert (
        RunExecutor._resolve_safe_error_code(DomainException(503, "mcp_secret_key_missing"))
        == "mcp_secret_key_missing"
    )


@pytest.mark.anyio
async def test_system_prompt_auto_seed_and_cas_restore() -> None:
    settings: dict[str, SystemPromptSettingEntity] = {}
    versions: dict[str, SystemPromptVersionEntity] = {}

    async def _select_setting(kind: str):
        return settings.get(kind)

    async def _upsert_setting(entity: SystemPromptSettingEntity) -> None:
        settings[entity.kind] = entity

    async def _insert_version(entity: SystemPromptVersionEntity) -> None:
        versions[entity.id] = entity

    async def _select_version(vid: str):
        return versions.get(vid)

    async def _list_by_kind(kind: str):
        return sorted(
            [v for v in versions.values() if v.kind == kind],
            key=lambda x: x.created_at,
            reverse=True,
        )

    async def _next_version(kind: str) -> int:
        return sum(1 for v in versions.values() if v.kind == kind) + 1

    svc = SystemPromptService(
        SimpleNamespace(select_by_kind=_select_setting, upsert=_upsert_setting),  # type: ignore[arg-type]
        SimpleNamespace(
            insert=_insert_version,
            select_by_id=_select_version,
            list_by_kind=_list_by_kind,
            next_version=_next_version,
        ),  # type: ignore[arg-type]
    )
    ctx = _admin_ctx()

    # 空库首次读取 main / compression 自动初始化默认基线，不再 404
    main_v1 = await svc.get_current(ctx, "main")
    assert main_v1.content == DEFAULT_MAIN_SYSTEM_PROMPT
    comp_v1 = await svc.get_current(ctx, "compression")
    assert comp_v1.content == DEFAULT_COMPRESSION_SYSTEM_PROMPT

    # CAS 版本冲突拦截
    with pytest.raises(DomainException) as exc_info:
        await svc.save_version(
            ctx,
            "main",
            SaveSystemPromptRequest(content="新提示词", expected_current_version_id="wrong_id"),
        )
    assert exc_info.value.status_code == 409

    # 正常保存并恢复历史版本
    main_v2 = await svc.save_version(
        ctx,
        "main",
        SaveSystemPromptRequest(content="自定义主提示词", expected_current_version_id=main_v1.id),
    )
    restored = await svc.restore_version(
        ctx,
        "main",
        RestoreSystemPromptRequest(
            source_version_id=main_v1.id, expected_current_version_id=main_v2.id
        ),
    )
    assert restored.content == DEFAULT_MAIN_SYSTEM_PROMPT
    assert restored.restored_from_version_id == main_v1.id

    page = await svc.list_versions(ctx, "main", page=1, page_size=2)
    assert page.total == 3
    assert len(page.items) == 2


@pytest.mark.anyio
async def test_session_search_q_unbound_and_like_escape() -> None:
    now = _now()
    matched = SessionEntity(
        id="sess_match",
        owner_id="usr_1",
        project_id=None,
        title="企业报销流程咨询",
        title_source="user",
        next_message_sequence=1,
        created_at=now,
        updated_at=now,
    )
    list_mock = AsyncMock(return_value=[matched])
    count_mock = AsyncMock(return_value=1)
    svc = SessionService(
        SimpleNamespace(list_by_owner=list_mock, count_by_owner=count_mock)  # type: ignore[arg-type]
    )

    result = await svc.list_sessions("usr_1", q="  报销  ", unbound=True, page=1, page_size=20)
    assert result.total == 1
    assert result.page == 1
    assert result.page_size == 20
    assert [item.id for item in result.items] == ["sess_match"]
    list_mock.assert_awaited_once_with(
        "usr_1", project_id=None, unbound=True, q="报销", offset=0, limit=20
    )
    assert _escape_like_pattern(r"100%_test\ok") == r"100\%\_test\\ok"
