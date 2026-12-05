"""子智能体异步 Repository（对应 SubagentRepository.java）。"""

from __future__ import annotations

from datetime import datetime

from sqlalchemy import select, update
from sqlalchemy.ext.asyncio import AsyncSession, async_sessionmaker

from subagent.entity.subagent_entity import SubagentEntity


class SubagentRepository:
    def __init__(self, sessions: async_sessionmaker[AsyncSession]) -> None:
        self._sessions = sessions

    async def insert(self, entity: SubagentEntity) -> None:
        async with self._sessions() as session:
            async with session.begin():
                session.add(entity)

    async def select_by_id(self, subagent_id: str) -> SubagentEntity | None:
        async with self._sessions() as session:
            return await session.get(SubagentEntity, subagent_id)

    async def list_active(self, *, enabled_only: bool = False) -> list[SubagentEntity]:
        async with self._sessions() as session:
            stmt = select(SubagentEntity).where(SubagentEntity.deleted_time.is_(None))
            if enabled_only:
                stmt = stmt.where(SubagentEntity.enabled.is_(True))
            stmt = stmt.order_by(SubagentEntity.updated_at.desc())
            return list((await session.execute(stmt)).scalars().all())

    async def update_entity(self, entity: SubagentEntity) -> None:
        async with self._sessions() as session:
            async with session.begin():
                await session.merge(entity)

    async def soft_delete(self, subagent_id: str, deleted_at: datetime) -> bool:
        async with self._sessions() as session:
            async with session.begin():
                res = await session.execute(
                    update(SubagentEntity)
                    .where(SubagentEntity.id == subagent_id, SubagentEntity.deleted_time.is_(None))
                    .values(deleted_time=deleted_at, updated_at=deleted_at)
                )
                return (res.rowcount or 0) > 0
