"""子智能体 HTTP 控制器（对应 SubagentController.java，共 7 个端点）。"""

from __future__ import annotations

from fastapi import APIRouter, Query, Request
from security.filter.auth_precheck_filter import require_auth

from subagent.model.subagent_models import (
    CreateSubagentRequest,
    SubagentAvailableToolsResponse,
    SubagentEnabledRequest,
    SubagentListResponse,
    SubagentResponse,
    UpdateSubagentRequest,
)
from subagent.service.subagent_service import SubagentService


def build_subagent_router(service: SubagentService) -> APIRouter:
    router = APIRouter(prefix="/api/v1/admin/subagents", tags=["subagents"])

    @router.get("", response_model=SubagentListResponse)
    async def list_subagents(
        request: Request,
        offset: int = Query(default=0, ge=0),
        limit: int = Query(default=20, ge=1, le=100),
        enabled: bool | None = Query(default=None),
    ) -> SubagentListResponse:
        return await service.list_subagents(
            require_auth(request), offset=offset, limit=limit, enabled=enabled
        )

    # 静态路径 /available-tools 必须在动态路径 /{subagent_id} 之前注册
    @router.get("/available-tools", response_model=SubagentAvailableToolsResponse)
    async def list_available_tools(request: Request) -> SubagentAvailableToolsResponse:
        return await service.list_available_tools(require_auth(request))

    @router.post("", response_model=SubagentResponse, status_code=201)
    async def create_subagent(request: Request, body: CreateSubagentRequest) -> SubagentResponse:
        return await service.create_subagent(require_auth(request), body)

    @router.get("/{subagent_id}", response_model=SubagentResponse)
    async def get_subagent(request: Request, subagent_id: str) -> SubagentResponse:
        return await service.get_subagent(require_auth(request), subagent_id)

    @router.patch("/{subagent_id}", response_model=SubagentResponse)
    async def update_subagent(
        request: Request, subagent_id: str, body: UpdateSubagentRequest
    ) -> SubagentResponse:
        return await service.update_subagent(require_auth(request), subagent_id, body)

    @router.put("/{subagent_id}/enabled", response_model=SubagentResponse)
    async def set_subagent_enabled(
        request: Request, subagent_id: str, body: SubagentEnabledRequest
    ) -> SubagentResponse:
        return await service.set_subagent_enabled(require_auth(request), subagent_id, body.enabled)

    @router.delete("/{subagent_id}", status_code=204)
    async def delete_subagent(request: Request, subagent_id: str) -> None:
        await service.delete_subagent(require_auth(request), subagent_id)

    return router
