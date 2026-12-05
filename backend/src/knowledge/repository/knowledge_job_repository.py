"""知识库后台任务异步 Repository（对应 KnowledgeJobRepository.java）。"""

from __future__ import annotations

from sqlalchemy import select
from sqlalchemy.ext.asyncio import AsyncSession, async_sessionmaker

from knowledge.entity.knowledge_job_entity import KnowledgeJobEntity


class KnowledgeJobRepository:
    def __init__(self, sessions: async_sessionmaker[AsyncSession]) -> None:
        self._sessions = sessions

    async def insert(self, entity: KnowledgeJobEntity) -> None:
        async with self._sessions() as session:
            async with session.begin():
                session.add(entity)

    async def claim_next(
        self, *, excluded_owners: set[str] | None = None
    ) -> KnowledgeJobEntity | None:
        async with self._sessions() as session:
            async with session.begin():
                stmt = select(KnowledgeJobEntity).where(KnowledgeJobEntity.status == "queued")
                if excluded_owners:
                    stmt = stmt.where(KnowledgeJobEntity.owner_id.notin_(excluded_owners))
                stmt = (
                    stmt.order_by(KnowledgeJobEntity.created_at.asc())
                    .limit(1)
                    .with_for_update(skip_locked=True)
                )
                row = (await session.execute(stmt)).scalar_one_or_none()
                if row is None:
                    return None
                row.status = "processing"
                row.attempts += 1
                row.fencing_token += 1
                return row

    async def update_entity(self, entity: KnowledgeJobEntity) -> None:
        async with self._sessions() as session:
            async with session.begin():
                await session.merge(entity)
