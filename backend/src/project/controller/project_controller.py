"""项目 HTTP 控制器（对应 ProjectController.java）。"""

from __future__ import annotations

from fastapi import APIRouter, Query, Request
from security.filter.auth_precheck_filter import require_auth

from project.model.project_models import (
    CreateProjectRequest,
    ProjectListResponse,
    ProjectResponse,
    UpdateProjectRequest,
)
from project.service.project_service import ProjectService


def build_project_router(project_service: ProjectService) -> APIRouter:
    router = APIRouter(prefix="/api/v1/projects", tags=["projects"])

    @router.post("", response_model=ProjectResponse, status_code=201)
    async def create_project(request: Request, body: CreateProjectRequest) -> ProjectResponse:
        return await project_service.create_project(require_auth(request).user.id, body)

    @router.get("", response_model=ProjectListResponse)
    async def list_projects(
        request: Request,
        page: int = Query(default=1, ge=1),
        page_size: int = Query(default=50, ge=1, le=100),
    ) -> ProjectListResponse:
        return await project_service.list_projects(
            require_auth(request).user.id, page=page, page_size=page_size
        )

    @router.get("/{project_id}", response_model=ProjectResponse)
    async def get_project(request: Request, project_id: str) -> ProjectResponse:
        return await project_service.get_project(require_auth(request).user.id, project_id)

    @router.patch("/{project_id}", response_model=ProjectResponse)
    async def update_project(
        request: Request, project_id: str, body: UpdateProjectRequest
    ) -> ProjectResponse:
        return await project_service.update_project(require_auth(request).user.id, project_id, body)

    @router.delete("/{project_id}", status_code=204)
    async def delete_project(request: Request, project_id: str) -> None:
        await project_service.delete_project(require_auth(request).user.id, project_id)

    return router
