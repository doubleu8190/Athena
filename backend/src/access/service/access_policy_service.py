"""统一权限策略服务（对应 AccessPolicyService.java）。"""

from __future__ import annotations

from collections.abc import Sequence

from config.time_config import TimeConfig
from org.repository.department_repository import DepartmentRepository
from org.repository.dept_admin_scope_repository import DeptAdminScopeRepository
from org.repository.user_department_repository import UserDepartmentRepository
from org.repository.user_repository import UserRepository
from security.model.user_role import UserRole
from web.domain_exception import DomainException

from access.entity.resource_visibility_grant_entity import ResourceVisibilityGrantEntity
from access.model.access_models import (
    GrantTargetType,
    ResourceAccessTarget,
    UserAccessSnapshot,
    VisibilityGrantInput,
)
from access.model.resource_type import ResourceType
from access.model.visibility_scope import VisibilityScope
from access.repository.resource_visibility_grant_repository import ResourceVisibilityGrantRepository
from access.service.access_policy_evaluator import AccessPolicyEvaluator
from common.ids import Ids


class AccessPolicyService:
    """加载用户组织权限快照并执行资源可见性与管理权限校验。"""

    def __init__(
        self,
        user_repository: UserRepository,
        department_repository: DepartmentRepository,
        user_department_repository: UserDepartmentRepository,
        dept_admin_scope_repository: DeptAdminScopeRepository,
        grant_repository: ResourceVisibilityGrantRepository,
    ) -> None:
        self._user_repository = user_repository
        self._department_repository = department_repository
        self._user_department_repository = user_department_repository
        self._dept_admin_scope_repository = dept_admin_scope_repository
        self._grant_repository = grant_repository

    async def get_user_snapshot(self, user_id: str) -> UserAccessSnapshot | None:
        user = await self._user_repository.select_by_id(user_id)
        if user is None or user.deleted_time is not None:
            return None
        is_active = user.status == "active"
        role = UserRole.from_value(user.role)
        user_depts = await self._user_department_repository.list_by_user_id(user_id)
        dept_ids = {ud.department_id for ud in user_depts}
        all_depts = await self._department_repository.list_active()
        by_id = {d.id: d for d in all_depts}

        ancestors: set[str] = set()
        for did in dept_ids:
            curr = by_id.get(did)
            while curr is not None:
                ancestors.add(curr.id)
                curr = by_id.get(curr.parent_id) if curr.parent_id else None

        managed: set[str] = set()
        if role is UserRole.SUPER_ADMIN:
            managed = set(by_id.keys())
        elif role is UserRole.DEPT_ADMIN:
            scopes = await self._dept_admin_scope_repository.list_by_user_id(user_id)
            for scope in scopes:
                managed.add(scope.department_id)
                if scope.include_subdepartments:
                    root = by_id.get(scope.department_id)
                    if root is not None:
                        prefix = root.path.rstrip("/") + "/"
                        for d in all_depts:
                            if d.id == root.id or d.path.startswith(prefix):
                                managed.add(d.id)

        return UserAccessSnapshot(
            user_id=user.id,
            role=role,
            is_active=is_active,
            department_ids=frozenset(dept_ids),
            ancestor_department_ids=frozenset(ancestors),
            managed_department_ids=frozenset(managed),
        )

    async def can_read(self, user_id: str, target: ResourceAccessTarget) -> bool:
        snapshot = await self.get_user_snapshot(user_id)
        grants = await self._grant_repository.list_by_resource(
            target.resource_type.value, target.resource_id
        )
        return AccessPolicyEvaluator.can_read(snapshot, target, grants)

    async def can_manage(self, user_id: str, target: ResourceAccessTarget) -> bool:
        snapshot = await self.get_user_snapshot(user_id)
        return AccessPolicyEvaluator.can_manage(snapshot, target)

    async def replace_grants(
        self,
        resource_type: ResourceType,
        resource_id: str,
        grants: Sequence[VisibilityGrantInput],
    ) -> None:
        """校验授权目标合法性并去重后原子替换资源可见性授权。"""
        now = TimeConfig.utc_now()
        deduped: dict[tuple[GrantTargetType, str], VisibilityGrantInput] = {}
        for item in grants:
            target_id = (item.target_id or "").strip()
            if not target_id:
                raise DomainException(422, "grant_target_invalid")
            key = (item.target_type, target_id)
            existing = deduped.get(key)
            if existing is None:
                if item.target_type is GrantTargetType.USER:
                    user = await self._user_repository.select_by_id(target_id)
                    if user is None or user.deleted_time is not None or user.status != "active":
                        raise DomainException(422, "grant_target_invalid")
                elif item.target_type is GrantTargetType.DEPARTMENT:
                    dept = await self._department_repository.select_by_id(target_id)
                    if dept is None or dept.status != "active":
                        raise DomainException(422, "grant_target_invalid")
                deduped[key] = VisibilityGrantInput(
                    target_type=item.target_type,
                    target_id=target_id,
                    include_subdepartments=(
                        item.include_subdepartments
                        if item.target_type is GrantTargetType.DEPARTMENT
                        else False
                    ),
                )
            elif item.target_type is GrantTargetType.DEPARTMENT and item.include_subdepartments:
                deduped[key] = VisibilityGrantInput(
                    target_type=existing.target_type,
                    target_id=existing.target_id,
                    include_subdepartments=True,
                )

        entities = [
            ResourceVisibilityGrantEntity(
                id=Ids.new_id("rvg"),
                resource_type=resource_type.value,
                resource_id=resource_id,
                target_type=item.target_type.value,
                target_id=item.target_id,
                include_subdepartments=item.include_subdepartments,
                created_at=now,
            )
            for item in deduped.values()
        ]
        await self._grant_repository.replace_grants(resource_type.value, resource_id, entities)

    async def require_manage_scope(
        self,
        user_id: str,
        visibility_scope: VisibilityScope,
        owner_department_id: str | None,
    ) -> UserAccessSnapshot:
        snapshot = await self.get_user_snapshot(user_id)
        if snapshot is None or not snapshot.is_active:
            raise DomainException(403, "permission_denied")
        if (
            visibility_scope is VisibilityScope.COMPANY
            and snapshot.role is not UserRole.SUPER_ADMIN
        ):
            raise DomainException(403, "permission_denied")
        if visibility_scope is VisibilityScope.DEPARTMENT:
            if not owner_department_id or not owner_department_id.strip():
                raise DomainException(422, "owner_department_id_required")
            dept = await self._department_repository.select_by_id(owner_department_id.strip())
            if dept is None or dept.status != "active":
                raise DomainException(422, "department_not_found")
            if (
                snapshot.role is not UserRole.SUPER_ADMIN
                and owner_department_id.strip() not in snapshot.managed_department_ids
            ):
                raise DomainException(403, "permission_denied")
        return snapshot
