"""企业组织架构管理服务（对应 OrgService.java）。"""

from __future__ import annotations

from config.time_config import TimeConfig
from security.model.auth_context import AuthContext
from security.model.user_role import UserRole
from web.domain_exception import DomainException

from common.ids import Ids
from org.client.feishu_client import FeishuClient
from org.entity.department_entity import DepartmentEntity
from org.entity.dept_admin_scope_entity import DeptAdminScopeEntity
from org.entity.user_entity import UserEntity
from org.model.org_models import (
    DepartmentListResponse,
    DepartmentResponse,
    DeptAdminScopeItem,
    FeishuSyncResponse,
    OrgUserListResponse,
    OrgUserResponse,
    UpdateUserRoleRequest,
    UpdateUserStatusRequest,
)
from org.repository.department_repository import DepartmentRepository
from org.repository.dept_admin_scope_repository import DeptAdminScopeRepository
from org.repository.user_department_repository import UserDepartmentRepository
from org.repository.user_repository import UserRepository


class OrgService:
    """管理部门树查询、成员分权角色变更、状态启停与飞书通讯录同步。"""

    def __init__(
        self,
        department_repository: DepartmentRepository,
        user_repository: UserRepository,
        user_department_repository: UserDepartmentRepository,
        dept_admin_scope_repository: DeptAdminScopeRepository,
        feishu_client: FeishuClient | None = None,
    ) -> None:
        self._department_repository = department_repository
        self._user_repository = user_repository
        self._user_department_repository = user_department_repository
        self._dept_admin_scope_repository = dept_admin_scope_repository
        self._feishu_client = feishu_client

    async def list_departments(self, ctx: AuthContext) -> DepartmentListResponse:
        if ctx.user.role not in {UserRole.SUPER_ADMIN, UserRole.DEPT_ADMIN}:
            raise DomainException(403, "admin_required")
        depts = await self._department_repository.list_active()
        return DepartmentListResponse(
            items=[
                DepartmentResponse(
                    id=d.id,
                    external_id=d.external_id,
                    parent_id=d.parent_id,
                    name=d.name,
                    path=d.path,
                    order_index=d.order_index,
                    status=d.status,
                )
                for d in depts
            ]
        )

    async def list_users(
        self,
        ctx: AuthContext,
        *,
        keyword: str | None = None,
        status: str | None = None,
        role: str | None = None,
        page: int = 1,
        page_size: int = 50,
    ) -> OrgUserListResponse:
        if ctx.user.role not in {UserRole.SUPER_ADMIN, UserRole.DEPT_ADMIN}:
            raise DomainException(403, "admin_required")
        users = await self._user_repository.list_users(
            keyword=keyword,
            status=status,
            role=role,
            offset=max(0, (page - 1) * page_size),
            limit=max(1, min(100, page_size)),
        )
        items = [await self._to_user_response(u) for u in users]
        return OrgUserListResponse(items=items)

    async def update_user_role(
        self, ctx: AuthContext, user_id: str, req: UpdateUserRoleRequest
    ) -> OrgUserResponse:
        if ctx.user.role is not UserRole.SUPER_ADMIN:
            raise DomainException(403, "super_admin_required")
        try:
            role = UserRole.from_value(req.role)
        except ValueError as exc:
            raise DomainException(422, "user_role_invalid") from exc
        user = await self._user_repository.select_by_id(user_id)
        if user is None or user.deleted_time is not None:
            raise DomainException(404, "user_not_found")
        now = TimeConfig.utc_now()
        user.role = role.value
        user.updated_at = now
        await self._user_repository.upsert(user)
        scopes: list[DeptAdminScopeEntity] = []
        if role is UserRole.DEPT_ADMIN:
            active_depts = {d.id: d for d in await self._department_repository.list_active()}
            seen_dept_ids: set[str] = set()
            for item in req.admin_scopes:
                dept_id = item.department_id.strip()
                if dept_id not in active_depts:
                    raise DomainException(422, "department_not_found")
                if dept_id in seen_dept_ids:
                    continue
                seen_dept_ids.add(dept_id)
                scopes.append(
                    DeptAdminScopeEntity(
                        user_id=user.id,
                        department_id=dept_id,
                        include_subdepartments=item.include_subdepartments,
                        granted_by=ctx.user.id,
                        created_at=now,
                    )
                )
        await self._dept_admin_scope_repository.replace_for_user(user.id, scopes)
        return await self._to_user_response(user)

    async def update_user_status(
        self, ctx: AuthContext, user_id: str, req: UpdateUserStatusRequest
    ) -> OrgUserResponse:
        if ctx.user.role is not UserRole.SUPER_ADMIN:
            raise DomainException(403, "super_admin_required")
        if req.status not in {"active", "disabled"}:
            raise DomainException(422, "user_status_invalid")
        user = await self._user_repository.select_by_id(user_id)
        if user is None or user.deleted_time is not None:
            raise DomainException(404, "user_not_found")
        user.status = req.status
        user.updated_at = TimeConfig.utc_now()
        await self._user_repository.upsert(user)
        return await self._to_user_response(user)

    @staticmethod
    def build_department_path(parent_path: str | None, dept_id: str) -> str:
        """构造一致的部门物化路径，如 /dept_root/dept_child。"""
        clean_id = dept_id.strip().strip("/")
        if not parent_path or not parent_path.strip():
            return f"/{clean_id}"
        return f"{parent_path.rstrip('/')}/{clean_id}"

    @classmethod
    def reconcile_department_paths(
        cls, departments: list[DepartmentEntity]
    ) -> list[DepartmentEntity]:
        """校验部门层级无环并统一修正所有部门的物化 path。"""
        by_id = {d.id: d for d in departments}
        resolved: dict[str, str] = {}

        def resolve_one(dept_id: str, visiting: set[str]) -> str:
            if dept_id in resolved:
                return resolved[dept_id]
            if dept_id in visiting:
                raise DomainException(422, "department_hierarchy_cycle")
            dept = by_id[dept_id]
            visiting.add(dept_id)
            parent_path: str | None = None
            if dept.parent_id and dept.parent_id in by_id:
                parent_path = resolve_one(dept.parent_id, visiting)
            visiting.remove(dept_id)
            path = cls.build_department_path(parent_path, dept.id)
            dept.path = path
            resolved[dept_id] = path
            return path

        for dept in departments:
            resolve_one(dept.id, set())
        return departments

    async def sync_from_feishu(self, ctx: AuthContext | None = None) -> FeishuSyncResponse:
        if ctx is not None and ctx.user.role is not UserRole.SUPER_ADMIN:
            raise DomainException(403, "super_admin_required")
        if self._feishu_client is None or not self._feishu_client.is_enabled:
            raise DomainException(503, "feishu_disabled")
        try:
            tenant_token = await self._feishu_client.get_tenant_access_token()
            raw_depts = (
                await self._feishu_client.list_departments(tenant_token)
                if hasattr(self._feishu_client, "list_departments")
                else []
            )
            now = TimeConfig.utc_now()
            existing_by_ext = {
                d.external_id: d
                for d in await self._department_repository.list_active()
                if d.external_id
            }
            synced_entities: list[DepartmentEntity] = []
            ext_to_id: dict[str, str] = {ext: d.id for ext, d in existing_by_ext.items()}
            for item in raw_depts:
                ext_id = str(
                    item.get("open_department_id") or item.get("department_id") or ""
                ).strip()
                if not ext_id:
                    continue
                if ext_id not in ext_to_id:
                    ext_to_id[ext_id] = Ids.new_id("dept")
            for item in raw_depts:
                ext_id = str(
                    item.get("open_department_id") or item.get("department_id") or ""
                ).strip()
                if not ext_id:
                    continue
                dept_id = ext_to_id[ext_id]
                raw_parent = str(item.get("parent_department_id") or "").strip()
                parent_id = ext_to_id.get(raw_parent) if raw_parent and raw_parent != "0" else None
                entity = existing_by_ext.get(ext_id) or DepartmentEntity(
                    id=dept_id,
                    external_id=ext_id,
                    parent_id=parent_id,
                    name=str(item.get("name") or ext_id).strip(),
                    path=f"/{dept_id}",
                    order_index=int(item.get("order") or 0),
                    status="active",
                    created_at=now,
                    updated_at=now,
                )
                entity.parent_id = parent_id
                entity.name = str(item.get("name") or entity.name).strip()
                entity.updated_at = now
                synced_entities.append(entity)

            if synced_entities:
                self.reconcile_department_paths(synced_entities)
                for entity in synced_entities:
                    await self._department_repository.upsert(entity)
            return FeishuSyncResponse(
                departments_synced=len(synced_entities),
                users_synced=0,
                synced_at=now,
            )
        except DomainException:
            raise
        except Exception as exc:
            raise DomainException(502, "feishu_sync_failed") from exc

    async def _to_user_response(self, user: UserEntity) -> OrgUserResponse:
        depts = await self._user_department_repository.list_by_user_id(user.id)
        scopes = await self._dept_admin_scope_repository.list_by_user_id(user.id)
        return OrgUserResponse(
            id=user.id,
            email=user.email,
            display_name=user.display_name,
            status=user.status,
            role=user.role,
            auth_provider=user.auth_provider,
            employee_no=user.employee_no,
            avatar_url=user.avatar_url,
            job_title=user.job_title,
            department_ids=[d.department_id for d in depts],
            admin_scopes=[
                DeptAdminScopeItem(
                    department_id=s.department_id,
                    include_subdepartments=s.include_subdepartments,
                )
                for s in scopes
            ],
            created_at=user.created_at,
            updated_at=user.updated_at,
        )
