"""Unit tests for SkillService and Tool module (Governance, ApprovalFormatter, BuiltinExecutor, Bridge)."""

from __future__ import annotations

import asyncio
import io
import time
import zipfile
from datetime import datetime, timezone
from types import SimpleNamespace
from typing import Any
from unittest.mock import AsyncMock, MagicMock

import pytest
from config.athena_properties import AthenaProperties, SandboxProperties
from mcp.client.mcp_transport_client import McpToolCallResult
from mcp.entity.mcp_server_entity import McpServerEntity
from mcp.entity.mcp_tool_entity import McpToolEntity
from security.model.user_role import UserRole
from skill.entity.skill_entity import SkillEntity
from skill.entity.skill_version_entity import SkillVersionEntity
from skill.model.skill_models import (
    AdminSkillMarkdownVersionRequest,
    CreateMarkdownSkillRequest,
    SkillConfigurationRequest,
)
from skill.service.skill_service import SkillService
from tool.model.tool_models import ToolBatchApprovalRequest, ToolMetadataPatchRequest
from tool.runtime.athena_tool_execution_bridge import AthenaToolExecutionBridge
from tool.runtime.builtin_tool_executor import BuiltinToolExecutor
from tool.runtime.mcp_identity_argument_binder import BindResult
from tool.service.tool_approval_formatter import ToolApprovalFormatter
from tool.service.tool_governance_service import ToolGovernanceService
from web.domain_exception import DomainException


def _now() -> datetime:
    return datetime.now(timezone.utc)


def _ctx(role: UserRole = UserRole.SUPER_ADMIN, user_id: str = "usr_1") -> Any:
    return SimpleNamespace(
        user=SimpleNamespace(id=user_id, role=role, email="u@test.com", status="active")
    )


def _make_skill_zip(md_content: str, extra_files: dict[str, bytes] | None = None) -> bytes:
    buf = io.BytesIO()
    with zipfile.ZipFile(buf, "w", zipfile.ZIP_DEFLATED) as zf:
        zf.writestr("SKILL.md", md_content)
        for path, data in (extra_files or {}).items():
            zf.writestr(path, data)
    return buf.getvalue()


# ---------------------------------------------------------------------------
# SkillService tests
# ---------------------------------------------------------------------------


def test_skill_service_markdown_zip_versions_idempotency_and_executions() -> None:
    skills: dict[str, SkillEntity] = {}
    versions: dict[str, list[SkillVersionEntity]] = {}
    ver_by_id: dict[str, SkillVersionEntity] = {}

    # Use a plain namespace/object without insert_with_initial_version first, then test with it
    class _FakeSkillRepo:
        async def insert(self, e: SkillEntity) -> None:
            skills[e.id] = e

        async def update_entity(self, e: SkillEntity) -> None:
            skills[e.id] = e

        async def select_by_id(self, sid: str) -> SkillEntity | None:
            return skills.get(sid)

        async def list_active(self, *, enabled_only: bool = False) -> list[SkillEntity]:
            return [
                s
                for s in skills.values()
                if s.deleted_time is None and (not enabled_only or s.enabled)
            ]

        async def soft_delete(self, sid: str, ts: datetime) -> None:
            if sid in skills:
                skills[sid].deleted_time = ts

    ver_repo = MagicMock()

    async def _insert_ver(v: SkillVersionEntity) -> None:
        versions.setdefault(v.skill_id, []).insert(0, v)
        ver_by_id[v.id] = v

    ver_repo.insert = AsyncMock(side_effect=_insert_ver)
    ver_repo.list_by_skill = AsyncMock(side_effect=lambda sid: list(versions.get(sid, [])))
    ver_repo.select_by_id = AsyncMock(side_effect=lambda vid: ver_by_id.get(vid))

    access = MagicMock()
    access.require_manage_scope = AsyncMock()
    access.can_read = AsyncMock(return_value=True)
    access.can_manage = AsyncMock(return_value=True)

    exe_repo = MagicMock()
    exe_row = SimpleNamespace(
        id="exe_1",
        tool_call_id="call_1",
        run_id="run_1",
        skill_id="sk_1",
        skill_version_id="skv_1",
        script_path="scripts/run.py",
        status="failed",
        exit_code=1,
        log_object_key="skill-logs/call_1.log",
        created_at=_now(),
        finished_at=_now(),
    )
    exe_repo.select_by_call_id = AsyncMock(
        side_effect=lambda cid: exe_row if cid == "call_1" else None
    )

    storage = MagicMock()
    storage.is_configured = True
    storage.put_bytes = AsyncMock()
    storage.get_bytes = AsyncMock(return_value=b"execution output log")

    svc = SkillService(_FakeSkillRepo(), ver_repo, access, exe_repo, storage)  # type: ignore[arg-type]
    admin = _ctx(UserRole.SUPER_ADMIN, "usr_admin")
    member = _ctx(UserRole.MEMBER, "usr_member")

    valid_md = "---\nname: Calc\ndescription: Math helper\nslug: calc-skill\n---\n# Guide\nDo math."

    # parse_markdown
    parsed = svc.parse_markdown(valid_md)
    assert parsed.name == "Calc" and parsed.description == "Math helper"

    # Empty guide & invalid scope
    with pytest.raises(DomainException) as exc:
        asyncio.run(
            svc.create_markdown_skill(
                admin,
                CreateMarkdownSkillRequest(
                    name="Empty", description="d", guide="   ", scope="personal"
                ),
            )
        )
    assert exc.value.code == "skill_markdown_empty"

    with pytest.raises(DomainException) as exc:
        asyncio.run(
            svc.create_markdown_skill(
                admin,
                CreateMarkdownSkillRequest(
                    name="Bad", description="d", guide=valid_md, scope="bad_scope"
                ),
            )
        )
    assert exc.value.status_code == 422

    # create_admin_markdown_skill with idempotency replay and conflict
    req_md = CreateMarkdownSkillRequest(
        name="Calc", description="Math", guide=valid_md, scope="company"
    )
    created = asyncio.run(svc.create_admin_markdown_skill(admin, req_md, idempotency_key="idem-1"))
    replayed = asyncio.run(svc.create_admin_markdown_skill(admin, req_md, idempotency_key="idem-1"))
    assert replayed.id == created.id

    with pytest.raises(DomainException) as exc:
        asyncio.run(
            svc.create_admin_markdown_skill(
                admin,
                CreateMarkdownSkillRequest(
                    name="Different", description="Math", guide=valid_md, scope="company"
                ),
                idempotency_key="idem-1",
            )
        )
    assert exc.value.code == "idempotency_key_conflict"

    # Invalid idempotency key
    with pytest.raises(DomainException) as exc:
        asyncio.run(svc.create_admin_markdown_skill(admin, req_md, idempotency_key="   "))
    assert exc.value.code == "idempotency_key_invalid"

    # Non-admin denied
    with pytest.raises(DomainException) as exc:
        asyncio.run(svc.list_admin_skills(member))
    assert exc.value.status_code == 403

    # import_admin_zip (metadata missing & happy path + replay)
    bad_zip = _make_skill_zip("---\nname: OnlyName\n---\nBody")
    with pytest.raises(DomainException) as exc:
        asyncio.run(svc.import_admin_zip(admin, bad_zip))
    assert exc.value.code == "skill_metadata_missing"

    good_zip = _make_skill_zip(valid_md, {"scripts/run.py": b"print('hi')"})
    imported = asyncio.run(svc.import_admin_zip(admin, good_zip, idempotency_key="zip-1"))
    assert imported.format == "package"
    assert imported.has_scripts is True
    imported_replay = asyncio.run(svc.import_admin_zip(admin, good_zip, idempotency_key="zip-1"))
    assert imported_replay.id == imported.id

    # list_readable_skills, list_admin_skills, list_versions, get_version
    assert asyncio.run(svc.list_readable_skills("usr_admin")).total == 2
    assert asyncio.run(svc.list_admin_skills(admin, page=1, page_size=1)).total == 2
    vlist = asyncio.run(svc.list_versions(admin, imported.id))
    assert vlist.total == 1
    v0 = asyncio.run(svc.get_version(admin, imported.id, vlist.items[0].id))
    assert v0.id == vlist.items[0].id
    with pytest.raises(DomainException) as exc:
        asyncio.run(svc.get_version(admin, imported.id, "skv_missing"))
    assert exc.value.status_code == 404

    # configure_skill revision conflict, bad version, and happy path
    with pytest.raises(DomainException) as exc:
        asyncio.run(
            svc.configure_skill(
                admin, imported.id, SkillConfigurationRequest(name="X", expected_revision=99)
            )
        )
    assert exc.value.status_code == 409

    with pytest.raises(DomainException) as exc:
        asyncio.run(
            svc.configure_skill(
                admin, imported.id, SkillConfigurationRequest(active_version_id="skv_bad")
            )
        )
    assert exc.value.status_code == 404

    cfg_res = asyncio.run(
        svc.configure_skill(
            admin,
            imported.id,
            SkillConfigurationRequest(
                name="Updated Zip",
                description="Updated Desc",
                enabled=False,
                script_requires_approval=False,
                visibility_scope="company",
                active_version_id=v0.id,
                expected_revision=1,
            ),
        )
    )
    assert cfg_res.name == "Updated Zip" and cfg_res.enabled is False

    # add_admin_zip_version & add_admin_markdown_version
    zip_v2 = asyncio.run(
        svc.add_admin_zip_version(
            admin, imported.id, good_zip, version_label="v2", activate=True, idempotency_key="zv2"
        )
    )
    assert len(zip_v2.versions) == 2
    assert (
        asyncio.run(
            svc.add_admin_zip_version(
                admin, imported.id, good_zip, version_label="v2", activate=True, idempotency_key="zv2"
            )
        ).id
        == imported.id
    )

    md_v3 = asyncio.run(
        svc.add_admin_markdown_version(
            admin,
            imported.id,
            AdminSkillMarkdownVersionRequest(
                guide=valid_md,
                version_label="v3",
                name="V3 Name",
                description="V3 Desc",
                activate=True,
                expected_revision=2,
            ),
            idempotency_key="mv3",
        )
    )
    assert len(md_v3.versions) == 3

    # Personal skill workflow
    pers = asyncio.run(
        svc.create_markdown_skill(
            member,
            CreateMarkdownSkillRequest(
                name="My Skill", description="Personal", guide=valid_md, scope="personal"
            ),
        )
    )
    assert asyncio.run(svc.list_personal_skills("usr_member")).total == 1
    pers_ent = asyncio.run(svc.require_personal_skill("usr_member", pers.id))
    with pytest.raises(DomainException) as exc:
        asyncio.run(svc.require_personal_skill("other_user", pers.id))
    assert exc.value.status_code == 404

    pers_v2 = asyncio.run(
        svc.add_personal_version_entity(
            "usr_member", pers_ent, valid_md, "v2", True, name="My Skill 2", description="P2"
        )
    )
    assert pers_v2.name == "My Skill 2"
    pers_upd = asyncio.run(
        svc.update_personal_entity(pers_ent, name="My Skill 3", description="P3", enabled=False)
    )
    assert pers_upd.enabled is False

    # get_execution & read_execution_log
    exe_resp = asyncio.run(svc.get_execution(admin, "call_1"))
    assert exe_resp.status == "failed" and exe_resp.log_available is True
    assert asyncio.run(svc.read_execution_log(admin, "call_1")) == "execution output log"
    with pytest.raises(DomainException):
        asyncio.run(svc.get_execution(admin, "call_missing"))
    with pytest.raises(DomainException):
        asyncio.run(svc.read_execution_log(admin, "call_missing"))

    # Idempotency TTL expiration & eviction
    svc._idempotency_store[("usr_admin", "op", "old")] = ("fp", "sk_x", time.monotonic() - 9999)
    assert svc._check_idempotency("usr_admin", "op", "old", "fp") is None

    # delete_admin_skill & delete_skill
    asyncio.run(svc.delete_admin_skill(admin, imported.id))
    asyncio.run(svc.delete_skill(member, pers.id))
    assert skills[imported.id].deleted_time is not None


# ---------------------------------------------------------------------------
# ToolGovernanceService tests
# ---------------------------------------------------------------------------


def test_tool_governance_service_catalog_and_admin_ops() -> None:
    mcp_tool_ent = McpToolEntity(
        id="mcpt_1",
        server_id="mcps_1",
        remote_name="jira_create",
        display_name="创建工单",
        description="desc",
        input_schema={"type": "object", "properties": {"title": {"type": "string"}}},
        result_labels_json={"id": "工单号"},
        requires_approval=True,
        enabled=True,
        created_at=_now(),
        updated_at=_now(),
    )
    mcp_service = MagicMock()
    mcp_service.list_servers = AsyncMock(
        return_value=SimpleNamespace(
            items=[
                SimpleNamespace(enabled=False, tools=[mcp_tool_ent]),
                SimpleNamespace(
                    enabled=True,
                    tools=[
                        SimpleNamespace(
                            id="mcpt_1",
                            server_id="mcps_1",
                            remote_name="jira_create",
                            display_name="创建工单",
                            description="desc",
                            input_schema={"type": "object"},
                            result_labels_json={"id": "工单号"},
                            requires_approval=True,
                            enabled=True,
                        ),
                        SimpleNamespace(
                            id="mcpt_off",
                            server_id="mcps_1",
                            remote_name="off_tool",
                            display_name="Off",
                            description="",
                            input_schema={},
                            result_labels_json={},
                            requires_approval=True,
                            enabled=False,
                        ),
                    ],
                ),
            ]
        )
    )
    binder = MagicMock()
    binder.project_schema_for_model.side_effect = lambda s: dict(s)
    sandbox_exec = MagicMock(is_available=True)

    tool_repo = MagicMock()
    tool_repo.list_all = AsyncMock(return_value=[mcp_tool_ent])
    tool_repo.select_by_id = AsyncMock(side_effect=lambda tid: mcp_tool_ent if tid == "mcpt_1" else None)
    tool_repo.update_entity = AsyncMock()
    tool_repo.batch_update_approval = AsyncMock(return_value=[mcp_tool_ent])

    svc = ToolGovernanceService(mcp_service, binder, sandbox_exec, tool_repo)
    admin = _ctx(UserRole.SUPER_ADMIN)
    member = _ctx(UserRole.MEMBER)

    # list_visible_tools & get_public_tool
    cat = asyncio.run(svc.list_visible_tools(member))
    assert cat.total == 4  # knowledge_search, save_user_memory, sandbox_execute, jira_create
    pub = asyncio.run(svc.get_public_tool(member, "mcpt_1"))
    assert pub.model_name == "jira_create"
    with pytest.raises(DomainException) as exc:
        asyncio.run(svc.get_public_tool(member, "nonexistent"))
    assert exc.value.status_code == 404

    # Admin guard
    with pytest.raises(DomainException) as exc:
        asyncio.run(svc.list_admin_tools(member))
    assert exc.value.status_code == 403

    # list_admin_tools (with repo and without repo fallback)
    admin_list = asyncio.run(svc.list_admin_tools(admin))
    assert admin_list.total == 4

    svc_no_repo = ToolGovernanceService(mcp_service, binder, None, None)
    assert asyncio.run(svc_no_repo.list_admin_tools(admin)).total >= 3
    with pytest.raises(DomainException):
        asyncio.run(svc_no_repo.get_admin_tool(admin, "mcpt_1"))
    with pytest.raises(DomainException):
        asyncio.run(
            svc_no_repo.batch_update_tool_approval(
                admin, ToolBatchApprovalRequest(tool_ids=["mcpt_1"], requires_approval=False)
            )
        )

    # get_admin_tool (builtin, mcp, missing)
    assert asyncio.run(svc.get_admin_tool(admin, "builtin_knowledge_search")).tool_kind == "builtin"
    assert asyncio.run(svc.get_admin_tool(admin, "mcpt_1")).tool_kind == "mcp"
    with pytest.raises(DomainException):
        asyncio.run(svc.get_admin_tool(admin, "mcpt_missing"))

    # update_tool_metadata (empty, builtin readonly, missing, happy path)
    with pytest.raises(DomainException) as exc:
        asyncio.run(svc.update_tool_metadata(admin, "mcpt_1", ToolMetadataPatchRequest()))
    assert exc.value.status_code == 422

    with pytest.raises(DomainException) as exc:
        asyncio.run(
            svc.update_tool_metadata(
                admin, "builtin_knowledge_search", ToolMetadataPatchRequest(enabled=False)
            )
        )
    assert exc.value.status_code == 409

    with pytest.raises(DomainException) as exc:
        asyncio.run(
            svc.update_tool_metadata(admin, "mcpt_none", ToolMetadataPatchRequest(enabled=False))
        )
    assert exc.value.status_code == 404

    patched = asyncio.run(
        svc.update_tool_metadata(
            admin,
            "mcpt_1",
            ToolMetadataPatchRequest(
                requires_approval=False,
                display_name=" 新名称 ",
                description=" 新描述 ",
                enabled=True,
                result_labels={"k": "标签"},
            ),
        )
    )
    assert patched.requires_approval is False and patched.display_name == "新名称"

    # batch_update_tool_approval success & missing mismatch
    batch_ok = asyncio.run(
        svc.batch_update_tool_approval(
            admin, ToolBatchApprovalRequest(tool_ids=["mcpt_1", "mcpt_1"], requires_approval=False)
        )
    )
    assert batch_ok.updated_count == 1

    tool_repo.batch_update_approval = AsyncMock(return_value=[])
    with pytest.raises(DomainException) as exc:
        asyncio.run(
            svc.batch_update_tool_approval(
                admin, ToolBatchApprovalRequest(tool_ids=["mcpt_1"], requires_approval=False)
            )
        )
    assert exc.value.status_code == 404


# ---------------------------------------------------------------------------
# ToolApprovalFormatter tests
# ---------------------------------------------------------------------------


def test_tool_approval_formatter_all_branches() -> None:
    card = ToolApprovalFormatter.format_approval_card(
        tool_id="builtin_sandbox_execute",
        tool_kind="builtin",
        model_name="sandbox_execute",
        approval_summary_template="执行 {runtime} 脚本，缺失 {unknown}\x00\n换行",
        parameter_labels={"runtime": "运行环境", "flag": "开关"},
        arguments={"runtime": "python", "flag": True, "secret_token": "sk-xxx"},
    )
    assert card.display_name == "沙盒执行脚本"
    assert card.business_summary == "执行 python 脚本，缺失 {unknown} 换行"
    assert len(card.formatted_arguments) == 2
    assert card.hidden_argument_count == 1

    # MCP display name & empty template
    assert (
        ToolApprovalFormatter.resolve_display_name(
            tool_id="mcpt_1", tool_kind="mcp", model_name="knowledge_search", meta_display_name="自定义"
        )
        == "自定义"
    )
    assert ToolApprovalFormatter.render_approval_summary("   ", {}) is None
    assert ToolApprovalFormatter.render_approval_summary("\x00\x01", {}) is None

    # project_whitelisted_results (structured, JSON text, invalid text, empty)
    assert ToolApprovalFormatter.project_whitelisted_results(None, {"a": "A"}) == []
    res_struct = ToolApprovalFormatter.project_whitelisted_results(
        {"structured": {"id": 42, "secret": "x"}}, {"id": "编号"}
    )
    assert len(res_struct) == 1 and res_struct[0].value == "42"

    res_json = ToolApprovalFormatter.project_whitelisted_results(
        {"text": '{"status": "ok"}'}, {"status": "状态"}
    )
    assert len(res_json) == 1 and res_json[0].value == "ok"

    assert ToolApprovalFormatter.project_whitelisted_results({"text": "not json"}, {"a": "A"}) == []

    # format_argument_value edge cases
    assert ToolApprovalFormatter.format_argument_value(None) == "无"
    assert ToolApprovalFormatter.format_argument_value(False) == "否"
    assert ToolApprovalFormatter.format_argument_value(3.14) == "3.14"
    assert ToolApprovalFormatter.format_argument_value([]) == "无"
    assert ToolApprovalFormatter.format_argument_value(["a", 1, True]) == "a、1、是"
    assert "k" in ToolApprovalFormatter.format_argument_value([{"k": 1}])
    assert ToolApprovalFormatter.format_argument_value({}) == "无"
    assert "x" in ToolApprovalFormatter.format_argument_value({"x": 1})
    assert ToolApprovalFormatter.format_argument_value("a" * 600).endswith("...")
    assert ToolApprovalFormatter.format_argument_value(object())

    # format_arguments legacy wrapper
    assert ToolApprovalFormatter.format_arguments(None) == ([], 0)
    items, hidden = ToolApprovalFormatter.format_arguments({"a": 1})
    assert len(items) == 1 and hidden == 0
    items2, hidden2 = ToolApprovalFormatter.format_arguments({"a": 1, "b": 2}, {"a": "甲"})
    assert len(items2) == 1 and hidden2 == 1


# ---------------------------------------------------------------------------
# BuiltinToolExecutor tests
# ---------------------------------------------------------------------------


def test_builtin_tool_executor_all_tools_and_error_paths() -> None:
    kb_hook = MagicMock()
    kb_hook.search = AsyncMock(return_value=SimpleNamespace(model_dump=lambda: {"hits": [1]}))

    pref = MagicMock()
    pref.create_memory = AsyncMock(
        return_value=SimpleNamespace(model_dump=lambda mode="json": {"id": "mem_1"})
    )

    file_svc = MagicMock()
    file_svc.list_files = AsyncMock(
        return_value=SimpleNamespace(model_dump=lambda mode="json": {"items": []})
    )
    file_svc.read_text = AsyncMock(
        return_value=SimpleNamespace(model_dump=lambda mode="json": {"text": "abc"})
    )

    skill_exec = MagicMock()
    skill_exec.execute_script = AsyncMock(return_value={"exit_code": 0})

    sandbox_exec = MagicMock()
    sandbox_exec.execute = AsyncMock(return_value={"status": "ok", "code": "sandbox_ok"})

    ex = BuiltinToolExecutor(
        knowledge_hook=kb_hook,
        preference_service=pref,
        session_file_service=file_svc,
        skill_script_executor=skill_exec,
        sandbox_tool_executor=sandbox_exec,
    )

    # Missing owner_id
    r0 = asyncio.run(
        ex.execute(tool_name="knowledge_search", arguments={}, run_id="r", session_id="s", owner_id="", tool_call_id="c")
    )
    assert r0["code"] == "tool_context_invalid"

    # knowledge_search ok & unavailable
    r_kb = asyncio.run(
        ex.execute(
            tool_name="knowledge_search",
            arguments={"query": "hi", "limit": 3},
            run_id="r",
            session_id="s",
            owner_id="u1",
            tool_call_id="c",
            knowledge_base_ids=["kb_1"],
        )
    )
    assert r_kb["status"] == "ok"
    r_kb_none = asyncio.run(
        ex.execute(
            tool_name="knowledge_search",
            arguments={"query": "hi"},
            run_id="r",
            session_id="s",
            owner_id="u1",
            tool_call_id="c",
            knowledge_base_ids=[],
        )
    )
    assert r_kb_none["code"] == "knowledge_unavailable"

    # save_user_memory ok, invalid content, DomainException, generic Exception
    r_mem = asyncio.run(
        ex.execute(
            tool_name="save_user_memory",
            arguments={"content": "Prefer concise answers"},
            run_id="r",
            session_id="s",
            owner_id="u1",
            tool_call_id="c",
        )
    )
    assert r_mem["status"] == "ok"

    r_mem_bad = asyncio.run(
        ex.execute(
            tool_name="save_user_memory",
            arguments={"content": 123},
            run_id="r",
            session_id="s",
            owner_id="u1",
            tool_call_id="c",
        )
    )
    assert r_mem_bad["code"] == "user_memory_content_invalid"

    pref.create_memory = AsyncMock(side_effect=DomainException(409, "user_memory_limit_reached"))
    r_mem_lim = asyncio.run(
        ex.execute(
            tool_name="save_user_memory",
            arguments={"content": "x"},
            run_id="r",
            session_id="s",
            owner_id="u1",
            tool_call_id="c",
        )
    )
    assert r_mem_lim["code"] == "user_memory_limit_reached"

    pref.create_memory = AsyncMock(side_effect=RuntimeError("db down"))
    r_mem_err = asyncio.run(
        ex.execute(
            tool_name="save_user_memory",
            arguments={"content": "x"},
            run_id="r",
            session_id="s",
            owner_id="u1",
            tool_call_id="c",
        )
    )
    assert r_mem_err["code"] == "user_memory_unavailable"

    # list_session_files ok, bad session, bad cursor, out-of-bounds limit, DomainException, Exception
    assert (
        asyncio.run(
            ex.execute(
                tool_name="list_session_files",
                arguments={"limit": 10},
                run_id="r",
                session_id="s1",
                owner_id="u1",
                tool_call_id="c",
            )
        )["status"]
        == "ok"
    )
    assert (
        asyncio.run(
            ex.execute(
                tool_name="list_session_files",
                arguments={},
                run_id="r",
                session_id="",
                owner_id="u1",
                tool_call_id="c",
            )
        )["code"]
        == "session_file_unavailable"
    )
    assert (
        asyncio.run(
            ex.execute(
                tool_name="list_session_files",
                arguments={"after_file_id": 123},
                run_id="r",
                session_id="s1",
                owner_id="u1",
                tool_call_id="c",
            )
        )["code"]
        == "session_file_cursor_invalid"
    )
    assert (
        asyncio.run(
            ex.execute(
                tool_name="list_session_files",
                arguments={"limit": 999},
                run_id="r",
                session_id="s1",
                owner_id="u1",
                tool_call_id="c",
            )
        )["code"]
        == "session_file_cursor_invalid"
    )

    # read_session_file ok, missing file_id, bad offset, DomainException, Exception
    assert (
        asyncio.run(
            ex.execute(
                tool_name="read_session_file",
                arguments={"file_id": "f1", "offset": 0, "limit_bytes": 100},
                run_id="r",
                session_id="s1",
                owner_id="u1",
                tool_call_id="c",
            )
        )["status"]
        == "ok"
    )
    assert (
        asyncio.run(
            ex.execute(
                tool_name="read_session_file",
                arguments={"file_id": ""},
                run_id="r",
                session_id="s1",
                owner_id="u1",
                tool_call_id="c",
            )
        )["code"]
        == "session_file_read_failed"
    )
    assert (
        asyncio.run(
            ex.execute(
                tool_name="read_session_file",
                arguments={"file_id": "f1", "offset": -1},
                run_id="r",
                session_id="s1",
                owner_id="u1",
                tool_call_id="c",
            )
        )["code"]
        == "session_file_read_failed"
    )
    file_svc.read_text = AsyncMock(side_effect=DomainException(404, "session_file_not_found"))
    assert (
        asyncio.run(
            ex.execute(
                tool_name="read_session_file",
                arguments={"file_id": "f1"},
                run_id="r",
                session_id="s1",
                owner_id="u1",
                tool_call_id="c",
            )
        )["code"]
        == "session_file_not_found"
    )

    # sandbox_execute, skill_execute, unknown tool
    assert (
        asyncio.run(
            ex.execute(
                tool_name="sandbox_execute",
                arguments={"runtime": "python", "script": "print(1)"},
                run_id="r",
                session_id="s1",
                owner_id="u1",
                tool_call_id="c",
            )
        )["status"]
        == "ok"
    )
    assert (
        asyncio.run(
            ex.execute(
                tool_name="skill_execute",
                arguments={"skill_id": "sk1", "skill_version_id": "v1", "script_path": "a.py"},
                run_id="r",
                session_id="s1",
                owner_id="u1",
                tool_call_id="c",
            )
        )["status"]
        == "ok"
    )
    assert (
        asyncio.run(
            ex.execute(
                tool_name="mystery_tool",
                arguments={},
                run_id="r",
                session_id="s1",
                owner_id="u1",
                tool_call_id="c",
            )
        )["code"]
        == "tool_unknown"
    )

    # Unconfigured services fallback
    ex_empty = BuiltinToolExecutor()
    assert (
        asyncio.run(
            ex_empty.execute(
                tool_name="save_user_memory", arguments={"content": "a"}, run_id="r", session_id="s", owner_id="u1", tool_call_id="c"
            )
        )["code"]
        == "user_memory_unavailable"
    )
    assert (
        asyncio.run(
            ex_empty.execute(
                tool_name="list_session_files", arguments={}, run_id="r", session_id="s", owner_id="u1", tool_call_id="c"
            )
        )["code"]
        == "file_tool_unavailable"
    )
    assert (
        asyncio.run(
            ex_empty.execute(
                tool_name="read_session_file", arguments={"file_id": "f1"}, run_id="r", session_id="s", owner_id="u1", tool_call_id="c"
            )
        )["code"]
        == "file_tool_unavailable"
    )
    assert (
        asyncio.run(
            ex_empty.execute(
                tool_name="sandbox_execute", arguments={}, run_id="r", session_id="s", owner_id="u1", tool_call_id="c"
            )
        )["code"]
        == "sandbox_isolation_required"
    )
    assert (
        asyncio.run(
            ex_empty.execute(
                tool_name="skill_execute", arguments={}, run_id="r", session_id="s", owner_id="u1", tool_call_id="c"
            )
        )["code"]
        == "tool_unavailable"
    )


# ---------------------------------------------------------------------------
# AthenaToolExecutionBridge tests
# ---------------------------------------------------------------------------


def test_athena_tool_execution_bridge_resolve_and_execute() -> None:
    builtin = MagicMock()
    builtin.execute = AsyncMock(
        return_value={
            "status": "ok",
            "code": "ok",
            "data": {"output": "x" * (AthenaToolExecutionBridge.MAX_OUTPUT_CHARS + 100), "artifacts": ["a.txt"]},
        }
    )

    mcp_service = MagicMock()
    mcp_service.open_server_secrets = AsyncMock(return_value={"Authorization": "Bearer t"})

    http_server = McpServerEntity(
        id="mcps_http",
        name="HTTP",
        transport="http",
        config_json={"url": "https://mcp.test/rpc"},
        config_version=1,
        enabled=True,
        visibility_scope="company",
        created_by="u1",
        created_at=_now(),
        updated_at=_now(),
    )
    stdio_server = McpServerEntity(
        id="mcps_stdio",
        name="Stdio",
        transport="stdio",
        config_json={"command": "python3", "args": ["-m", "srv"]},
        config_version=1,
        enabled=True,
        visibility_scope="company",
        created_by="u1",
        created_at=_now(),
        updated_at=_now(),
    )
    tool_http = McpToolEntity(
        id="mcpt_http",
        server_id="mcps_http",
        remote_name="remote_get",
        display_name="Get",
        description="desc",
        input_schema={"type": "object", "properties": {"id": {"type": "string"}}},
        result_labels_json={"status": "状态"},
        requires_approval=True,
        enabled=True,
        created_at=_now(),
        updated_at=_now(),
    )
    tool_stdio = McpToolEntity(
        id="mcpt_stdio",
        server_id="mcps_stdio",
        remote_name="local_run",
        display_name="Run",
        description="desc",
        input_schema={"type": "object", "properties": {}},
        result_labels_json={},
        requires_approval=False,
        enabled=True,
        created_at=_now(),
        updated_at=_now(),
    )

    server_repo = MagicMock()
    server_repo.list_active = AsyncMock(return_value=[http_server, stdio_server])
    server_repo.select_by_id = AsyncMock(
        side_effect=lambda sid: {"mcps_http": http_server, "mcps_stdio": stdio_server}.get(sid)
    )

    tool_repo = MagicMock()
    tool_repo.list_enabled_by_servers = AsyncMock(return_value=[tool_http, tool_stdio])
    tool_repo.select_by_id = AsyncMock(
        side_effect=lambda tid: {"mcpt_http": tool_http, "mcpt_stdio": tool_stdio}.get(tid)
    )

    transport = MagicMock()
    transport.call_http = AsyncMock(
        return_value=McpToolCallResult(
            ok=True, code="mcp_ok", message="ok", text='{"status":"done"}', structured={"status": "done"}
        )
    )
    transport.call_stdio = AsyncMock(
        return_value=McpToolCallResult(ok=True, code="mcp_ok", message="ok", text="ran")
    )

    binder = MagicMock()
    binder.project_schema_for_model.side_effect = lambda s: dict(s)
    binder.bind_arguments_json = AsyncMock(
        return_value=BindResult(ok=True, effective_arguments_json='{"id":"1"}')
    )

    sub_repo = MagicMock()
    sub_repo.list_active = AsyncMock(
        return_value=[
            SimpleNamespace(
                id="sub_1",
                visibility_scope="company",
                owner_id="u1",
                owner_department_id=None,
            )
        ]
    )

    bridge = AthenaToolExecutionBridge(
        builtin,
        mcp_service,
        server_repo,
        tool_repo,
        transport,
        binder,
        subagent_repository=sub_repo,
        properties=AthenaProperties(sandbox=SandboxProperties(tool_enabled=True)),
    )

    # Empty owner_id -> empty tools
    assert asyncio.run(bridge.resolve_run_tools(owner_id="")).tools == []

    # Full resolve with sandbox, MCP, and subagent
    resolved = asyncio.run(bridge.resolve_run_tools(owner_id="u1", knowledge_base_ids=["kb_1"]))
    assert "knowledge_search" in resolved.by_name
    assert "sandbox_execute" in resolved.by_name
    assert "remote_get" in resolved.by_name
    assert "dispatch_subagent" in resolved.by_name

    # Subagent depth=1 + allowed_tool_ids filter
    sub_resolved = asyncio.run(
        bridge.resolve_run_tools(
            owner_id="u1",
            depth=1,
            allowed_tool_ids=["builtin_save_user_memory", "builtin_dispatch_subagent"],
        )
    )
    assert list(sub_resolved.by_name.keys()) == ["save_user_memory"]

    # execute_tool: invalid arguments
    bad_args = asyncio.run(
        bridge.execute_tool(
            tool_kind="builtin",
            tool_id="builtin_knowledge_search",
            tool_name="knowledge_search",
            arguments={},
            input_schema={"type": "object", "required": ["query"], "properties": {"query": {"type": "string"}}},
            run_id="r1",
            session_id="s1",
            owner_id="u1",
            tool_call_id="c1",
        )
    )
    assert bad_args["code"] == "tool_arguments_invalid"

    # execute_tool: builtin with truncation & artifacts
    ok_builtin = asyncio.run(
        bridge.execute_tool(
            tool_kind="builtin",
            tool_id="builtin_save_user_memory",
            tool_name="save_user_memory",
            arguments={"content": "hi"},
            input_schema=None,
            run_id="r1",
            session_id="s1",
            owner_id="u1",
            tool_call_id="c1",
        )
    )
    assert ok_builtin["status"] == "ok"
    assert ok_builtin["truncated"] is True
    assert ok_builtin["artifacts"] == ["a.txt"]

    # execute_tool: MCP HTTP with whitelisted_results
    ok_http = asyncio.run(
        bridge.execute_tool(
            tool_kind="mcp",
            tool_id="mcpt_http",
            tool_name="remote_get",
            arguments={"id": "1"},
            input_schema=None,
            run_id="r1",
            session_id="s1",
            owner_id="u1",
            tool_call_id="c1",
        )
    )
    assert ok_http["status"] == "ok"
    assert ok_http["whitelisted_results"][0]["label"] == "状态"

    # execute_tool: MCP stdio
    ok_stdio = asyncio.run(
        bridge.execute_tool(
            tool_kind="mcp",
            tool_id="mcpt_stdio",
            tool_name="local_run",
            arguments={},
            input_schema=None,
            run_id="r1",
            session_id="s1",
            owner_id="u1",
            tool_call_id="c1",
        )
    )
    assert ok_stdio["status"] == "ok"

    # execute_tool: MCP missing tool, identity bind fail, unknown kind, unhandled exception
    miss_tool = asyncio.run(
        bridge.execute_tool(
            tool_kind="mcp",
            tool_id="mcpt_missing",
            tool_name="x",
            arguments={},
            input_schema=None,
            run_id="r1",
            session_id="s1",
            owner_id="u1",
            tool_call_id="c1",
        )
    )
    assert miss_tool["code"] == "tool_unavailable"

    binder.bind_arguments_json = AsyncMock(
        return_value=BindResult(ok=False, error_code="bind_fail", error_message="bad")
    )
    bind_fail = asyncio.run(
        bridge.execute_tool(
            tool_kind="mcp",
            tool_id="mcpt_http",
            tool_name="remote_get",
            arguments={},
            input_schema=None,
            run_id="r1",
            session_id="s1",
            owner_id="u1",
            tool_call_id="c1",
        )
    )
    assert bind_fail["code"] == "bind_fail"

    unk = asyncio.run(
        bridge.execute_tool(
            tool_kind="other",
            tool_id=None,
            tool_name="x",
            arguments={},
            input_schema=None,
            run_id="r1",
            session_id="s1",
            owner_id="u1",
            tool_call_id="c1",
        )
    )
    assert unk["code"] == "tool_unknown"

    builtin.execute = AsyncMock(side_effect=RuntimeError("unexpected crash"))
    crashed = asyncio.run(
        bridge.execute_tool(
            tool_kind="builtin",
            tool_id="x",
            tool_name="x",
            arguments={},
            input_schema=None,
            run_id="r1",
            session_id="s1",
            owner_id="u1",
            tool_call_id="c1",
        )
    )
    assert crashed["safe_error_code"] == "tool_execution_failed"


def test_builtin_tool_executor_knowledge_search_with_none_base_ids_and_project_id() -> None:
    """knowledge_base_ids 为 None 时应透传 project_id 给 knowledge_hook 并正常返回检索结果。"""

    class _Hook:
        def __init__(self) -> None:
            self.calls: list[tuple[str, list[str] | None, str, int, str | None]] = []

        async def search(
            self,
            owner_id: str,
            base_ids: list[str] | None,
            query: str,
            limit: int = 5,
            *,
            project_id: str | None = None,
        ) -> Any:
            self.calls.append((owner_id, base_ids, query, limit, project_id))
            return SimpleNamespace(model_dump=lambda: {"hits": [{"chunk_id": "chk_1"}]})

    hook = _Hook()
    executor = BuiltinToolExecutor(
        knowledge_hook=hook,  # type: ignore[arg-type]
        preference_service=MagicMock(),
        session_file_service=MagicMock(),
    )

    res = asyncio.run(
        executor.execute(
            tool_name="builtin_knowledge_search",
            arguments={"query": "报销制度", "limit": 3},
            run_id="r1",
            session_id="s1",
            owner_id="u1",
            tool_call_id="tc1",
            project_id="prj_1",
            knowledge_base_ids=None,
        )
    )
    assert res["status"] == "ok"
    assert res["code"] == "knowledge_search_ok"
    assert res["message"] == "已完成知识库检索。"
    assert res["summary"] == "已完成知识库检索。"
    assert hook.calls == [("u1", None, "报销制度", 3, "prj_1")]

    # 显式 [] 应直接返回 knowledge_unavailable 而不调用 hook
    disabled_res = asyncio.run(
        executor.execute(
            tool_name="builtin_knowledge_search",
            arguments={"query": "报销制度"},
            run_id="r1",
            session_id="s1",
            owner_id="u1",
            tool_call_id="tc2",
            project_id="prj_1",
            knowledge_base_ids=[],
        )
    )
    assert disabled_res["code"] == "knowledge_unavailable"
    assert len(hook.calls) == 1
