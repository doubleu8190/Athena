"""知识文档异步 Repository（对应 KnowledgeDocumentRepository.java）。"""

from __future__ import annotations

from datetime import datetime

from sqlalchemy import select, update
from sqlalchemy.ext.asyncio import AsyncSession, async_sessionmaker

from knowledge.entity.knowledge_document_entity import KnowledgeDocumentEntity


class KnowledgeDocumentRepository:
    def __init__(self, sessions: async_sessionmaker[AsyncSession]) -> None:
        self._sessions = sessions

    async def insert(self, entity: KnowledgeDocumentEntity) -> None:
        async with self._sessions() as session:
            async with session.begin():
                session.add(entity)

    async def select_by_id(self, doc_id: str) -> KnowledgeDocumentEntity | None:
        async with self._sessions() as session:
            return await session.get(KnowledgeDocumentEntity, doc_id)

    async def list_by_base(self, base_id: str, *, offset: int = 0, limit: int = 50) -> list[KnowledgeDocumentEntity]:
        async with self._sessions() as session:
            stmt = (
                select(KnowledgeDocumentEntity)
                .where(
                    KnowledgeDocumentEntity.knowledge_base_id == base_id,
                    KnowledgeDocumentEntity.deleted_time.is_(None),
                )
                .order_by(KnowledgeDocumentEntity.updated_at.desc())
                .offset(offset)
                .limit(limit)
            )
            return list((await session.execute(stmt)).scalars().all())

    async def update_entity(self, entity: KnowledgeDocumentEntity) -> None:
        async with self._sessions() as session:
            async with session.begin():
                await session.merge(entity)

    async def soft_delete(self, doc_id: str, deleted_at: datetime) -> bool:
        async with self._sessions() as session:
            async with session.begin():
                res = await session.execute(
                    update(KnowledgeDocumentEntity)
                    .where(
                        KnowledgeDocumentEntity.id == doc_id,
                        KnowledgeDocumentEntity.deleted_time.is_(None),
                    )
                    .values(deleted_time=deleted_at, updated_at=deleted_at)
                )
                return (res.rowcount or 0) > 0
