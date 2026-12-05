"""知识切片异步 Repository（对应 KnowledgeChunkRepository.java，含全文与 pgvector 向量检索）。"""

from __future__ import annotations

from collections.abc import Sequence

from sqlalchemy import func, or_, select
from sqlalchemy.ext.asyncio import AsyncSession, async_sessionmaker

from knowledge.entity.knowledge_chunk_entity import KnowledgeChunkEntity
from knowledge.entity.knowledge_document_entity import KnowledgeDocumentEntity


class KnowledgeChunkRepository:
    def __init__(self, sessions: async_sessionmaker[AsyncSession]) -> None:
        self._sessions = sessions

    async def insert_batch(self, chunks: Sequence[KnowledgeChunkEntity]) -> None:
        if not chunks:
            return
        async with self._sessions() as session:
            async with session.begin():
                session.add_all(list(chunks))

    async def search_keyword(
        self, base_ids: Sequence[str], tokens: Sequence[str], limit: int = 40
    ) -> list[tuple[KnowledgeChunkEntity, str]]:
        if not base_ids or not tokens:
            return []
        async with self._sessions() as session:
            query_text = " ".join(tokens[:6])
            like = f"%{'%'.join(tokens[:6])}%"
            stmt = (
                select(KnowledgeChunkEntity, KnowledgeDocumentEntity.title)
                .join(
                    KnowledgeDocumentEntity,
                    KnowledgeDocumentEntity.active_version_id == KnowledgeChunkEntity.version_id,
                )
                .where(
                    KnowledgeDocumentEntity.knowledge_base_id.in_(list(base_ids)),
                    KnowledgeDocumentEntity.deleted_time.is_(None),
                    or_(
                        KnowledgeChunkEntity.search_document.op("@@")(
                            func.plainto_tsquery("simple", query_text)
                        ),
                        KnowledgeChunkEntity.content.ilike(like),
                    ),
                )
                .limit(limit)
            )
            return [(row[0], row[1]) for row in (await session.execute(stmt)).all()]

    async def search_semantic(
        self,
        base_ids: Sequence[str],
        vector: list[float],
        limit: int = 40,
        *,
        min_score: float = 0.35,
    ) -> list[tuple[KnowledgeChunkEntity, str, float]]:
        if not base_ids or not vector:
            return []
        async with self._sessions() as session:
            distance = KnowledgeChunkEntity.embedding.cosine_distance(vector)
            stmt = (
                select(
                    KnowledgeChunkEntity,
                    KnowledgeDocumentEntity.title,
                    (1.0 - distance).label("score"),
                )
                .join(
                    KnowledgeDocumentEntity,
                    KnowledgeDocumentEntity.active_version_id == KnowledgeChunkEntity.version_id,
                )
                .where(
                    KnowledgeDocumentEntity.knowledge_base_id.in_(list(base_ids)),
                    KnowledgeDocumentEntity.deleted_time.is_(None),
                    KnowledgeChunkEntity.embedding.is_not(None),
                )
                .order_by(distance.asc())
                .limit(limit)
            )
            rows = (await session.execute(stmt)).all()
            return [
                (r[0], r[1], float(r[2]))
                for r in rows
                if r[2] is not None and float(r[2]) >= min_score
            ]

    async def filter_active_chunk_ids(self, chunk_ids: Sequence[str]) -> set[str]:
        if not chunk_ids:
            return set()
        async with self._sessions() as session:
            stmt = (
                select(KnowledgeChunkEntity.id)
                .join(
                    KnowledgeDocumentEntity,
                    KnowledgeDocumentEntity.active_version_id == KnowledgeChunkEntity.version_id,
                )
                .where(
                    KnowledgeChunkEntity.id.in_(list(chunk_ids)),
                    KnowledgeDocumentEntity.deleted_time.is_(None),
                )
            )
            return set((await session.execute(stmt)).scalars().all())

    async def select_chunk_detail(
        self, base_id: str, chunk_id: str
    ) -> tuple[KnowledgeChunkEntity, str] | None:
        """按知识库与切片 ID 查询激活版本切片及所属文档标题。"""
        async with self._sessions() as session:
            stmt = (
                select(KnowledgeChunkEntity, KnowledgeDocumentEntity.title)
                .join(
                    KnowledgeDocumentEntity,
                    KnowledgeDocumentEntity.active_version_id == KnowledgeChunkEntity.version_id,
                )
                .where(
                    KnowledgeChunkEntity.id == chunk_id,
                    KnowledgeDocumentEntity.knowledge_base_id == base_id,
                    KnowledgeDocumentEntity.deleted_time.is_(None),
                )
                .limit(1)
            )
            row = (await session.execute(stmt)).first()
            return (row[0], row[1]) if row is not None else None
