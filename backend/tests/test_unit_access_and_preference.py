"""Unit tests for AccessPolicyService, AccessPolicyEvaluator, and PreferenceService."""

from __future__ import annotations

import asyncio
from datetime import datetime, timezone
from types import SimpleNamespace
from unittest.mock import AsyncMock, MagicMock

import pytest
from access.entity.resource_visibility_grant_entity import ResourceVisibilityGrantEntity
from access.model.access_models import (
    GrantTargetType,
    ResourceAccessTarget,
    UserAccessSnapshot,
    VisibilityGrantInput,
)
from access.model.resource_type import ResourceType
from access.model.visibility_scope import VisibilityScope
from access.service.access_policy_evaluator import AccessPolicyEvaluator
from access.service.access_policy_service import AccessPolicyService
from preference.entity.user_memory_entity import UserMemoryEntity
from preference.entity.user_work_profile_entity import UserWorkProfileEntity
from preference.model.preference_models import (
    CreateMemoryRequest,
    UpdateMemoryRequest,
    UpdateWorkProfileRequest,
)
from preference.service.preference_service import PreferenceService
from security.model.user_role import UserRole
from web.domain_exception import DomainException


def _now() -> datetime:
    return datetime.now(timezone.utc)


def test_access_policy_evaluator_all_matrix_cases() -> None:
    personal_target = ResourceAccessTarget(
        ResourceType.SKILL, "sk_1", VisibilityScope.PERSONAL, "u1", None
    )
    company_target = ResourceAccessTarget(
        ResourceType.SKILL, "sk_2", VisibilityScope.COMPANY, "u_admin", None
    )
    dept_target = ResourceAccessTarget(
        ResourceType.SKILL, "sk_3", VisibilityScope.DEPARTMENT, "u_owner", "dept_eng"
    )

    inactive = UserAccessSnapshot("u1", UserRole.SUPER_ADMIN, False, frozenset(), frozenset(), frozenset())
    assert AccessPolicyEvaluator.can_read(None, company_target) is False
    assert AccessPolicyEvaluator.can_read(inactive, company_target) is False
    assert AccessPolicyEvaluator.can_manage(None, company_target) is False
    assert AccessPolicyEvaluator.can_manage(inactive, company_target) is False

    member = UserAccessSnapshot(
        "u1", UserRole.MEMBER, True, frozenset({"dept_child"}), frozenset({"dept_root", "dept_child"}), frozenset()
    )
    dept_admin = UserAccessSnapshot(
        "u_da", UserRole.DEPT_ADMIN, True, frozenset({"dept_other"}), frozenset({"dept_other"}), frozenset({"dept_eng"})
    )
    super_admin = UserAccessSnapshot(
        "u_sa", UserRole.SUPER_ADMIN, True, frozenset(), frozenset(), frozenset()
    )

    assert AccessPolicyEvaluator.can_read(member, personal_target) is True
    assert AccessPolicyEvaluator.can_read(super_admin, personal_target) is False
    assert AccessPolicyEvaluator.can_manage(member, personal_target) is True
    assert AccessPolicyEvaluator.can_manage(super_admin, personal_target) is False

    assert AccessPolicyEvaluator.can_read(member, company_target) is True
    assert AccessPolicyEvaluator.can_read(super_admin, company_target) is True
    assert AccessPolicyEvaluator.can_manage(super_admin, company_target) is True
    assert AccessPolicyEvaluator.can_manage(dept_admin, company_target) is False

    owner_snap = UserAccessSnapshot("u_owner", UserRole.MEMBER, True, frozenset(), frozenset(), frozenset())
    assert AccessPolicyEvaluator.can_read(owner_snap, dept_target) is True
    assert AccessPolicyEvaluator.can_read(dept_admin, dept_target) is True
    assert AccessPolicyEvaluator.can_manage(dept_admin, dept_target) is True

    dept_member = UserAccessSnapshot("u_m", UserRole.MEMBER, True, frozenset({"dept_eng"}), frozenset({"dept_eng"}), frozenset())
    assert AccessPolicyEvaluator.can_read(dept_member, dept_target) is True
    assert AccessPolicyEvaluator.can_manage(dept_member, dept_target) is False

    assert AccessPolicyEvaluator.can_read(member, dept_target, []) is False
    g_user = ResourceVisibilityGrantEntity(
        id="g1", resource_type="skill", resource_id="sk_3", target_type="user", target_id="u1", include_subdepartments=False, created_at=_now()
    )
    assert AccessPolicyEvaluator.can_read(member, dept_target, [g_user]) is True

    g_dept_sub = ResourceVisibilityGrantEntity(
        id="g2", resource_type="skill", resource_id="sk_3", target_type="department", target_id="dept_root", include_subdepartments=True, created_at=_now()
    )
    assert AccessPolicyEvaluator.can_read(member, dept_target, [g_dept_sub]) is True

    g_dept_exact = ResourceVisibilityGrantEntity(
        id="g3", resource_type="skill", resource_id="sk_3", target_type="department", target_id="dept_child", include_subdepartments=False, created_at=_now()
    )
    assert AccessPolicyEvaluator.can_read(member, dept_target, [g_dept_exact]) is True


def test_access_policy_service_snapshot_grants_and_require_manage_scope() -> None:
    d_root = SimpleNamespace(id="d_root", parent_id=None, path="/d_root", status="active")
    d_child = SimpleNamespace(id="d_child", parent_id="d_root", path="/d_root/d_child", status="active")
    d_inactive = SimpleNamespace(id="d_off", parent_id=None, path="/d_off", status="archived")

    u_sa = SimpleNamespace(id="u_sa", role="super_admin", status="active", deleted_time=None)
    u_da = SimpleNamespace(id="u_da", role="dept_admin", status="active", deleted_time=None)
    u_off = SimpleNamespace(id="u_off", role="member", status="disabled", deleted_time=None)

    user_repo = MagicMock()
    user_repo.select_by_id = AsyncMock(
        side_effect=lambda uid: {"u_sa": u_sa, "u_da": u_da, "u_off": u_off}.get(uid)
    )
    dept_repo = MagicMock()
    dept_repo.list_active = AsyncMock(return_value=[d_root, d_child])
    dept_repo.select_by_id = AsyncMock(
        side_effect=lambda did: {"d_root": d_root, "d_child": d_child, "d_off": d_inactive}.get(did)
    )
    ud_repo = MagicMock()
    ud_repo.list_by_user_id = AsyncMock(return_value=[SimpleNamespace(department_id="d_child")])
    scope_repo = MagicMock()
    scope_repo.list_by_user_id = AsyncMock(
        return_value=[SimpleNamespace(department_id="d_root", include_subdepartments=True)]
    )
    grant_repo = MagicMock()
    grant_repo.list_by_resource = AsyncMock(return_value=[])
    grant_repo.replace_grants = AsyncMock()

    svc = AccessPolicyService(user_repo, dept_repo, ud_repo, scope_repo, grant_repo)

    assert asyncio.run(svc.get_user_snapshot("u_missing")) is None
    snap_sa = asyncio.run(svc.get_user_snapshot("u_sa"))
    assert snap_sa is not None and snap_sa.managed_department_ids == frozenset({"d_root", "d_child"})

    snap_da = asyncio.run(svc.get_user_snapshot("u_da"))
    assert snap_da is not None and "d_child" in snap_da.managed_department_ids
    assert "d_root" in snap_da.ancestor_department_ids

    target = ResourceAccessTarget(ResourceType.SKILL, "sk_1", VisibilityScope.DEPARTMENT, "u_sa", "d_child")
    assert asyncio.run(svc.can_read("u_da", target)) is True
    assert asyncio.run(svc.can_manage("u_da", target)) is True

    asyncio.run(
        svc.replace_grants(
            ResourceType.SKILL,
            "sk_1",
            [
                VisibilityGrantInput(target_type=GrantTargetType.USER, target_id="u_da", include_subdepartments=True),
                VisibilityGrantInput(target_type=GrantTargetType.DEPARTMENT, target_id="d_root", include_subdepartments=False),
                VisibilityGrantInput(target_type=GrantTargetType.DEPARTMENT, target_id="d_root", include_subdepartments=True),
            ],
        )
    )
    saved_entities = grant_repo.replace_grants.call_args.args[2]
    assert len(saved_entities) == 2
    dept_grant = next(e for e in saved_entities if e.target_type == "department")
    assert dept_grant.include_subdepartments is True

    for bad_grant in [
        VisibilityGrantInput(target_type=GrantTargetType.USER, target_id="   ", include_subdepartments=False),
        VisibilityGrantInput(target_type=GrantTargetType.USER, target_id="u_off", include_subdepartments=False),
        VisibilityGrantInput(target_type=GrantTargetType.DEPARTMENT, target_id="d_off", include_subdepartments=False),
    ]:
        with pytest.raises(DomainException) as exc:
            asyncio.run(svc.replace_grants(ResourceType.SKILL, "sk_1", [bad_grant]))
        assert exc.value.code == "grant_target_invalid"

    with pytest.raises(DomainException) as exc:
        asyncio.run(svc.require_manage_scope("u_off", VisibilityScope.PERSONAL, None))
    assert exc.value.status_code == 403

    with pytest.raises(DomainException) as exc:
        asyncio.run(svc.require_manage_scope("u_da", VisibilityScope.COMPANY, None))
    assert exc.value.status_code == 403

    with pytest.raises(DomainException) as exc:
        asyncio.run(svc.require_manage_scope("u_da", VisibilityScope.DEPARTMENT, ""))
    assert exc.value.code == "owner_department_id_required"

    with pytest.raises(DomainException) as exc:
        asyncio.run(svc.require_manage_scope("u_da", VisibilityScope.DEPARTMENT, "d_off"))
    assert exc.value.code == "department_not_found"

    d_other = SimpleNamespace(id="d_other", parent_id=None, path="/d_other", status="active")
    dept_repo.select_by_id = AsyncMock(return_value=d_other)
    with pytest.raises(DomainException) as exc:
        asyncio.run(svc.require_manage_scope("u_da", VisibilityScope.DEPARTMENT, "d_other"))
    assert exc.value.status_code == 403

    assert asyncio.run(svc.require_manage_scope("u_sa", VisibilityScope.DEPARTMENT, "d_other")) is not None


def test_preference_service_profile_memories_and_prompt_context() -> None:
    profile_holder: list[UserWorkProfileEntity | None] = [None]
    memories: dict[str, UserMemoryEntity] = {}

    prof_repo = MagicMock()
    prof_repo.select_by_user_id = AsyncMock(side_effect=lambda uid: profile_holder[0])

    async def _upsert_prof(e: UserWorkProfileEntity) -> None:
        profile_holder[0] = e

    prof_repo.upsert = AsyncMock(side_effect=_upsert_prof)

    mem_repo = MagicMock()
    mem_repo.list_by_user_id = AsyncMock(side_effect=lambda uid: list(memories.values()))

    async def _ins_mem(e: UserMemoryEntity) -> None:
        memories[e.id] = e

    mem_repo.insert = AsyncMock(side_effect=_ins_mem)
    mem_repo.select_visible = AsyncMock(side_effect=lambda uid, mid: memories.get(mid))
    mem_repo.update_entity = AsyncMock(side_effect=_ins_mem)
    mem_repo.soft_delete = AsyncMock(side_effect=lambda uid, mid, ts: memories.pop(mid, None) is not None)

    svc = PreferenceService(prof_repo, mem_repo)

    p0 = asyncio.run(svc.get_profile("u1"))
    assert p0.custom_instructions == "" and p0.memory_enabled is True
    assert asyncio.run(svc.build_preference_prompt_context("u1")) is None

    p1 = asyncio.run(
        svc.update_profile("u1", UpdateWorkProfileRequest(custom_instructions="  Be concise  ", memory_enabled=True))
    )
    assert p1.custom_instructions == "Be concise"

    m1 = asyncio.run(svc.create_memory("u1", CreateMemoryRequest(content="  Use Python 3.12  ")))
    assert m1.content == "Use Python 3.12"
    assert asyncio.run(svc.list_memories("u1")).total == 1

    ctx_text = asyncio.run(svc.build_preference_prompt_context("u1"))
    assert ctx_text is not None and "Be concise" in ctx_text and "Use Python 3.12" in ctx_text

    m1_upd = asyncio.run(svc.update_memory("u1", m1.id, UpdateMemoryRequest(content="Use Python 3.14")))
    assert m1_upd.content == "Use Python 3.14"

    with pytest.raises(DomainException) as exc:
        asyncio.run(svc.update_memory("u1", "mem_missing", UpdateMemoryRequest(content="x")))
    assert exc.value.status_code == 404

    for i in range(49):
        memories[f"m_{i}"] = UserMemoryEntity(
            id=f"m_{i}", user_id="u1", content="c", source="manual", created_at=_now(), updated_at=_now()
        )
    with pytest.raises(DomainException) as exc:
        asyncio.run(svc.create_memory("u1", CreateMemoryRequest(content="overflow")))
    assert exc.value.code == "user_memory_limit_reached"

    asyncio.run(svc.delete_memory("u1", m1.id))
    with pytest.raises(DomainException) as exc:
        asyncio.run(svc.delete_memory("u1", m1.id))
    assert exc.value.status_code == 404

    asyncio.run(svc.update_profile("u1", UpdateWorkProfileRequest(custom_instructions="", memory_enabled=False)))
    with pytest.raises(DomainException) as exc:
        asyncio.run(svc.create_memory("u1", CreateMemoryRequest(content="blocked")))
    assert exc.value.code == "user_memory_disabled"
