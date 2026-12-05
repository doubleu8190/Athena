"""知识文档版本、任务、请求、原件与项目关联异步 Repository。"""

from __future__ import annotations

from sqlalchemy import select
from sqlalchemy.ext.asyncio import AsyncSession, async_sessionmaker

from knowledge.entity.knowledge_document_version_entity import KnowledgeDocumentVersionEntity


class KnowledgeDocumentVersionRepository:
    def __init__(self, sessions: async_sessionmaker[AsyncSession]) -> None:
        self._sessions = sessions

    async def insert(self, entity: KnowledgeDocumentVersionEntity) -> None:
        async with self._sessions() as session:
            async with session.begin():
                session.add(entity)

    async def select_by_id(self, version_id: str) -> KnowledgeDocumentVersionEntity | None:
        async with self._sessions() as session:
            return await session.get(KnowledgeDocumentVersionEntity, version_id)

    async def list_by_document(self, doc_id: str) -> list[KnowledgeDocumentVersionEntity]:
        async with self._sessions() as session:
            stmt = (
                select(KnowledgeDocumentVersionEntity)
                .where(KnowledgeDocumentVersionEntity.document_id == doc_id)
                .order_by(KnowledgeDocumentVersionEntity.created_at.desc())
            )
            return list((await session.execute(stmt)).scalars().all())

    async def update_entity(self, entity: KnowledgeDocumentVersionEntity) -> None:
        async with self._sessions() as session:
            async with session.begin():
                await session.merge(entity)
