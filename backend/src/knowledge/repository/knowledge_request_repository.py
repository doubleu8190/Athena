"""知识库导入幂等请求异步 Repository（对应 KnowledgeRequestRepository.java）。"""

from __future__ import annotations

from sqlalchemy import select
from sqlalchemy.ext.asyncio import AsyncSession, async_sessionmaker

from knowledge.entity.knowledge_request_entity import KnowledgeRequestEntity


class KnowledgeRequestRepository:
    def __init__(self, sessions: async_sessionmaker[AsyncSession]) -> None:
        self._sessions = sessions

    async def insert(self, entity: KnowledgeRequestEntity) -> None:
        async with self._sessions() as session:
            async with session.begin():
                session.add(entity)

    async def select_by_owner_key(
        self, owner_id: str, request_key: str
    ) -> KnowledgeRequestEntity | None:
        async with self._sessions() as session:
            stmt = select(KnowledgeRequestEntity).where(
                KnowledgeRequestEntity.owner_id == owner_id,
                KnowledgeRequestEntity.request_key == request_key,
            )
            return (await session.execute(stmt)).scalar_one_or_none()
