"""纯内存权限规则评估器（对应 AccessPolicyEvaluator.java）。"""

from __future__ import annotations

from collections.abc import Sequence

from security.model.user_role import UserRole

from access.entity.resource_visibility_grant_entity import ResourceVisibilityGrantEntity
from access.model.access_models import ResourceAccessTarget, UserAccessSnapshot
from access.model.grant_target_type import GrantTargetType
from access.model.visibility_scope import VisibilityScope


class AccessPolicyEvaluator:
    """依据用户角色、部门树与授权记录判定资源可读与可管理权限。"""

    @staticmethod
    def can_read(
        snapshot: UserAccessSnapshot | None,
        target: ResourceAccessTarget,
        grants: Sequence[ResourceVisibilityGrantEntity] = (),
    ) -> bool:
        if snapshot is None or not snapshot.is_active:
            return False
        if target.visibility_scope is VisibilityScope.PERSONAL:
            return target.owner_id == snapshot.user_id
        if snapshot.role is UserRole.SUPER_ADMIN:
            return True
        if target.visibility_scope is VisibilityScope.COMPANY:
            return True
        # 部门级资源：创建人、归属部门管理者、归属部门成员或显式授权命中均可读。
        if target.owner_id == snapshot.user_id:
            return True
        if (
            target.owner_department_id
            and target.owner_department_id in snapshot.managed_department_ids
        ):
            return True
        if target.owner_department_id and target.owner_department_id in snapshot.department_ids:
            return True
        for grant in grants:
            if (
                grant.target_type == GrantTargetType.USER.value
                and grant.target_id == snapshot.user_id
            ):
                return True
            if grant.target_type == GrantTargetType.DEPARTMENT.value:
                if grant.include_subdepartments:
                    if (
                        grant.target_id in snapshot.ancestor_department_ids
                        or grant.target_id in snapshot.department_ids
                    ):
                        return True
                elif grant.target_id in snapshot.department_ids:
                    return True
        return False

    @staticmethod
    def can_manage(
        snapshot: UserAccessSnapshot | None,
        target: ResourceAccessTarget,
    ) -> bool:
        if snapshot is None or not snapshot.is_active:
            return False
        if target.visibility_scope is VisibilityScope.PERSONAL:
            return target.owner_id == snapshot.user_id
        if snapshot.role is UserRole.SUPER_ADMIN:
            return True
        if target.visibility_scope is VisibilityScope.DEPARTMENT:
            if snapshot.role is UserRole.DEPT_ADMIN and target.owner_department_id:
                return target.owner_department_id in snapshot.managed_department_ids
        return False
