"""项目关联知识库异步 Repository（对应 ProjectKnowledgeBaseRepository.java）。"""

from __future__ import annotations

from sqlalchemy import delete, select
from sqlalchemy.ext.asyncio import AsyncSession, async_sessionmaker

from knowledge.entity.project_knowledge_base_entity import ProjectKnowledgeBaseEntity


class ProjectKnowledgeBaseRepository:
    def __init__(self, sessions: async_sessionmaker[AsyncSession]) -> None:
        self._sessions = sessions

    async def attach(self, entity: ProjectKnowledgeBaseEntity) -> None:
        async with self._sessions() as session:
            async with session.begin():
                await session.merge(entity)

    async def detach(self, project_id: str, base_id: str) -> None:
        async with self._sessions() as session:
            async with session.begin():
                await session.execute(
                    delete(ProjectKnowledgeBaseEntity).where(
                        ProjectKnowledgeBaseEntity.project_id == project_id,
                        ProjectKnowledgeBaseEntity.knowledge_base_id == base_id,
                    )
                )

    async def list_base_ids(self, project_id: str) -> list[str]:
        async with self._sessions() as session:
            stmt = select(ProjectKnowledgeBaseEntity.knowledge_base_id).where(
                ProjectKnowledgeBaseEntity.project_id == project_id
            )
            return list((await session.execute(stmt)).scalars().all())
