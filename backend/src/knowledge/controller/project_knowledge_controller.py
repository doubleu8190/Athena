"""项目关联知识库 HTTP 控制器（对应 ProjectKnowledgeController.java）。"""

from __future__ import annotations

from fastapi import APIRouter, Request
from security.filter.auth_precheck_filter import require_auth

from knowledge.model.knowledge_models import KnowledgeBaseResponse
from knowledge.service.knowledge_service import KnowledgeService


def build_project_knowledge_router(knowledge_service: KnowledgeService) -> APIRouter:
    router = APIRouter(
        prefix="/api/v1/projects/{project_id}/knowledge-bases",
        tags=["project_knowledge"],
    )

    @router.get("", response_model=list[KnowledgeBaseResponse])
    async def list_project_knowledge(
        request: Request, project_id: str
    ) -> list[KnowledgeBaseResponse]:
        return await knowledge_service.list_project_bases(
            require_auth(request).user.id, project_id
        )

    @router.put("/{base_id}", status_code=204)
    async def attach_knowledge(request: Request, project_id: str, base_id: str) -> None:
        await knowledge_service.attach_to_project(
            require_auth(request).user.id, project_id, base_id
        )

    @router.delete("/{base_id}", status_code=204)
    async def detach_knowledge(project_id: str, base_id: str) -> None:
        await knowledge_service.detach_from_project(project_id, base_id)

    return router
