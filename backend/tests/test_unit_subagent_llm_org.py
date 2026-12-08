"""Unit tests for SubagentService, ModelProfileService, OrgService, and FeishuClient."""

from __future__ import annotations

import asyncio
from datetime import datetime, timezone
from types import SimpleNamespace
from typing import Any
from unittest.mock import AsyncMock, MagicMock, patch

import httpx
import pytest
from config.athena_properties import AthenaProperties, FeishuProperties
from llm.entity.llm_compression_policy_version_entity import LlmCompressionPolicyVersionEntity
from llm.entity.llm_default_model_profile_entity import LlmDefaultModelProfileEntity
from llm.entity.llm_model_profile_version_entity import LlmModelProfileVersionEntity
from llm.model.llm_models import (
    CompressionPolicyRequest,
    CreateModelProfileRequest,
    UpdateModelProfileRequest,
)
from llm.service.model_profile_service import ModelProfileService
from org.client.feishu_client import FeishuClient
from org.entity.department_entity import DepartmentEntity
from org.entity.user_entity import UserEntity
from org.model.org_models import DeptAdminScopeItem, UpdateUserRoleRequest, UpdateUserStatusRequest
from org.service.org_service import OrgService
from security.crypto.secret_cipher import SecretCipher
from security.model.user_role import UserRole
from subagent.entity.subagent_entity import SubagentEntity
from subagent.model.subagent_models import CreateSubagentRequest, UpdateSubagentRequest
from subagent.service.subagent_service import SubagentService
from web.domain_exception import DomainException


def _now() -> datetime:
    return datetime.now(timezone.utc)


def _ctx(role: UserRole = UserRole.SUPER_ADMIN, user_id: str = "usr_1") -> Any:
    return SimpleNamespace(
        user=SimpleNamespace(id=user_id, role=role, email="u@test.com", status="active")
    )


# ---------------------------------------------------------------------------
# SubagentService tests
# ---------------------------------------------------------------------------


def test_subagent_service_full_lifecycle() -> None:
    store: dict[str, SubagentEntity] = {}
    repo = MagicMock()

    async def _insert(e: SubagentEntity) -> None:
        store[e.id] = e

    async def _update(e: SubagentEntity) -> None:
        store[e.id] = e

    async def _select(sid: str) -> SubagentEntity | None:
        return store.get(sid)

    async def _list_active() -> list[SubagentEntity]:
        return [s for s in store.values() if s.deleted_time is None]

    async def _soft_del(sid: str, ts: datetime) -> None:
        if sid in store:
            store[sid].deleted_time = ts

    repo.insert = AsyncMock(side_effect=_insert)
    repo.update_entity = AsyncMock(side_effect=_update)
    repo.select_by_id = AsyncMock(side_effect=_select)
    repo.list_active = AsyncMock(side_effect=_list_active)
    repo.soft_delete = AsyncMock(side_effect=_soft_del)

    access = MagicMock()
    access.require_manage_scope = AsyncMock()
    access.can_read = AsyncMock(return_value=True)
    access.can_manage = AsyncMock(return_value=True)

    tool_gov = MagicMock()
    tool_gov.list_visible_tools = AsyncMock(
        return_value=SimpleNamespace(
            items=[
                SimpleNamespace(
                    tool_id="builtin_dispatch_subagents",
                    display_name="Dispatch",
                    model_name="dispatch_subagents",
                    description="forbidden",
                    tool_kind="builtin",
                    requires_approval=False,
                ),
                SimpleNamespace(
                    tool_id="builtin_search",
                    display_name="Search",
                    model_name="search",
                    description="search docs",
                    tool_kind="builtin",
                    requires_approval=False,
                ),
                SimpleNamespace(
                    tool_id="mcpt_1",
                    display_name=None,
                    model_name="jira_get",
                    description="get issue",
                    tool_kind="mcp",
                    requires_approval=True,
                ),
            ]
        )
    )

    svc = SubagentService(repo, access, tool_gov)
    admin = _ctx(UserRole.SUPER_ADMIN)
    member = _ctx(UserRole.MEMBER)

    # Non-admin rejected
    with pytest.raises(DomainException) as exc:
        asyncio.run(svc.list_subagents(member))
    assert exc.value.status_code == 403

    # Forbidden tools (both singular and plural) rejected
    for forbidden_tid in ("builtin_dispatch_subagent", "dispatch_subagent", "builtin_dispatch_subagents"):
        with pytest.raises(DomainException) as exc:
            asyncio.run(
                svc.create_subagent(
                    admin,
                    CreateSubagentRequest(
                        slug="s1",
                        name="Sub",
                        description="desc",
                        system_prompt="prompt",
                        allowed_tool_ids=[forbidden_tid],
                    ),
                )
            )
        assert exc.value.code == "subagent_forbidden_tool"

    # Invalid visibility scope
    with pytest.raises(DomainException) as exc:
        asyncio.run(
            svc.create_subagent(
                admin,
                CreateSubagentRequest(
                    slug="s1",
                    name="Sub",
                    description="desc",
                    system_prompt="prompt",
                    visibility_scope="bad_scope",
                ),
            )
        )
    assert exc.value.status_code == 422

    # Create
    created = asyncio.run(
        svc.create_subagent(
            admin,
            CreateSubagentRequest(
                slug="  researcher  ",
                name="  Researcher  ",
                description="  desc  ",
                system_prompt="  sys  ",
                allowed_tool_ids=["builtin_search"],
                allowed_skill_ids=["sk_1"],
                max_llm_requests=6,
                visibility_scope="company",
            ),
        )
    )
    assert created.slug == "researcher"
    assert created.max_rounds == 6

    # list_subagents with enabled filter
    all_list = asyncio.run(svc.list_subagents(admin, enabled=True))
    assert all_list.total == 1
    disabled_list = asyncio.run(svc.list_subagents(admin, enabled=False))
    assert disabled_list.total == 0

    # list_available_tools (with and without tool_governance_service)
    avail = asyncio.run(svc.list_available_tools(admin))
    assert len(avail.groups) == 2
    assert avail.groups[0].group_key == "builtin"
    assert len(avail.groups[0].items) == 1
    assert avail.groups[1].group_key == "mcp"

    svc_no_gov = SubagentService(repo, access, None)
    assert asyncio.run(svc_no_gov.list_available_tools(admin)).groups == []

    # get_subagent (found, denied, missing)
    assert asyncio.run(svc.get_subagent(admin, created.id)).id == created.id
    access.can_read = AsyncMock(return_value=False)
    with pytest.raises(DomainException) as exc:
        asyncio.run(svc.get_subagent(admin, created.id))
    assert exc.value.status_code == 403
    access.can_read = AsyncMock(return_value=True)

    with pytest.raises(DomainException) as exc:
        asyncio.run(svc.get_subagent(admin, "sub_missing"))
    assert exc.value.status_code == 404

    # update_subagent
    updated = asyncio.run(
        svc.update_subagent(
            admin,
            created.id,
            UpdateSubagentRequest(
                name="New Name",
                description="New Desc",
                system_prompt="New Prompt",
                model_profile_id="llm_1",
                allowed_tool_ids=["mcpt_1"],
                allowed_skill_ids=["sk_2"],
                max_rounds=4,
                max_llm_requests=5,
                slug="new-slug",
                visibility_scope="company",
                enabled=False,
            ),
        )
    )
    assert updated.name == "New Name"
    assert updated.max_rounds == 5
    assert updated.enabled is False

    # set_subagent_enabled
    re_enabled = asyncio.run(svc.set_subagent_enabled(admin, created.id, True))
    assert re_enabled.enabled is True

    # can_manage denied
    access.can_manage = AsyncMock(return_value=False)
    with pytest.raises(DomainException) as exc:
        asyncio.run(svc.delete_subagent(admin, created.id))
    assert exc.value.status_code == 403
    access.can_manage = AsyncMock(return_value=True)

    # delete_subagent
    asyncio.run(svc.delete_subagent(admin, created.id))
    assert store[created.id].deleted_time is not None


# ---------------------------------------------------------------------------
# ModelProfileService tests
# ---------------------------------------------------------------------------


def test_model_profile_service_lifecycle_and_compression_policy() -> None:
    versions: list[LlmModelProfileVersionEntity] = []
    default_holder: list[LlmDefaultModelProfileEntity | None] = [None]
    policies: dict[str, LlmCompressionPolicyVersionEntity] = {}
    current_policy: list[Any] = [None]

    prof_repo = MagicMock()

    async def _insert_prof(e: LlmModelProfileVersionEntity) -> None:
        versions.append(e)

    async def _list_latest() -> list[LlmModelProfileVersionEntity]:
        latest: dict[str, LlmModelProfileVersionEntity] = {}
        for v in versions:
            if v.deleted_at is None:
                latest[v.profile_id] = v
        return list(latest.values())

    async def _select_latest(pid: str) -> LlmModelProfileVersionEntity | None:
        matches = [v for v in versions if v.profile_id == pid and v.deleted_at is None]
        return matches[-1] if matches else None

    async def _soft_del(pid: str, ts: datetime) -> None:
        for v in versions:
            if v.profile_id == pid:
                v.deleted_at = ts

    prof_repo.insert = AsyncMock(side_effect=_insert_prof)
    prof_repo.list_latest_all = AsyncMock(side_effect=_list_latest)
    prof_repo.select_latest_by_profile_id = AsyncMock(side_effect=_select_latest)
    prof_repo.soft_delete_by_profile_id = AsyncMock(side_effect=_soft_del)

    default_repo = MagicMock()
    default_repo.get_default = AsyncMock(side_effect=lambda: default_holder[0])

    async def _upsert_default(e: LlmDefaultModelProfileEntity) -> None:
        default_holder[0] = e

    default_repo.upsert = AsyncMock(side_effect=_upsert_default)

    policy_repo = MagicMock()
    policy_repo.next_version = AsyncMock(return_value=1)

    async def _insert_pol(e: LlmCompressionPolicyVersionEntity) -> None:
        policies[e.id] = e

    policy_repo.insert = AsyncMock(side_effect=_insert_pol)
    policy_repo.select_by_id = AsyncMock(side_effect=lambda pid: policies.get(pid))

    cur_pol_repo = MagicMock()
    cur_pol_repo.get_current = AsyncMock(side_effect=lambda: current_policy[0])

    async def _upsert_cur_pol(e: Any) -> None:
        current_policy[0] = e

    cur_pol_repo.upsert = AsyncMock(side_effect=_upsert_cur_pol)

    cipher = SecretCipher(b"9" * 32, 1)
    svc = ModelProfileService(prof_repo, default_repo, policy_repo, cur_pol_repo, cipher)
    admin = _ctx(UserRole.SUPER_ADMIN)
    dept_admin = _ctx(UserRole.DEPT_ADMIN)

    # Non-super-admin rejected
    with pytest.raises(DomainException) as exc:
        asyncio.run(svc.list_profiles(dept_admin))
    assert exc.value.status_code == 403

    # Invariant validations: bad URL, max_output > context, parallel without tools
    for bad_req in [
        CreateModelProfileRequest(
            name="m", model="gpt", base_url="ftp://bad", api_key="sk-1"
        ),
        CreateModelProfileRequest(
            name="m",
            model="gpt",
            base_url="https://api.example.com/v1",
            api_key="sk-1",
            context_window_tokens=2048,
            max_output_tokens=4096,
        ),
        CreateModelProfileRequest(
            name="m",
            model="gpt",
            base_url="https://api.example.com/v1",
            api_key="sk-1",
            supports_tools=False,
            supports_parallel_tool_calls=True,
        ),
    ]:
        with pytest.raises(DomainException) as exc:
            asyncio.run(svc.create_profile(admin, bad_req))
        assert exc.value.status_code == 422

    # Missing cipher -> 503
    svc_no_cipher = ModelProfileService(prof_repo, default_repo, policy_repo, cur_pol_repo, None)
    with pytest.raises(DomainException) as exc:
        asyncio.run(
            svc_no_cipher.create_profile(
                admin,
                CreateModelProfileRequest(
                    name="m", model="gpt", base_url="https://api.example.com/v1", api_key="sk-1"
                ),
            )
        )
    assert exc.value.status_code == 503

    # Create profile
    p1 = asyncio.run(
        svc.create_profile(
            admin,
            CreateModelProfileRequest(
                name="  GPT-4o  ",
                model="gpt-4o",
                base_url="https://api.example.com/v1",
                api_key="sk-secret-1",
                scenario_label="  general  ",
                scenario_description="  通用对话模型  ",
            ),
        )
    )
    assert p1.name == "GPT-4o"
    assert p1.scenario_label == "general"
    assert p1.scenario_description == "通用对话模型"

    # resolve_runtime_api_key
    assert asyncio.run(svc.resolve_runtime_api_key(versions[-1])) == "sk-secret-1"
    with pytest.raises(DomainException) as exc:
        asyncio.run(svc_no_cipher.resolve_runtime_api_key(versions[-1]))
    assert exc.value.status_code == 503

    # set_default_profile + list_profiles + list_user_catalog
    def_resp = asyncio.run(svc.set_default_profile(admin, p1.profile_id))
    assert def_resp.is_default is True

    with pytest.raises(DomainException) as exc:
        asyncio.run(svc.set_default_profile(admin, "llm_missing"))
    assert exc.value.status_code == 404

    listed = asyncio.run(svc.list_profiles(admin))
    assert listed.default_profile_id == p1.profile_id
    catalog = asyncio.run(svc.list_user_catalog())
    assert catalog.default_model_id == p1.profile_id

    # update_profile empty / not found / version conflict / default protection / blank api_key
    with pytest.raises(DomainException) as exc:
        asyncio.run(svc.update_profile(admin, p1.profile_id, UpdateModelProfileRequest()))
    assert exc.value.status_code == 422

    with pytest.raises(DomainException) as exc:
        asyncio.run(svc.update_profile(admin, "llm_none", UpdateModelProfileRequest(name="X")))
    assert exc.value.status_code == 404

    with pytest.raises(DomainException) as exc:
        asyncio.run(
            svc.update_profile(
                admin, p1.profile_id, UpdateModelProfileRequest(name="X", expected_version=99)
            )
        )
    assert exc.value.status_code == 409

    with pytest.raises(DomainException) as exc:
        asyncio.run(
            svc.update_profile(admin, p1.profile_id, UpdateModelProfileRequest(enabled=False))
        )
    assert exc.value.code == "model_profile_in_use_as_default"

    with pytest.raises(DomainException) as exc:
        asyncio.run(
            svc.update_profile(admin, p1.profile_id, UpdateModelProfileRequest(api_key="   "))
        )
    assert exc.value.code == "llm_model_credential_invalid"

    # update_profile happy path with new api_key
    p1_v2 = asyncio.run(
        svc.update_profile(
            admin,
            p1.profile_id,
            UpdateModelProfileRequest(
                name="GPT-4o v2",
                scenario_label="   ",
                api_key="sk-secret-2",
                temperature=0.2,
                expected_version=1,
            ),
        )
    )
    assert p1_v2.id == p1.id
    assert p1_v2.profile_id == p1.profile_id
    assert p1_v2.version == 2
    assert p1_v2.scenario_label is None
    assert p1_v2.scenario_description == "通用对话模型"
    assert versions[-1].id == p1.id
    assert asyncio.run(svc.resolve_runtime_api_key(versions[-1])) == "sk-secret-2"

    # 更新 scenario_description 并支持空串归一化为 None
    p1_v3 = asyncio.run(
        svc.update_profile(
            admin,
            p1.profile_id,
            UpdateModelProfileRequest(scenario_description="  深度推理场景  ", expected_version=2),
        )
    )
    assert p1_v3.scenario_description == "深度推理场景"
    p1_v4 = asyncio.run(
        svc.update_profile(
            admin,
            p1.profile_id,
            UpdateModelProfileRequest(scenario_description="   ", expected_version=3),
        )
    )
    assert p1_v4.scenario_description is None

    # set_enabled & delete_profile on default rejected
    with pytest.raises(DomainException) as exc:
        asyncio.run(svc.set_enabled(admin, p1.profile_id, False))
    assert exc.value.status_code == 409

    with pytest.raises(DomainException) as exc:
        asyncio.run(svc.delete_profile(admin, p1.profile_id))
    assert exc.value.status_code == 409

    # Create second profile, toggle enabled, then delete
    p2 = asyncio.run(
        svc.create_profile(
            admin,
            CreateModelProfileRequest(
                name="Mini", model="gpt-4o-mini", base_url="https://api.example.com/v1", api_key="sk-2"
            ),
        )
    )
    p2_off = asyncio.run(svc.set_enabled(admin, p2.profile_id, False))
    assert p2_off.enabled is False
    asyncio.run(svc.delete_profile(admin, p2.profile_id))
    assert asyncio.run(prof_repo.select_latest_by_profile_id(p2.profile_id)) is None

    # Compression policy: empty -> invalid ratio -> missing model -> save -> get
    empty_pol = asyncio.run(svc.get_compression_policy(admin))
    assert empty_pol.id is None

    with pytest.raises(DomainException) as exc:
        asyncio.run(
            svc.save_compression_policy(
                admin,
                CompressionPolicyRequest(
                    compression_model_profile_id=p1.profile_id,
                    trigger_tokens=64000,
                    recent_ratio=0.6,
                    recent_token_cap=16000,
                    summary_ratio=0.5,
                    summary_token_cap=2000,
                ),
            )
        )
    assert exc.value.status_code == 422

    with pytest.raises(DomainException) as exc:
        asyncio.run(
            svc.save_compression_policy(
                admin,
                CompressionPolicyRequest(
                    compression_model_profile_id="llm_missing",
                    trigger_tokens=64000,
                    recent_ratio=0.3,
                    recent_token_cap=16000,
                    summary_ratio=0.1,
                    summary_token_cap=2000,
                ),
            )
        )
    assert exc.value.status_code == 404

    saved_pol = asyncio.run(
        svc.save_compression_policy(
            admin,
            CompressionPolicyRequest(
                compression_model_profile_id=p1.profile_id,
                trigger_tokens=64000,
                recent_ratio=0.3,
                recent_token_cap=16000,
                summary_ratio=0.1,
                summary_token_cap=2000,
            ),
        )
    )
    assert saved_pol.id is not None
    loaded_pol = asyncio.run(svc.get_compression_policy(admin))
    assert loaded_pol.id == saved_pol.id
    assert loaded_pol.compression_model_profile_id == p1.profile_id
    assert loaded_pol.trigger_tokens == 64000
    assert loaded_pol.recent_ratio == 0.3
    assert loaded_pol.recent_token_cap == 16000
    assert loaded_pol.summary_ratio == 0.1
    assert loaded_pol.summary_token_cap == 2000


# ---------------------------------------------------------------------------
# OrgService tests
# ---------------------------------------------------------------------------


def test_org_service_departments_users_roles_and_feishu_sync() -> None:
    now = _now()
    dept_root = DepartmentEntity(
        id="dept_root",
        external_id="od_root",
        parent_id=None,
        name="Root",
        path="/dept_root",
        order_index=0,
        status="active",
        created_at=now,
        updated_at=now,
    )
    user1 = UserEntity(
        id="usr_target",
        email="target@example.com",
        password_hash="h",
        display_name="Target",
        status="active",
        role="user",
        auth_provider="local",
        created_at=now,
        updated_at=now,
    )

    dept_repo = MagicMock()
    dept_repo.list_active = AsyncMock(return_value=[dept_root])
    dept_repo.upsert = AsyncMock()

    user_repo = MagicMock()
    user_repo.list_users = AsyncMock(return_value=[user1])
    user_repo.select_by_id = AsyncMock(side_effect=lambda uid: user1 if uid == user1.id else None)
    user_repo.upsert = AsyncMock()

    user_dept_repo = MagicMock()
    user_dept_repo.list_by_user_id = AsyncMock(
        return_value=[SimpleNamespace(department_id="dept_root")]
    )

    scope_repo = MagicMock()
    scope_repo.list_by_user_id = AsyncMock(return_value=[])
    scope_repo.replace_for_user = AsyncMock()

    feishu = MagicMock()
    feishu.is_enabled = True
    feishu.get_tenant_access_token = AsyncMock(return_value="t_tok")
    feishu.list_departments = AsyncMock(
        return_value=[
            {"open_department_id": "od_root", "parent_department_id": "0", "name": "HQ", "order": 1},
            {"open_department_id": "od_child", "parent_department_id": "od_root", "name": "Eng", "order": 2},
            {"open_department_id": ""},
        ]
    )

    svc = OrgService(dept_repo, user_repo, user_dept_repo, scope_repo, feishu)
    admin = _ctx(UserRole.SUPER_ADMIN)
    member = _ctx(UserRole.MEMBER)

    # list_departments & list_users
    with pytest.raises(DomainException) as exc:
        asyncio.run(svc.list_departments(member))
    assert exc.value.status_code == 403
    assert len(asyncio.run(svc.list_departments(admin)).items) == 1

    with pytest.raises(DomainException) as exc:
        asyncio.run(svc.list_users(member))
    assert exc.value.status_code == 403
    assert len(asyncio.run(svc.list_users(admin)).items) == 1

    # update_user_role validations & dept_admin scopes deduplication
    with pytest.raises(DomainException) as exc:
        asyncio.run(svc.update_user_role(member, user1.id, UpdateUserRoleRequest(role="dept_admin")))
    assert exc.value.status_code == 403

    with pytest.raises(DomainException) as exc:
        asyncio.run(svc.update_user_role(admin, user1.id, UpdateUserRoleRequest(role="invalid")))
    assert exc.value.status_code == 422

    with pytest.raises(DomainException) as exc:
        asyncio.run(svc.update_user_role(admin, "usr_missing", UpdateUserRoleRequest(role="member")))
    assert exc.value.status_code == 404

    with pytest.raises(DomainException) as exc:
        asyncio.run(
            svc.update_user_role(
                admin,
                user1.id,
                UpdateUserRoleRequest(
                    role="dept_admin",
                    admin_scopes=[DeptAdminScopeItem(department_id="dept_unknown")],
                ),
            )
        )
    assert exc.value.code == "department_not_found"

    res_role = asyncio.run(
        svc.update_user_role(
            admin,
            user1.id,
            UpdateUserRoleRequest(
                role="dept_admin",
                admin_scopes=[
                    DeptAdminScopeItem(department_id="dept_root", include_subdepartments=True),
                    DeptAdminScopeItem(department_id="dept_root", include_subdepartments=False),
                ],
            ),
        )
    )
    assert res_role.role == "dept_admin"
    assert len(scope_repo.replace_for_user.call_args.args[1]) == 1

    # update_user_status
    with pytest.raises(DomainException) as exc:
        asyncio.run(svc.update_user_status(member, user1.id, UpdateUserStatusRequest(status="disabled")))
    assert exc.value.status_code == 403
    with pytest.raises(DomainException) as exc:
        asyncio.run(svc.update_user_status(admin, user1.id, UpdateUserStatusRequest(status="bad")))
    assert exc.value.status_code == 422
    with pytest.raises(DomainException) as exc:
        asyncio.run(svc.update_user_status(admin, "usr_none", UpdateUserStatusRequest(status="disabled")))
    assert exc.value.status_code == 404

    res_status = asyncio.run(
        svc.update_user_status(admin, user1.id, UpdateUserStatusRequest(status="disabled"))
    )
    assert res_status.status == "disabled"

    # reconcile_department_paths cycle detection
    c1 = DepartmentEntity(
        id="d1", external_id=None, parent_id="d2", name="A", path="/d1", order_index=0, status="active", created_at=now, updated_at=now
    )
    c2 = DepartmentEntity(
        id="d2", external_id=None, parent_id="d1", name="B", path="/d2", order_index=0, status="active", created_at=now, updated_at=now
    )
    with pytest.raises(DomainException) as exc:
        OrgService.reconcile_department_paths([c1, c2])
    assert exc.value.code == "department_hierarchy_cycle"

    # sync_from_feishu happy path, permission denied, disabled, upstream failure
    sync_res = asyncio.run(svc.sync_from_feishu(admin))
    assert sync_res.departments_synced == 2

    with pytest.raises(DomainException) as exc:
        asyncio.run(svc.sync_from_feishu(member))
    assert exc.value.status_code == 403

    feishu.get_tenant_access_token = AsyncMock(side_effect=RuntimeError("boom"))
    with pytest.raises(DomainException) as exc:
        asyncio.run(svc.sync_from_feishu(admin))
    assert exc.value.code == "feishu_sync_failed"

    feishu.is_enabled = False
    with pytest.raises(DomainException) as exc:
        asyncio.run(svc.sync_from_feishu(admin))
    assert exc.value.code == "feishu_disabled"


# ---------------------------------------------------------------------------
# FeishuClient tests
# ---------------------------------------------------------------------------


def test_feishu_client_oauth_and_departments() -> None:
    disabled_client = FeishuClient(AthenaProperties(feishu=FeishuProperties(enabled=False)))
    assert disabled_client.is_enabled is False
    with pytest.raises(DomainException) as exc:
        disabled_client.build_authorize_url("st1")
    assert exc.value.code == "feishu_disabled"
    with pytest.raises(DomainException) as exc:
        asyncio.run(disabled_client.get_tenant_access_token())
    assert exc.value.code == "feishu_disabled"

    props = AthenaProperties(
        feishu=FeishuProperties(
            enabled=True,
            app_id="cli_a",
            app_secret="sec_a",
            redirect_uri="https://app.test/cb",
            base_url="https://open.feishu.cn/",
        )
    )
    client = FeishuClient(props)
    url = client.build_authorize_url("state123")
    assert "app_id=cli_a" in url and "state=state123" in url

    class _FakeHttp:
        def __init__(self, responses: list[httpx.Response | Exception]) -> None:
            self._responses = list(responses)

        async def __aenter__(self) -> _FakeHttp:
            return self

        async def __aexit__(self, *args: Any) -> None:
            return None

        async def post(self, *args: Any, **kwargs: Any) -> httpx.Response:
            nxt = self._responses.pop(0)
            if isinstance(nxt, Exception):
                raise nxt
            return nxt

        async def get(self, *args: Any, **kwargs: Any) -> httpx.Response:
            nxt = self._responses.pop(0)
            if isinstance(nxt, Exception):
                raise nxt
            return nxt

    # get_tenant_access_token happy path & errors
    with patch(
        "org.client.feishu_client.HttpClientConfig.create_async_client",
        return_value=_FakeHttp([httpx.Response(200, json={"code": 0, "tenant_access_token": "tok"})]),
    ):
        assert asyncio.run(client.get_tenant_access_token()) == "tok"

    for bad_resp in [
        httpx.ReadTimeout("to"),
        httpx.Response(500, json={}),
        httpx.Response(200, json={"code": 999}),
        httpx.Response(200, json={"code": 0, "tenant_access_token": ""}),
    ]:
        with patch(
            "org.client.feishu_client.HttpClientConfig.create_async_client",
            return_value=_FakeHttp([bad_resp]),
        ):
            with pytest.raises(DomainException) as exc:
                asyncio.run(client.get_tenant_access_token())
            assert exc.value.status_code == 502

    # exchange_code_for_user happy path & error branches
    with (
        patch.object(client, "get_tenant_access_token", AsyncMock(return_value="t_tok")),
        patch(
            "org.client.feishu_client.HttpClientConfig.create_async_client",
            return_value=_FakeHttp(
                [
                    httpx.Response(200, json={"data": {"access_token": "u_tok"}}),
                    httpx.Response(200, json={"data": {"open_id": "ou_1", "name": "Alice"}}),
                ]
            ),
        ),
    ):
        info = asyncio.run(client.exchange_code_for_user("code1"))
    assert info["open_id"] == "ou_1"

    for err_resps in [
        [httpx.Response(500, json={})],
        [httpx.Response(200, json={"data": {}})],
        [httpx.Response(200, json={"data": {"access_token": "u_tok"}}), httpx.Response(500, json={})],
        [httpx.ReadTimeout("to")],
    ]:
        with (
            patch.object(client, "get_tenant_access_token", AsyncMock(return_value="t_tok")),
            patch(
                "org.client.feishu_client.HttpClientConfig.create_async_client",
                return_value=_FakeHttp(err_resps),
            ),
        ):
            with pytest.raises(DomainException) as exc:
                asyncio.run(client.exchange_code_for_user("code1"))
            assert exc.value.code == "feishu_auth_failed"

    # list_departments paginated & error branches
    with patch(
        "org.client.feishu_client.HttpClientConfig.create_async_client",
        return_value=_FakeHttp(
            [
                httpx.Response(
                    200,
                    json={
                        "code": 0,
                        "data": {
                            "items": [{"open_department_id": "d1"}],
                            "has_more": True,
                            "page_token": "p2",
                        },
                    },
                ),
                httpx.Response(
                    200,
                    json={
                        "code": 0,
                        "data": {"items": [{"open_department_id": "d2"}], "has_more": False},
                    },
                ),
            ]
        ),
    ):
        depts = asyncio.run(client.list_departments("t_tok"))
    assert [d["open_department_id"] for d in depts] == ["d1", "d2"]

    for err_resps in [
        [httpx.Response(500, json={})],
        [httpx.Response(200, json={"code": 1})],
        [httpx.ReadTimeout("to")],
    ]:
        with patch(
            "org.client.feishu_client.HttpClientConfig.create_async_client",
            return_value=_FakeHttp(err_resps),
        ):
            with pytest.raises(DomainException) as exc:
                asyncio.run(client.list_departments("t_tok"))
            assert exc.value.code == "feishu_sync_failed"
