"""Unit tests for remaining repositories and services (MCP/Subagent/Knowledge/Auth/Access repos, MessageService, RunReasoningService, PersonalSkillService, SystemPromptService)."""

from __future__ import annotations

import asyncio
from datetime import datetime, timezone
from types import SimpleNamespace
from typing import Any
from unittest.mock import AsyncMock, MagicMock

import pytest
from access.repository.resource_visibility_grant_repository import ResourceVisibilityGrantRepository
from auth.repository.auth_session_repository import AuthSessionRepository
from knowledge.repository.knowledge_base_repository import KnowledgeBaseRepository
from knowledge.repository.knowledge_document_repository import KnowledgeDocumentRepository
from knowledge.repository.knowledge_request_repository import KnowledgeRequestRepository
from mcp.repository.mcp_server_repository import McpServerRepository
from message.service.message_service import MessageService
from preference.repository.user_memory_repository import UserMemoryRepository
from run.service.run_reasoning_service import RunReasoningService
from security.model.user_role import UserRole
from skill.model.skill_models import (
    SkillPersonalCreateRequest,
    SkillPersonalToggleRequest,
    SkillPersonalVersionRequest,
)
from skill.service.personal_skill_service import PersonalSkillService
from subagent.repository.subagent_repository import SubagentRepository
from systemprompt.entity.system_prompt_setting_entity import SystemPromptSettingEntity
from systemprompt.entity.system_prompt_version_entity import SystemPromptVersionEntity
from systemprompt.model.system_prompt_models import (
    RestoreSystemPromptRequest,
    SaveSystemPromptRequest,
)
from systemprompt.service.system_prompt_service import SystemPromptService
from web.domain_exception import DomainException


def _now() -> datetime:
    return datetime.now(timezone.utc)


def _mock_factory() -> tuple[Any, MagicMock, MagicMock]:
    session = MagicMock()
    session.__aenter__ = AsyncMock(return_value=session)
    session.__aexit__ = AsyncMock(return_value=None)
    tx = MagicMock()
    tx.__aenter__ = AsyncMock(return_value=tx)
    tx.__aexit__ = AsyncMock(return_value=None)
    session.begin.return_value = tx
    session.add = MagicMock()
    session.flush = AsyncMock()
    session.merge = AsyncMock()
    item = SimpleNamespace(id="id1")
    session.get = AsyncMock(return_value=item)
    exec_res = MagicMock()
    exec_res.rowcount = 1
    exec_res.scalar_one_or_none.return_value = item
    exec_res.scalars.return_value.all.return_value = [item]
    session.execute = AsyncMock(return_value=exec_res)
    return (lambda: session), session, exec_res


def test_remaining_repositories_crud() -> None:
    factory, session, exec_res = _mock_factory()
    item = session.get.return_value

    # McpServerRepository
    mcp_repo = McpServerRepository(factory)
    asyncio.run(mcp_repo.insert(item))  # type: ignore[arg-type]
    assert asyncio.run(mcp_repo.select_by_id("s1")) is item
    assert asyncio.run(mcp_repo.list_active(enabled_only=True)) == [item]
    asyncio.run(mcp_repo.update_entity(item))  # type: ignore[arg-type]
    assert asyncio.run(mcp_repo.soft_delete("s1", _now())) is True

    # SubagentRepository
    sub_repo = SubagentRepository(factory)
    asyncio.run(sub_repo.insert(item))  # type: ignore[arg-type]
    assert asyncio.run(sub_repo.select_by_id("sub1")) is item
    assert asyncio.run(sub_repo.list_active(enabled_only=True)) == [item]
    asyncio.run(sub_repo.update_entity(item))  # type: ignore[arg-type]
    assert asyncio.run(sub_repo.soft_delete("sub1", _now())) is True

    # UserMemoryRepository
    mem_repo = UserMemoryRepository(factory)
    asyncio.run(mem_repo.insert(item))  # type: ignore[arg-type]
    assert asyncio.run(mem_repo.list_by_user_id("u1")) == [item]
    assert asyncio.run(mem_repo.select_visible("u1", "m1")) is item
    asyncio.run(mem_repo.update_entity(item))  # type: ignore[arg-type]
    assert asyncio.run(mem_repo.soft_delete("u1", "m1", _now())) is True

    # KnowledgeBaseRepository
    kb_repo = KnowledgeBaseRepository(factory)
    asyncio.run(kb_repo.insert(item))  # type: ignore[arg-type]
    assert asyncio.run(kb_repo.select_by_id("kb1")) is item
    assert asyncio.run(kb_repo.list_active()) == [item]
    asyncio.run(kb_repo.update_entity(item))  # type: ignore[arg-type]
    assert asyncio.run(kb_repo.soft_delete("kb1", _now())) is True

    # KnowledgeDocumentRepository
    doc_repo = KnowledgeDocumentRepository(factory)
    asyncio.run(doc_repo.insert(item))  # type: ignore[arg-type]
    assert asyncio.run(doc_repo.select_by_id("d1")) is item
    assert asyncio.run(doc_repo.list_by_base("kb1")) == [item]
    asyncio.run(doc_repo.update_entity(item))  # type: ignore[arg-type]
    assert asyncio.run(doc_repo.soft_delete("d1", _now())) is True

    # KnowledgeRequestRepository
    kreq_repo = KnowledgeRequestRepository(factory)
    asyncio.run(kreq_repo.insert(item))  # type: ignore[arg-type]
    assert asyncio.run(kreq_repo.select_by_owner_key("u1", "k1")) is item

    # AuthSessionRepository
    auth_repo = AuthSessionRepository(factory)
    asyncio.run(auth_repo.insert(item))  # type: ignore[arg-type]
    assert asyncio.run(auth_repo.select_active_by_token_hash("h", _now())) is item
    assert asyncio.run(auth_repo.select_by_id("as1")) is item
    asyncio.run(auth_repo.revoke_by_id("as1", _now()))
    asyncio.run(auth_repo.revoke_all_for_user("u1", _now()))

    # ResourceVisibilityGrantRepository
    grant_repo = ResourceVisibilityGrantRepository(factory)
    assert asyncio.run(grant_repo.list_by_resource("skill", "sk1")) == [item]
    assert asyncio.run(grant_repo.list_by_resources("skill", [])) == []
    assert asyncio.run(grant_repo.list_by_resources("skill", ["sk1"])) == [item]
    asyncio.run(grant_repo.replace_grants("skill", "sk1", [item]))  # type: ignore[list-item]

    # SkillVersionRepository & SkillExecutionRepository list_all_object_keys
    from skill.repository.skill_execution_repository import SkillExecutionRepository
    from skill.repository.skill_version_repository import SkillVersionRepository

    exec_res.scalars.return_value.all.return_value = ["skills/s1/v1/package.zip", None]
    assert asyncio.run(SkillVersionRepository(factory).list_all_object_keys()) == {
        "skills/s1/v1/package.zip"
    }
    exec_res.scalars.return_value.all.return_value = ["skill-logs/c1.log", ""]
    assert asyncio.run(SkillExecutionRepository(factory).list_all_object_keys()) == {
        "skill-logs/c1.log"
    }


def test_message_service_and_run_reasoning_service() -> None:
    sess_repo = MagicMock()
    sess_repo.select_visible = AsyncMock(
        side_effect=lambda oid, sid: SimpleNamespace(id=sid) if sid == "s1" else None
    )

    m1 = SimpleNamespace(
        id="m1", session_id="s1", sequence=1, role="user", parts=[{"type": "text", "text": "hi"}], run_id="r1", created_at=_now()
    )
    m2 = SimpleNamespace(
        id="m2", session_id="s1", sequence=2, role="assistant", parts=[{"type": "text", "text": "ok"}], run_id="r1", created_at=_now()
    )
    msg_repo = MagicMock()
    msg_repo.list_by_session = AsyncMock(return_value=[m1, m2])

    reason_repo = MagicMock()
    reason_repo.find_run_ids_with_reasoning = AsyncMock(return_value={"r1"})
    reason_repo.insert_idempotent = AsyncMock(return_value=True)
    reason_repo.list_page = AsyncMock(return_value=([SimpleNamespace(round_no=1, text="thought")], None))

    msg_svc = MessageService(sess_repo, msg_repo, reason_repo)
    with pytest.raises(DomainException) as exc:
        asyncio.run(msg_svc.list_messages("u1", "s_missing"))
    assert exc.value.status_code == 404

    page = asyncio.run(msg_svc.list_messages("u1", "s1", limit=1))
    assert len(page.items) == 1 and page.next_after_sequence == 1

    full = asyncio.run(msg_svc.list_messages("u1", "s1", limit=5))
    assert full.items[1].has_reasoning is True

    # RunReasoningService
    run_repo = MagicMock()
    run_repo.select_by_id_session_owner = AsyncMock(
        side_effect=lambda rid, sid, oid: SimpleNamespace(id=rid, depth=0) if rid == "r1" else None
    )
    publisher = MagicMock()
    publisher.publish_persisted = AsyncMock()

    rs = RunReasoningService(run_repo, reason_repo, sess_repo, publisher)
    assert asyncio.run(rs.save_round(run_id="r1", session_id="s1", round_no=0, text="x")) is False
    assert asyncio.run(rs.save_round(run_id="r1", session_id="s1", round_no=1, text="   ")) is False
    assert asyncio.run(rs.save_round(run_id="r1", session_id="s1", round_no=1, text="thought")) is True
    publisher.publish_persisted.assert_awaited_once()

    with pytest.raises(DomainException) as exc:
        asyncio.run(rs.list_rounds("s1", "u1", "r1", after_round=-1))
    assert exc.value.status_code == 422

    with pytest.raises(DomainException) as exc:
        asyncio.run(rs.list_rounds("s1", "u1", "r_missing"))
    assert exc.value.status_code == 404

    rounds = asyncio.run(rs.list_rounds("s1", "u1", "r1"))
    assert len(rounds.items) == 1 and rounds.items[0].text == "thought"


def test_personal_skill_service_and_system_prompt_service() -> None:
    skill_svc = MagicMock()
    skill_svc.create_markdown_skill = AsyncMock(return_value=SimpleNamespace(id="sk_1"))
    skill_svc.require_personal_skill = AsyncMock(return_value=SimpleNamespace(id="sk_1"))
    skill_svc.get_skill_details_for_owner = AsyncMock(return_value=SimpleNamespace(id="sk_1"))
    skill_svc.list_personal_skills = AsyncMock(return_value=SimpleNamespace(items=[]))
    skill_svc.parse_markdown.return_value = SimpleNamespace(name="N", description="D", guide="G")
    skill_svc.update_personal_entity = AsyncMock(return_value=SimpleNamespace(id="sk_1"))
    skill_svc.delete_skill = AsyncMock()
    skill_svc.add_personal_version_entity = AsyncMock(return_value=SimpleNamespace(id="sk_1"))

    psvc = PersonalSkillService(skill_svc)
    ctx = SimpleNamespace(user=SimpleNamespace(id="u1", role=UserRole.SUPER_ADMIN))

    with pytest.raises(DomainException) as exc:
        asyncio.run(
            psvc.create_personal_skill(
                ctx, SkillPersonalCreateRequest(name="A", description="B", guide="   ")  # type: ignore[arg-type]
            )
        )
    assert exc.value.code == "skill_markdown_empty"

    assert (
        asyncio.run(
            psvc.create_personal_skill(
                ctx, SkillPersonalCreateRequest(name="A", description="B", guide="# Body")  # type: ignore[arg-type]
            )
        ).id
        == "sk_1"
    )
    asyncio.run(psvc.list_personal_skills(ctx))  # type: ignore[arg-type]
    with pytest.raises(DomainException) as exc:
        psvc.parse_personal_document("a.md", b"")
    assert exc.value.code == "upload_empty"
    assert psvc.parse_personal_document("a.md", b"# Hi").name == "N"
    asyncio.run(psvc.get_personal_skill(ctx, "sk_1"))  # type: ignore[arg-type]
    asyncio.run(psvc.update_personal_skill(ctx, "sk_1", SkillPersonalToggleRequest(enabled=False)))  # type: ignore[arg-type]
    asyncio.run(psvc.delete_personal_skill(ctx, "sk_1"))  # type: ignore[arg-type]

    with pytest.raises(DomainException) as exc:
        asyncio.run(
            psvc.add_personal_version(ctx, "sk_1", SkillPersonalVersionRequest(guide="   "))  # type: ignore[arg-type]
        )
    assert exc.value.code == "skill_markdown_empty"
    asyncio.run(
        psvc.add_personal_version(ctx, "sk_1", SkillPersonalVersionRequest(guide="# V2"))  # type: ignore[arg-type]
    )

    # SystemPromptService
    settings: dict[str, SystemPromptSettingEntity] = {}
    versions: dict[str, SystemPromptVersionEntity] = {}

    set_repo = MagicMock()
    set_repo.select_by_kind = AsyncMock(side_effect=lambda k: settings.get(k))

    async def _upsert_set(e: SystemPromptSettingEntity) -> None:
        settings[e.kind] = e

    set_repo.upsert = AsyncMock(side_effect=_upsert_set)

    ver_repo = MagicMock()
    ver_repo.select_by_id = AsyncMock(side_effect=lambda vid: versions.get(vid))

    async def _ins_ver(e: SystemPromptVersionEntity) -> None:
        versions[e.id] = e

    ver_repo.insert = AsyncMock(side_effect=_ins_ver)
    ver_repo.list_by_kind = AsyncMock(
        side_effect=lambda k: [v for v in versions.values() if v.kind == k]
    )
    ver_repo.next_version = AsyncMock(side_effect=lambda k: len([v for v in versions.values() if v.kind == k]) + 1)

    sps = SystemPromptService(set_repo, ver_repo)
    member = SimpleNamespace(user=SimpleNamespace(id="u2", role=UserRole.MEMBER))

    assert "Athena" in asyncio.run(sps.resolve_active_content("main"))
    assert asyncio.run(sps.resolve_active_content("auto_title")) == ""
    v1_id = asyncio.run(sps.resolve_active_version_id("compression"))
    assert v1_id in versions

    with pytest.raises(DomainException) as exc:
        asyncio.run(sps.get_current(member, "main"))  # type: ignore[arg-type]
    assert exc.value.status_code == 403

    with pytest.raises(DomainException) as exc:
        asyncio.run(sps.get_current(ctx, "invalid_kind"))  # type: ignore[arg-type]
    assert exc.value.status_code == 422

    cur = asyncio.run(sps.get_current(ctx, "main"))  # type: ignore[arg-type]
    assert cur.version == 1
    assert asyncio.run(sps.list_versions(ctx, "main")).total == 1  # type: ignore[arg-type]
    assert asyncio.run(sps.get_version(ctx, "main", cur.id)).id == cur.id  # type: ignore[arg-type]

    with pytest.raises(DomainException) as exc:
        asyncio.run(sps.get_version(ctx, "main", "spv_missing"))  # type: ignore[arg-type]
    assert exc.value.status_code == 404

    with pytest.raises(DomainException) as exc:
        asyncio.run(
            sps.save_version(
                ctx,  # type: ignore[arg-type]
                "main",
                SaveSystemPromptRequest(content="v2", expected_current_version_id="wrong"),
            )
        )
    assert exc.value.status_code == 409

    v2 = asyncio.run(
        sps.save_version(
            ctx,  # type: ignore[arg-type]
            "main",
            SaveSystemPromptRequest(content="v2 prompt", note="n", expected_current_version_id=cur.id),
        )
    )
    assert v2.version == 2

    with pytest.raises(DomainException) as exc:
        asyncio.run(
            sps.restore_version(
                ctx,  # type: ignore[arg-type]
                "main",
                RestoreSystemPromptRequest(source_version_id="spv_missing"),
            )
        )
    assert exc.value.status_code == 404

    v3 = asyncio.run(
        sps.restore_version(
            ctx,  # type: ignore[arg-type]
            "main",
            RestoreSystemPromptRequest(
                source_version_id=cur.id, expected_current_version_id=v2.id
            ),
        )
    )
    assert v3.version == 3 and v3.restored_from_version_id == cur.id
