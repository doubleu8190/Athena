"""针对 RunToolCall IntegrityError 与个人技能列表/中文建档的单元测试。"""

from __future__ import annotations

from datetime import UTC, datetime
from types import SimpleNamespace
from unittest.mock import AsyncMock, MagicMock

import pytest
from run.entity.run_entity import RunEntity
from run.entity.run_tool_call_entity import RunToolCallEntity
from run.worker.run_executor import RunExecutor
from security.model.auth_context import AuthContext
from security.model.auth_user import AuthUser
from security.model.user_role import UserRole
from skill.entity.skill_entity import SkillEntity
from skill.entity.skill_version_entity import SkillVersionEntity
from skill.model.skill_models import SkillPersonalCreateRequest, SkillPersonalToggleRequest
from skill.service.personal_skill_service import PersonalSkillService
from skill.service.skill_service import SkillService

from common.ids import Ids


@pytest.mark.anyio
async def test_run_tool_call_records_call_message_id_and_valid_status() -> None:
    """工具调用落库时必须写入非空 call_message_id，且初始状态符合 ck_run_tool_calls_status 约束。"""
    inserted_calls: list[RunToolCallEntity] = []
    updated_calls: list[RunToolCallEntity] = []

    async def _insert_call(entity: RunToolCallEntity) -> None:
        inserted_calls.append(entity)

    async def _select_by_id(call_id: str) -> RunToolCallEntity | None:
        return next((c for c in inserted_calls if c.id == call_id), None)

    async def _update_call(entity: RunToolCallEntity) -> None:
        updated_calls.append(entity)

    tool_call_repository = MagicMock()
    tool_call_repository.insert = AsyncMock(side_effect=_insert_call)
    tool_call_repository.select_by_id = AsyncMock(side_effect=_select_by_id)
    tool_call_repository.update_entity = AsyncMock(side_effect=_update_call)

    run_repository = MagicMock()
    run_repository.update_entity = AsyncMock()
    run_repository.select_by_id = AsyncMock(return_value=None)

    event_publisher = MagicMock()
    event_publisher.publish_persisted = AsyncMock()

    execution_message_writer = MagicMock()
    execution_message_writer.append = AsyncMock(
        side_effect=[
            SimpleNamespace(id="emsg_call_001"),
            SimpleNamespace(id="emsg_tool_001"),
        ]
    )

    builtin_executor = MagicMock()
    builtin_executor.execute = AsyncMock(
        return_value={"status": "ok", "code": "knowledge_search_ok", "data": {"hits": []}}
    )

    executor = RunExecutor(
        run_repository=run_repository,
        session_repository=MagicMock(),
        conversation_message_repository=MagicMock(),
        context_assembler=MagicMock(),
        streaming_client=MagicMock(),
        model_profile_service=MagicMock(),
        profile_repository=MagicMock(),
        default_profile_repository=MagicMock(),
        reasoning_service=MagicMock(),
        event_publisher=event_publisher,
        tool_call_repository=tool_call_repository,
        execution_message_writer=execution_message_writer,
        projection_helper=MagicMock(
            build_tool_card_projection=MagicMock(
                return_value=SimpleNamespace(
                    display_name="知识库检索",
                    business_summary="检索项目知识库",
                    formatted_arguments=[],
                    hidden_argument_count=0,
                    safe_sandbox_projection=None,
                )
            )
        ),
    )
    executor._dispatch_tool_execution = AsyncMock(  # type: ignore[method-assign]
        return_value={"status": "ok", "code": "knowledge_search_ok", "data": {"hits": []}}
    )

    now = datetime.now(UTC)
    run = RunEntity(
        id=Ids.new_id("run"),
        session_id=Ids.new_id("sess"),
        status="running",
        execution_epoch=1,
        created_at=now,
        updated_at=now,
    )

    # 1. 验证无需审批的工具调用（如 knowledge_search）
    outcome = await executor._run_and_record_tool(
        run=run,
        round_no=1,
        ordinal=1,
        tool_call_id="call_ks_1",
        meta=None,
        model_name="knowledge_search",
        args_dict={"query": "项目规范"},
        call_message_id="emsg_call_001",
    )
    assert outcome["status"] == "ok"
    assert len(inserted_calls) == 1
    assert inserted_calls[0].call_message_id == "emsg_call_001"
    # 插入时应先落库为 executing，执行完成后更新为 completed
    assert len(updated_calls) == 1
    assert updated_calls[0].status == "completed"

    # 2. 验证需要审批的工具调用
    await executor._suspend_for_approval(
        run=run,
        round_no=1,
        ordinal=2,
        tool_call_id="call_sb_1",
        tool_id="sandbox_execute",
        tool_kind="builtin",
        model_name="sandbox_execute",
        args_dict={"code": "print(1)"},
        meta=None,
        call_message_id="emsg_call_002",
    )
    assert len(inserted_calls) == 2
    assert inserted_calls[1].call_message_id == "emsg_call_002"
    assert inserted_calls[1].status == "pending_approval"


@pytest.mark.anyio
async def test_personal_skill_chinese_name_and_disabled_listing() -> None:
    """纯中文个人技能应保留 name/description，且停用后仍在个人技能列表中可见。"""
    skills_store: dict[str, SkillEntity] = {}
    versions_store: dict[str, list[SkillVersionEntity]] = {}

    async def _insert_with_initial_version(skill: SkillEntity, version: SkillVersionEntity) -> None:
        skills_store[skill.id] = skill
        versions_store.setdefault(skill.id, []).append(version)

    async def _select_by_id(skill_id: str) -> SkillEntity | None:
        return skills_store.get(skill_id)

    async def _list_active(*, enabled_only: bool = False) -> list[SkillEntity]:
        rows = list(skills_store.values())
        if enabled_only:
            return [r for r in rows if r.enabled]
        return rows

    async def _update_entity(entity: SkillEntity) -> None:
        skills_store[entity.id] = entity

    async def _list_versions(skill_id: str) -> list[SkillVersionEntity]:
        return list(versions_store.get(skill_id, []))

    skill_repository = MagicMock()
    skill_repository.insert_with_initial_version = AsyncMock(
        side_effect=_insert_with_initial_version
    )
    skill_repository.select_by_id = AsyncMock(side_effect=_select_by_id)
    skill_repository.list_active = AsyncMock(side_effect=_list_active)
    skill_repository.update_entity = AsyncMock(side_effect=_update_entity)

    version_repository = MagicMock()
    version_repository.list_by_skill = AsyncMock(side_effect=_list_versions)

    access_policy = MagicMock()
    access_policy.can_read = AsyncMock(return_value=True)

    skill_service = SkillService(
        skill_repository=skill_repository,
        version_repository=version_repository,
        access_policy=access_policy,
    )
    personal_service = PersonalSkillService(skill_service)

    now = datetime.now(UTC)
    ctx = AuthContext(
        user=AuthUser(
            id="usr_cn_1",
            email="tester@example.com",
            display_name="测试用户",
            role=UserRole.MEMBER,
            status="active",
            auth_provider="local",
            avatar_url=None,
            job_title=None,
            created_at=now,
            updated_at=now,
        ),
        session_id="sess_1",
    )

    created = await personal_service.create_personal_skill(
        ctx,
        SkillPersonalCreateRequest(
            name="客服工单摘要",
            description="用于总结客服工单的核心问题与处理建议",
            guide="# 客服工单摘要\n\n请按要点输出摘要。",
        ),
    )
    assert created.name == "客服工单摘要"
    assert created.description == "用于总结客服工单的核心问题与处理建议"
    assert created.slug.startswith("sk_")

    # 停用该个人技能
    toggled = await personal_service.update_personal_skill(
        ctx,
        created.id,
        SkillPersonalToggleRequest(enabled=False),
    )
    assert toggled.enabled is False

    # 个人技能列表应仍能看到已停用的技能
    personal_list = await personal_service.list_personal_skills(ctx)
    assert personal_list.total == 1
    assert personal_list.items[0].id == created.id
    assert personal_list.items[0].enabled is False
    assert personal_list.items[0].name == "客服工单摘要"

    # 全局可读技能列表仍应过滤已停用技能
    readable_list = await skill_service.list_readable_skills(ctx.user.id)
    assert readable_list.total == 0


def test_to_tool_call_response_normalizes_missing_summary_and_safe_error_code() -> None:
    """历史或新落库 outcome 缺少 summary 时应规范化为 str，避免前端调用 .trim() 抛 TypeError。"""
    from run.entity.run_tool_call_entity import RunToolCallEntity
    from run.service.run_service import RunService

    now = datetime.now(UTC)

    def _make_tc(
        outcome: dict[str, object] | None, *, status: str = "completed"
    ) -> RunToolCallEntity:
        return RunToolCallEntity(
            id="rtc_1",
            run_id="run_1",
            session_id="sess_1",
            tool_call_id="tc_1",
            ordinal=1,
            tool_id="builtin_knowledge_search",
            tool_kind="builtin",
            model_name="builtin_knowledge_search",
            status=status,
            execution_epoch=1,
            requires_approval=False,
            outcome=outcome,
            round=1,
            started_at=now,
            finished_at=now,
        )

    # 1. knowledge_search_ok 带命中片段但缺 summary
    resp_hits = RunService._to_tool_call_response(
        _make_tc(
            {
                "status": "ok",
                "code": "knowledge_search_ok",
                "data": {"hits": [{"id": 1}, {"id": 2}]},
            }
        )
    )
    assert resp_hits.outcome is not None
    assert resp_hits.outcome["summary"] == "已完成知识库检索（命中 2 条片段）。"
    assert resp_hits.outcome["formatted_results"] == []
    assert resp_hits.business_summary == "已完成知识库检索（命中 2 条片段）。"

    # 2. knowledge_search_ok 无 hits 列表
    resp_no_hits = RunService._to_tool_call_response(
        _make_tc({"status": "ok", "code": "knowledge_search_ok", "data": {}})
    )
    assert resp_no_hits.outcome is not None
    assert resp_no_hits.outcome["summary"] == "已完成知识库检索。"

    # 3. 错误场景：从 message 回退 summary，并填充 safe_error_code
    resp_err = RunService._to_tool_call_response(
        _make_tc(
            {
                "status": "error",
                "code": "knowledge_unavailable",
                "message": "当前无可用知识库。",
                "safe_error_code": "knowledge_unavailable",
            },
            status="failed",
        )
    )
    assert resp_err.outcome is not None
    assert resp_err.outcome["summary"] == "当前无可用知识库。"
    assert resp_err.safe_error_code == "knowledge_unavailable"

    # 4. 既无 summary 又无 message 时回退为空字符串
    resp_empty = RunService._to_tool_call_response(_make_tc({"status": "ok"}))
    assert resp_empty.outcome is not None
    assert resp_empty.outcome["summary"] == ""
    assert isinstance(resp_empty.outcome["summary"], str)
    assert resp_empty.business_summary is None
