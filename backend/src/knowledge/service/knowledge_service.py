"""知识库目录与权限管理服务（对应 KnowledgeService.java）。"""

from __future__ import annotations

from access.model.access_models import ResourceAccessTarget
from access.model.resource_type import ResourceType
from access.model.visibility_scope import VisibilityScope
from access.service.access_policy_service import AccessPolicyService
from config.time_config import TimeConfig
from web.domain_exception import DomainException

from common.ids import Ids
from knowledge.entity.knowledge_base_entity import KnowledgeBaseEntity
from knowledge.entity.project_knowledge_base_entity import ProjectKnowledgeBaseEntity
from knowledge.model.knowledge_models import (
    CreateKnowledgeBaseRequest,
    KnowledgeBaseListResponse,
    KnowledgeBaseResponse,
    UpdateKnowledgeBaseRequest,
)
from knowledge.repository.knowledge_base_repository import KnowledgeBaseRepository
from knowledge.repository.project_knowledge_base_repository import ProjectKnowledgeBaseRepository


class KnowledgeService:
    def __init__(
        self,
        base_repository: KnowledgeBaseRepository,
        project_kb_repository: ProjectKnowledgeBaseRepository,
        access_policy: AccessPolicyService,
    ) -> None:
        self._base_repository = base_repository
        self._project_kb_repository = project_kb_repository
        self._access_policy = access_policy

    async def create_base(
        self, owner_id: str, req: CreateKnowledgeBaseRequest
    ) -> KnowledgeBaseResponse:
        scope = VisibilityScope(req.visibility_scope)
        await self._access_policy.require_manage_scope(owner_id, scope, req.owner_department_id)
        now = TimeConfig.utc_now()
        entity = KnowledgeBaseEntity(
            id=Ids.new_id("kb"),
            owner_id=owner_id,
            name=req.name.strip(),
            description=req.description.strip() if req.description else None,
            visibility_scope=scope.value,
            owner_department_id=req.owner_department_id,
            created_at=now,
            updated_at=now,
        )
        await self._base_repository.insert(entity)
        return self._to_response(entity)

    async def list_bases(
        self,
        owner_id: str,
        *,
        page: int = 1,
        page_size: int = 20,
        visibility_scope: str | None = None,
        owner_department_id: str | None = None,
    ) -> KnowledgeBaseListResponse:
        rows = await self._base_repository.list_active()
        visible: list[KnowledgeBaseEntity] = []
        for r in rows:
            if visibility_scope is not None and r.visibility_scope != visibility_scope:
                continue
            if owner_department_id is not None and r.owner_department_id != owner_department_id:
                continue
            if await self._access_policy.can_read(owner_id, self._target(r)):
                visible.append(r)
        total = len(visible)
        start = max(page - 1, 0) * page_size
        paged = visible[start : start + page_size]
        return KnowledgeBaseListResponse(
            items=[self._to_response(r) for r in paged],
            total=total,
            page=page,
            page_size=page_size,
        )

    async def get_base(self, owner_id: str, base_id: str) -> KnowledgeBaseResponse:
        """读取单个可读知识库详情。"""
        entity = await self.require_readable_base(owner_id, base_id)
        return self._to_response(entity)

    async def require_readable_base(self, owner_id: str, base_id: str) -> KnowledgeBaseEntity:
        entity = await self._base_repository.select_by_id(base_id)
        if entity is None or entity.deleted_time is not None:
            raise DomainException(404, "knowledge_base_not_found")
        if not await self._access_policy.can_read(owner_id, self._target(entity)):
            raise DomainException(404, "knowledge_base_not_found")
        return entity

    async def require_manageable_base(self, owner_id: str, base_id: str) -> KnowledgeBaseEntity:
        entity = await self.require_readable_base(owner_id, base_id)
        if not await self._access_policy.can_manage(owner_id, self._target(entity)):
            raise DomainException(403, "knowledge_permission_denied")
        return entity

    async def update_base(
        self, owner_id: str, base_id: str, req: UpdateKnowledgeBaseRequest
    ) -> KnowledgeBaseResponse:
        entity = await self.require_manageable_base(owner_id, base_id)
        fields = req.model_fields_set
        if "name" in fields and req.name is not None:
            entity.name = req.name.strip()
        if "description" in fields:
            entity.description = req.description.strip() if req.description else None
        entity.updated_at = TimeConfig.utc_now()
        await self._base_repository.update_entity(entity)
        return self._to_response(entity)

    async def delete_base(self, owner_id: str, base_id: str) -> None:
        await self.require_manageable_base(owner_id, base_id)
        await self._base_repository.soft_delete(base_id, TimeConfig.utc_now())

    async def attach_to_project(self, owner_id: str, project_id: str, base_id: str) -> None:
        await self.require_readable_base(owner_id, base_id)
        await self._project_kb_repository.attach(
            ProjectKnowledgeBaseEntity(
                project_id=project_id,
                knowledge_base_id=base_id,
                owner_id=owner_id,
                created_at=TimeConfig.utc_now(),
            )
        )

    async def detach_from_project(self, project_id: str, base_id: str) -> None:
        await self._project_kb_repository.detach(project_id, base_id)

    async def list_project_base_ids(self, project_id: str) -> list[str]:
        return await self._project_kb_repository.list_base_ids(project_id)

    async def list_project_bases(
        self, owner_id: str, project_id: str
    ) -> list[KnowledgeBaseResponse]:
        """返回项目关联且当前用户可读的未删除知识库对象列表。"""
        base_ids = await self._project_kb_repository.list_base_ids(project_id)
        items: list[KnowledgeBaseResponse] = []
        for base_id in base_ids:
            entity = await self._base_repository.select_by_id(base_id)
            if entity is None or entity.deleted_time is not None:
                continue
            if await self._access_policy.can_read(owner_id, self._target(entity)):
                items.append(self._to_response(entity))
        return items

    @staticmethod
    def _target(entity: KnowledgeBaseEntity) -> ResourceAccessTarget:
        return ResourceAccessTarget(
            resource_type=ResourceType.KNOWLEDGE_BASE,
            resource_id=entity.id,
            visibility_scope=VisibilityScope(entity.visibility_scope),
            owner_id=entity.owner_id,
            owner_department_id=entity.owner_department_id,
        )

    @staticmethod
    def _to_response(entity: KnowledgeBaseEntity) -> KnowledgeBaseResponse:
        return KnowledgeBaseResponse(
            id=entity.id,
            owner_id=entity.owner_id,
            name=entity.name,
            description=entity.description,
            visibility_scope=entity.visibility_scope,
            owner_department_id=entity.owner_department_id,
            created_at=entity.created_at,
            updated_at=entity.updated_at,
        )
