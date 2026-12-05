"""知识库异步 Repository（对应 KnowledgeBaseRepository.java）。"""

from __future__ import annotations

from datetime import datetime

from sqlalchemy import select, update
from sqlalchemy.ext.asyncio import AsyncSession, async_sessionmaker

from knowledge.entity.knowledge_base_entity import KnowledgeBaseEntity


class KnowledgeBaseRepository:
    def __init__(self, sessions: async_sessionmaker[AsyncSession]) -> None:
        self._sessions = sessions

    async def insert(self, entity: KnowledgeBaseEntity) -> None:
        async with self._sessions() as session:
            async with session.begin():
                session.add(entity)

    async def select_by_id(self, base_id: str) -> KnowledgeBaseEntity | None:
        async with self._sessions() as session:
            return await session.get(KnowledgeBaseEntity, base_id)

    async def list_active(self) -> list[KnowledgeBaseEntity]:
        async with self._sessions() as session:
            stmt = (
                select(KnowledgeBaseEntity)
                .where(KnowledgeBaseEntity.deleted_time.is_(None))
                .order_by(KnowledgeBaseEntity.updated_at.desc())
            )
            return list((await session.execute(stmt)).scalars().all())

    async def update_entity(self, entity: KnowledgeBaseEntity) -> None:
        async with self._sessions() as session:
            async with session.begin():
                await session.merge(entity)

    async def soft_delete(self, base_id: str, deleted_at: datetime) -> bool:
        async with self._sessions() as session:
            async with session.begin():
                res = await session.execute(
                    update(KnowledgeBaseEntity)
                    .where(
                        KnowledgeBaseEntity.id == base_id,
                        KnowledgeBaseEntity.deleted_time.is_(None),
                    )
                    .values(deleted_time=deleted_at, updated_at=deleted_at)
                )
                return (res.rowcount or 0) > 0
