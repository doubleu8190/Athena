"""项目业务服务（对应 ProjectService.java）。"""

from __future__ import annotations

from config.time_config import TimeConfig
from web.domain_exception import DomainException

from common.ids import Ids
from project.entity.project_entity import ProjectEntity
from project.model.project_models import (
    CreateProjectRequest,
    ProjectListResponse,
    ProjectResponse,
    UpdateProjectRequest,
)
from project.repository.project_repository import ProjectRepository


class ProjectService:
    def __init__(self, project_repository: ProjectRepository) -> None:
        self._project_repository = project_repository

    async def create_project(self, owner_id: str, req: CreateProjectRequest) -> ProjectResponse:
        now = TimeConfig.utc_now()
        entity = ProjectEntity(
            id=Ids.new_id("proj"),
            owner_id=owner_id,
            name=req.name.strip(),
            description=req.description.strip() if req.description else None,
            instructions=req.instructions.strip() if req.instructions else None,
            default_skill_ids=list(req.default_skill_ids or []),
            created_at=now,
            updated_at=now,
        )
        await self._project_repository.insert(entity)
        return self._to_response(entity)

    async def list_projects(
        self, owner_id: str, *, page: int = 1, page_size: int = 50
    ) -> ProjectListResponse:
        bounded_size = max(1, min(100, page_size))
        rows = await self._project_repository.list_by_owner(
            owner_id, offset=max(0, (page - 1) * bounded_size), limit=bounded_size
        )
        total = (
            await self._project_repository.count_by_owner(owner_id)
            if hasattr(self._project_repository, "count_by_owner")
            else len(rows)
        )
        return ProjectListResponse(
            items=[self._to_response(r) for r in rows],
            page=page,
            page_size=bounded_size,
            total=total,
        )

    async def get_project(self, owner_id: str, project_id: str) -> ProjectResponse:
        entity = await self._project_repository.select_visible(owner_id, project_id)
        if entity is None:
            raise DomainException(404, "project_not_found")
        return self._to_response(entity)

    async def update_project(
        self, owner_id: str, project_id: str, req: UpdateProjectRequest
    ) -> ProjectResponse:
        entity = await self._project_repository.select_visible(owner_id, project_id)
        if entity is None:
            raise DomainException(404, "project_not_found")
        fields = req.model_fields_set
        if "name" in fields and req.name is not None:
            entity.name = req.name.strip()
        if "description" in fields:
            entity.description = req.description.strip() if req.description else None
        if "instructions" in fields:
            entity.instructions = req.instructions.strip() if req.instructions else None
        if "default_skill_ids" in fields:
            entity.default_skill_ids = list(req.default_skill_ids or [])
        entity.updated_at = TimeConfig.utc_now()
        await self._project_repository.update_entity(entity)
        return self._to_response(entity)

    async def delete_project(self, owner_id: str, project_id: str) -> None:
        deleted = await self._project_repository.soft_delete(owner_id, project_id, TimeConfig.utc_now())
        if not deleted:
            raise DomainException(404, "project_not_found")

    @staticmethod
    def _to_response(entity: ProjectEntity) -> ProjectResponse:
        return ProjectResponse(
            id=entity.id,
            owner_id=entity.owner_id,
            name=entity.name,
            description=entity.description,
            instructions=entity.instructions,
            default_skill_ids=list(entity.default_skill_ids or []),
            created_at=entity.created_at,
            updated_at=entity.updated_at,
        )
