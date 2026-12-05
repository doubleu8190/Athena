"""组织架构管理 HTTP 控制器（对应 OrgController.java）。"""

from __future__ import annotations

from fastapi import APIRouter, Query, Request
from security.filter.auth_precheck_filter import require_auth

from org.model.org_models import (
    DepartmentListResponse,
    FeishuSyncResponse,
    OrgUserListResponse,
    OrgUserResponse,
    UpdateUserRoleRequest,
    UpdateUserStatusRequest,
)
from org.service.org_service import OrgService


def build_org_router(org_service: OrgService) -> APIRouter:
    router = APIRouter(prefix="/api/v1/admin/org", tags=["org"])

    @router.get("/departments", response_model=DepartmentListResponse)
    async def list_departments(request: Request) -> DepartmentListResponse:
        return await org_service.list_departments(require_auth(request))

    @router.get("/users", response_model=OrgUserListResponse)
    async def list_users(
        request: Request,
        keyword: str | None = None,
        status: str | None = None,
        role: str | None = None,
        page: int = Query(default=1, ge=1),
        page_size: int = Query(default=50, ge=1, le=100),
    ) -> OrgUserListResponse:
        return await org_service.list_users(
            require_auth(request),
            keyword=keyword,
            status=status,
            role=role,
            page=page,
            page_size=page_size,
        )

    @router.put("/users/{user_id}/role", response_model=OrgUserResponse)
    async def update_user_role(
        request: Request, user_id: str, body: UpdateUserRoleRequest
    ) -> OrgUserResponse:
        return await org_service.update_user_role(require_auth(request), user_id, body)

    @router.put("/users/{user_id}/status", response_model=OrgUserResponse)
    async def update_user_status(
        request: Request, user_id: str, body: UpdateUserStatusRequest
    ) -> OrgUserResponse:
        return await org_service.update_user_status(require_auth(request), user_id, body)

    @router.post("/sync", response_model=FeishuSyncResponse)
    async def sync_from_feishu(request: Request) -> FeishuSyncResponse:
        return await org_service.sync_from_feishu(require_auth(request))

    return router
