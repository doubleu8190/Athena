"""系统提示词 HTTP 控制器（对应 SystemPromptController.java）。"""

from __future__ import annotations

from fastapi import APIRouter, Query, Request
from security.filter.auth_precheck_filter import require_auth

from systemprompt.model.system_prompt_models import (
    RestoreSystemPromptRequest,
    SaveSystemPromptRequest,
    SystemPromptVersionListResponse,
    SystemPromptVersionResponse,
)
from systemprompt.service.system_prompt_service import SystemPromptService


def build_system_prompt_router(service: SystemPromptService) -> APIRouter:
    router = APIRouter(prefix="/api/v1/admin/system-prompts", tags=["system_prompts"])

    @router.get("/{kind}", response_model=SystemPromptVersionResponse)
    async def get_current(request: Request, kind: str) -> SystemPromptVersionResponse:
        return await service.get_current(require_auth(request), kind)

    @router.get("/{kind}/versions", response_model=SystemPromptVersionListResponse)
    async def list_versions(
        request: Request,
        kind: str,
        page: int = Query(default=1, ge=1),
        page_size: int = Query(default=20, ge=1, le=100),
    ) -> SystemPromptVersionListResponse:
        return await service.list_versions(
            require_auth(request), kind, page=page, page_size=page_size
        )

    @router.get("/{kind}/versions/{version_id}", response_model=SystemPromptVersionResponse)
    async def get_version(
        request: Request, kind: str, version_id: str
    ) -> SystemPromptVersionResponse:
        return await service.get_version(require_auth(request), kind, version_id)

    @router.post("/{kind}/versions", response_model=SystemPromptVersionResponse)
    async def save_version(
        request: Request, kind: str, body: SaveSystemPromptRequest
    ) -> SystemPromptVersionResponse:
        return await service.save_version(require_auth(request), kind, body)

    @router.post("/{kind}/restore", response_model=SystemPromptVersionResponse)
    async def restore_version(
        request: Request, kind: str, body: RestoreSystemPromptRequest
    ) -> SystemPromptVersionResponse:
        return await service.restore_version(require_auth(request), kind, body)

    return router
