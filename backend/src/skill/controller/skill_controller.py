"""Skill HTTP 控制器（对应 SkillController.java，共 21 个端点）。"""

from __future__ import annotations

from typing import Annotated

from fastapi import APIRouter, File, Form, Query, Request, Response, UploadFile
from security.filter.auth_precheck_filter import require_auth

from skill.model.skill_models import (
    AdminSkillMarkdownVersionRequest,
    CreateMarkdownSkillRequest,
    SkillAdminDetailsResponse,
    SkillConfigurationRequest,
    SkillExecutionResponse,
    SkillListResponse,
    SkillMarkdownParseResponse,
    SkillParseMarkdownRequest,
    SkillPersonalCreateRequest,
    SkillPersonalToggleRequest,
    SkillPersonalVersionRequest,
    SkillVersionListResponse,
    SkillVersionResponse,
)
from skill.service.personal_skill_service import PersonalSkillService
from skill.service.skill_service import SkillService


def build_skill_router(
    skill_service: SkillService, personal_skill_service: PersonalSkillService
) -> APIRouter:
    router = APIRouter(tags=["skills"])

    # 1. 用户可见技能目录 (/api/v1/skills)
    @router.get("/api/v1/skills", response_model=SkillListResponse)
    async def list_skills(request: Request) -> SkillListResponse:
        return await skill_service.list_readable_skills(require_auth(request).user.id)

    # 2. 个人 Markdown Skills (/api/v1/me/skills)
    @router.get("/api/v1/me/skills", response_model=SkillListResponse)
    async def list_personal_skills(request: Request) -> SkillListResponse:
        return await personal_skill_service.list_personal_skills(require_auth(request))

    # 静态路径 /parse 必须在动态路径 /{skill_id} 之前注册
    @router.post("/api/v1/me/skills/parse", response_model=SkillMarkdownParseResponse)
    async def parse_personal_markdown(
        request: Request, file: Annotated[UploadFile, File()]
    ) -> SkillMarkdownParseResponse:
        require_auth(request)
        raw = await file.read()
        return personal_skill_service.parse_personal_document(file.filename or "SKILL.md", raw)

    @router.post(
        "/api/v1/me/skills",
        response_model=SkillAdminDetailsResponse,
        status_code=201,
    )
    async def create_personal_skill(
        request: Request, body: SkillPersonalCreateRequest
    ) -> SkillAdminDetailsResponse:
        return await personal_skill_service.create_personal_skill(require_auth(request), body)

    @router.get("/api/v1/me/skills/{skill_id}", response_model=SkillAdminDetailsResponse)
    async def get_personal_skill(request: Request, skill_id: str) -> SkillAdminDetailsResponse:
        return await personal_skill_service.get_personal_skill(require_auth(request), skill_id)

    @router.patch("/api/v1/me/skills/{skill_id}", response_model=SkillAdminDetailsResponse)
    async def update_personal_skill(
        request: Request, skill_id: str, body: SkillPersonalToggleRequest
    ) -> SkillAdminDetailsResponse:
        return await personal_skill_service.update_personal_skill(
            require_auth(request), skill_id, body
        )

    @router.delete("/api/v1/me/skills/{skill_id}", status_code=204)
    async def delete_personal_skill(request: Request, skill_id: str) -> None:
        await personal_skill_service.delete_personal_skill(require_auth(request), skill_id)

    @router.post(
        "/api/v1/me/skills/{skill_id}/versions",
        response_model=SkillAdminDetailsResponse,
        status_code=201,
    )
    async def add_personal_version(
        request: Request, skill_id: str, body: SkillPersonalVersionRequest
    ) -> SkillAdminDetailsResponse:
        return await personal_skill_service.add_personal_version(
            require_auth(request), skill_id, body
        )

    # 3. 管理端技能包 (/api/v1/admin/skills)
    @router.get("/api/v1/admin/skills", response_model=SkillListResponse)
    async def list_admin_skills(
        request: Request,
        page: int = Query(default=1, ge=1),
        page_size: int = Query(default=20, ge=1, le=100),
    ) -> SkillListResponse:
        return await skill_service.list_admin_skills(
            require_auth(request), page=page, page_size=page_size
        )

    # 静态路径 /import, /markdown, /parse-markdown 必须在动态路径 /{skill_id} 之前注册
    @router.post(
        "/api/v1/admin/skills/import",
        response_model=SkillAdminDetailsResponse,
        status_code=201,
    )
    async def import_admin_skill(
        request: Request,
        file: Annotated[UploadFile, File()],
        slug: Annotated[str | None, Form()] = None,
        name: Annotated[str | None, Form()] = None,
        description: Annotated[str | None, Form()] = None,
        version_label: Annotated[str, Form()] = "v1",
        visibility_scope: Annotated[str, Form()] = "company",
        owner_department_id: Annotated[str | None, Form()] = None,
        requires_approval: Annotated[bool, Form()] = True,
    ) -> SkillAdminDetailsResponse:
        raw = await file.read()
        return await skill_service.import_admin_zip(
            require_auth(request),
            raw,
            slug=slug,
            name=name,
            description=description,
            version_label=version_label,
            visibility_scope=visibility_scope,
            owner_department_id=owner_department_id,
            requires_approval=requires_approval,
            idempotency_key=request.headers.get("Idempotency-Key"),
        )

    @router.post(
        "/api/v1/admin/skills/markdown",
        response_model=SkillAdminDetailsResponse,
        status_code=201,
    )
    async def create_admin_markdown(
        request: Request, body: CreateMarkdownSkillRequest
    ) -> SkillAdminDetailsResponse:
        return await skill_service.create_admin_markdown_skill(
            require_auth(request),
            body,
            idempotency_key=request.headers.get("Idempotency-Key"),
        )

    @router.post("/api/v1/admin/skills/parse-markdown", response_model=SkillMarkdownParseResponse)
    async def parse_admin_markdown(
        request: Request, body: SkillParseMarkdownRequest
    ) -> SkillMarkdownParseResponse:
        require_auth(request)
        return skill_service.parse_markdown(body.markdown)

    @router.get("/api/v1/admin/skills/{skill_id}", response_model=SkillAdminDetailsResponse)
    async def get_admin_skill(request: Request, skill_id: str) -> SkillAdminDetailsResponse:
        return await skill_service.get_admin_skill(require_auth(request), skill_id)

    @router.patch("/api/v1/admin/skills/{skill_id}", response_model=SkillAdminDetailsResponse)
    async def configure_admin_skill(
        request: Request, skill_id: str, body: SkillConfigurationRequest
    ) -> SkillAdminDetailsResponse:
        return await skill_service.configure_skill(require_auth(request), skill_id, body)

    @router.delete("/api/v1/admin/skills/{skill_id}", status_code=204)
    async def delete_admin_skill(request: Request, skill_id: str) -> None:
        await skill_service.delete_admin_skill(require_auth(request), skill_id)

    @router.get("/api/v1/admin/skills/{skill_id}/versions", response_model=SkillVersionListResponse)
    async def list_admin_versions(
        request: Request,
        skill_id: str,
        page: int = Query(default=1, ge=1),
        page_size: int = Query(default=20, ge=1, le=100),
    ) -> SkillVersionListResponse:
        return await skill_service.list_versions(
            require_auth(request), skill_id, page=page, page_size=page_size
        )

    @router.post(
        "/api/v1/admin/skills/{skill_id}/versions",
        response_model=SkillAdminDetailsResponse,
        status_code=201,
    )
    async def add_admin_version(
        request: Request,
        skill_id: str,
        file: Annotated[UploadFile, File()],
        version_label: Annotated[str, Form()] = "v1",
        activate: Annotated[bool, Form()] = True,
    ) -> SkillAdminDetailsResponse:
        raw = await file.read()
        return await skill_service.add_admin_zip_version(
            require_auth(request),
            skill_id,
            raw,
            version_label=version_label,
            activate=activate,
            idempotency_key=request.headers.get("Idempotency-Key"),
        )

    @router.post(
        "/api/v1/admin/skills/{skill_id}/versions/markdown",
        response_model=SkillAdminDetailsResponse,
        status_code=201,
    )
    async def add_admin_markdown_version(
        request: Request, skill_id: str, body: AdminSkillMarkdownVersionRequest
    ) -> SkillAdminDetailsResponse:
        return await skill_service.add_admin_markdown_version(
            require_auth(request),
            skill_id,
            body,
            idempotency_key=request.headers.get("Idempotency-Key"),
        )

    @router.get(
        "/api/v1/admin/skills/{skill_id}/versions/{version_id}",
        response_model=SkillVersionResponse,
    )
    async def get_admin_version(
        request: Request, skill_id: str, version_id: str
    ) -> SkillVersionResponse:
        return await skill_service.get_version(require_auth(request), skill_id, version_id)

    # 4. 执行排查 (/api/v1/admin/skill-executions)
    @router.get("/api/v1/admin/skill-executions/{call_id}", response_model=SkillExecutionResponse)
    async def get_execution(request: Request, call_id: str) -> SkillExecutionResponse:
        return await skill_service.get_execution(require_auth(request), call_id)

    @router.get("/api/v1/admin/skill-executions/{call_id}/log")
    async def get_execution_log(request: Request, call_id: str) -> Response:
        text = await skill_service.read_execution_log(require_auth(request), call_id)
        return Response(content=text, media_type="text/plain; charset=utf-8")

    return router
