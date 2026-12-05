"""LLM 模型目录、管理员模型配置与压缩策略 HTTP 控制器（对应 LlmController.java，共 9 个端点）。"""

from __future__ import annotations

from fastapi import APIRouter, Request
from security.filter.auth_precheck_filter import require_auth

from llm.model.llm_models import (
    CompressionPolicyRequest,
    CompressionPolicyResponse,
    CreateModelProfileRequest,
    ModelProfileDefaultRequest,
    ModelProfileEnabledRequest,
    ModelProfileListResponse,
    ModelProfileResponse,
    UpdateModelProfileRequest,
    UserModelCatalogResponse,
)
from llm.service.model_profile_service import ModelProfileService


def build_llm_router(service: ModelProfileService) -> APIRouter:
    router = APIRouter(tags=["llm"])

    @router.get("/api/v1/models", response_model=UserModelCatalogResponse)
    async def list_user_models(request: Request) -> UserModelCatalogResponse:
        require_auth(request)
        return await service.list_user_catalog()

    @router.get("/api/v1/admin/llm/model-profiles", response_model=ModelProfileListResponse)
    async def list_profiles(request: Request) -> ModelProfileListResponse:
        return await service.list_profiles(require_auth(request))

    @router.post(
        "/api/v1/admin/llm/model-profiles",
        response_model=ModelProfileResponse,
        status_code=201,
    )
    async def create_profile(
        request: Request, body: CreateModelProfileRequest
    ) -> ModelProfileResponse:
        return await service.create_profile(require_auth(request), body)

    # 静态路径 /default 必须在动态路径 /{profile_id} 之前注册
    @router.put("/api/v1/admin/llm/model-profiles/default", response_model=ModelProfileResponse)
    async def set_default(
        request: Request, body: ModelProfileDefaultRequest
    ) -> ModelProfileResponse:
        return await service.set_default_profile(require_auth(request), body.profile_id)

    @router.put(
        "/api/v1/admin/llm/model-profiles/{profile_id}/enabled",
        response_model=ModelProfileResponse,
    )
    async def set_enabled(
        request: Request, profile_id: str, body: ModelProfileEnabledRequest
    ) -> ModelProfileResponse:
        return await service.set_enabled(require_auth(request), profile_id, body.enabled)

    @router.patch(
        "/api/v1/admin/llm/model-profiles/{profile_id}",
        response_model=ModelProfileResponse,
    )
    async def update_profile(
        request: Request, profile_id: str, body: UpdateModelProfileRequest
    ) -> ModelProfileResponse:
        return await service.update_profile(require_auth(request), profile_id, body)

    @router.delete("/api/v1/admin/llm/model-profiles/{profile_id}", status_code=204)
    async def delete_profile(request: Request, profile_id: str) -> None:
        await service.delete_profile(require_auth(request), profile_id)

    @router.get("/api/v1/admin/llm/compression-policy", response_model=CompressionPolicyResponse)
    async def get_compression_policy(request: Request) -> CompressionPolicyResponse:
        return await service.get_compression_policy(require_auth(request))

    @router.put("/api/v1/admin/llm/compression-policy", response_model=CompressionPolicyResponse)
    async def set_compression_policy(
        request: Request, body: CompressionPolicyRequest
    ) -> CompressionPolicyResponse:
        return await service.save_compression_policy(require_auth(request), body)

    return router
