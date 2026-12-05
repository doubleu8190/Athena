"""工具治理 HTTP 控制器（对应 ToolController.java，共 6 个端点）。"""

from __future__ import annotations

from fastapi import APIRouter, Query, Request
from security.filter.auth_precheck_filter import require_auth

from tool.model.tool_models import (
    AdminToolBatchApprovalResponse,
    AdminToolListResponse,
    AdminToolResponse,
    ToolBatchApprovalRequest,
    ToolCatalogResponse,
    ToolDescriptorResponse,
    ToolMetadataPatchRequest,
)
from tool.service.tool_governance_service import ToolGovernanceService


def build_tool_router(service: ToolGovernanceService) -> APIRouter:
    router = APIRouter(tags=["tools"])

    @router.get("/api/v1/tools", response_model=ToolCatalogResponse)
    async def list_public_tools(
        request: Request,
        page: int = Query(default=1, ge=1),
        page_size: int = Query(default=20, ge=1, le=100),
    ) -> ToolCatalogResponse:
        return await service.list_visible_tools(
            require_auth(request), page=page, page_size=page_size
        )

    @router.get("/api/v1/tools/{tool_id}", response_model=ToolDescriptorResponse)
    async def get_public_tool(request: Request, tool_id: str) -> ToolDescriptorResponse:
        return await service.get_public_tool(require_auth(request), tool_id)

    @router.get("/api/v1/admin/tools", response_model=AdminToolListResponse)
    async def list_admin_tools(
        request: Request,
        page: int = Query(default=1, ge=1),
        page_size: int = Query(default=20, ge=1, le=100),
    ) -> AdminToolListResponse:
        return await service.list_admin_tools(require_auth(request), page=page, page_size=page_size)

    @router.get("/api/v1/admin/tools/{tool_id}", response_model=AdminToolResponse)
    async def get_admin_tool(request: Request, tool_id: str) -> AdminToolResponse:
        return await service.get_admin_tool(require_auth(request), tool_id)

    # 静态路径 /batch-approval 必须在动态路径 /{tool_id} 之前注册
    @router.patch(
        "/api/v1/admin/tools/batch-approval",
        response_model=AdminToolBatchApprovalResponse,
    )
    async def batch_update_approval(
        request: Request, body: ToolBatchApprovalRequest
    ) -> AdminToolBatchApprovalResponse:
        return await service.batch_update_tool_approval(require_auth(request), body)

    @router.patch("/api/v1/admin/tools/{tool_id}", response_model=AdminToolResponse)
    async def update_tool_policy(
        request: Request, tool_id: str, body: ToolMetadataPatchRequest
    ) -> AdminToolResponse:
        return await service.update_tool_metadata(require_auth(request), tool_id, body)

    return router
