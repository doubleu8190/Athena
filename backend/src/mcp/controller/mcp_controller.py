"""MCP 管理 HTTP 控制器（对应 McpController.java，共 9 个端点）。"""

from __future__ import annotations

from fastapi import APIRouter, Query, Request
from security.filter.auth_precheck_filter import require_auth

from mcp.model.mcp_models import (
    CreateMcpServerRequest,
    McpServerEnabledRequest,
    McpServerListResponse,
    McpServerResponse,
    McpServerToolListResponse,
    PatchMcpServerRequest,
    UpdateMcpServerRequest,
)
from mcp.service.mcp_service import McpService


def build_mcp_router(service: McpService) -> APIRouter:
    router = APIRouter(prefix="/api/v1/admin/mcp/servers", tags=["mcp"])

    @router.post("", response_model=McpServerResponse, status_code=201)
    async def register_server(request: Request, body: CreateMcpServerRequest) -> McpServerResponse:
        return await service.create_server(require_auth(request), body)

    @router.get("", response_model=McpServerListResponse)
    async def list_servers(
        request: Request,
        page: int = Query(default=1, ge=1),
        page_size: int = Query(default=20, ge=1, le=100),
    ) -> McpServerListResponse:
        return await service.list_servers(require_auth(request), page=page, page_size=page_size)

    @router.get("/{server_id}", response_model=McpServerResponse)
    async def get_server(request: Request, server_id: str) -> McpServerResponse:
        return await service.get_server(require_auth(request), server_id)

    @router.put("/{server_id}", response_model=McpServerResponse)
    async def update_server(
        request: Request, server_id: str, body: UpdateMcpServerRequest
    ) -> McpServerResponse:
        return await service.update_server(require_auth(request), server_id, body)

    @router.patch("/{server_id}", response_model=McpServerResponse)
    async def patch_server(
        request: Request, server_id: str, body: PatchMcpServerRequest
    ) -> McpServerResponse:
        return await service.patch_server(require_auth(request), server_id, body)

    @router.put("/{server_id}/enabled", response_model=McpServerResponse)
    async def set_server_enabled(
        request: Request, server_id: str, body: McpServerEnabledRequest
    ) -> McpServerResponse:
        return await service.set_server_enabled(
            require_auth(request), server_id, body.enabled, body.expected_config_version
        )

    @router.post("/{server_id}/rediscover", response_model=McpServerResponse)
    async def rediscover_server(request: Request, server_id: str) -> McpServerResponse:
        return await service.rediscover_server(require_auth(request), server_id)

    @router.delete("/{server_id}", status_code=204)
    async def delete_server(request: Request, server_id: str) -> None:
        await service.delete_server(require_auth(request), server_id)

    @router.get("/{server_id}/tools", response_model=McpServerToolListResponse)
    async def list_server_tools(
        request: Request,
        server_id: str,
        page: int = Query(default=1, ge=1),
        page_size: int = Query(default=20, ge=1, le=100),
    ) -> McpServerToolListResponse:
        return await service.list_server_tools(
            require_auth(request), server_id, page=page, page_size=page_size
        )

    return router
