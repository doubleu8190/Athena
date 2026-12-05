"""偏好与显式记忆 HTTP 控制器（对应 PreferenceController.java）。"""

from __future__ import annotations

from fastapi import APIRouter, Request
from security.filter.auth_precheck_filter import require_auth

from preference.model.preference_models import (
    CreateMemoryRequest,
    UpdateMemoryRequest,
    UpdateWorkProfileRequest,
    UserMemoryListResponse,
    UserMemoryResponse,
    UserWorkProfileResponse,
)
from preference.service.preference_service import PreferenceService


def build_preference_router(preference_service: PreferenceService) -> APIRouter:
    router = APIRouter(prefix="/api/v1/me", tags=["preference"])

    @router.get("/preferences", response_model=UserWorkProfileResponse)
    async def get_preferences(request: Request) -> UserWorkProfileResponse:
        return await preference_service.get_profile(require_auth(request).user.id)

    @router.put("/preferences", response_model=UserWorkProfileResponse)
    async def update_preferences(
        request: Request, body: UpdateWorkProfileRequest
    ) -> UserWorkProfileResponse:
        return await preference_service.update_profile(require_auth(request).user.id, body)

    @router.get("/memories", response_model=UserMemoryListResponse)
    async def list_memories(request: Request) -> UserMemoryListResponse:
        return await preference_service.list_memories(require_auth(request).user.id)

    @router.post("/memories", response_model=UserMemoryResponse, status_code=201)
    async def create_memory(request: Request, body: CreateMemoryRequest) -> UserMemoryResponse:
        return await preference_service.create_memory(require_auth(request).user.id, body)

    @router.patch("/memories/{memory_id}", response_model=UserMemoryResponse)
    async def update_memory(
        request: Request, memory_id: str, body: UpdateMemoryRequest
    ) -> UserMemoryResponse:
        return await preference_service.update_memory(require_auth(request).user.id, memory_id, body)

    @router.delete("/memories/{memory_id}", status_code=204)
    async def delete_memory(request: Request, memory_id: str) -> None:
        await preference_service.delete_memory(require_auth(request).user.id, memory_id)

    return router
