"""知识文档原件来源异步 Repository（对应 KnowledgeSourceRepository.java）。"""

from __future__ import annotations

from sqlalchemy.ext.asyncio import AsyncSession, async_sessionmaker

from knowledge.entity.knowledge_source_entity import KnowledgeSourceEntity


class KnowledgeSourceRepository:
    def __init__(self, sessions: async_sessionmaker[AsyncSession]) -> None:
        self._sessions = sessions

    async def insert(self, entity: KnowledgeSourceEntity) -> None:
        async with self._sessions() as session:
            async with session.begin():
                session.add(entity)

    async def select_by_id(self, source_id: str) -> KnowledgeSourceEntity | None:
        async with self._sessions() as session:
            return await session.get(KnowledgeSourceEntity, source_id)
