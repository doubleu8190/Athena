"""用户显式记忆异步 Repository（对应 UserMemoryRepository.java）。"""

from __future__ import annotations

from datetime import datetime

from sqlalchemy import delete, select
from sqlalchemy.ext.asyncio import AsyncSession, async_sessionmaker

from preference.entity.user_memory_entity import UserMemoryEntity


class UserMemoryRepository:
    def __init__(self, sessions: async_sessionmaker[AsyncSession]) -> None:
        self._sessions = sessions

    async def insert(self, entity: UserMemoryEntity) -> None:
        async with self._sessions() as session:
            async with session.begin():
                session.add(entity)

    async def list_by_user_id(self, user_id: str) -> list[UserMemoryEntity]:
        async with self._sessions() as session:
            stmt = (
                select(UserMemoryEntity)
                .where(UserMemoryEntity.user_id == user_id)
                .order_by(UserMemoryEntity.created_at.desc())
            )
            return list((await session.execute(stmt)).scalars().all())

    async def select_visible(self, user_id: str, memory_id: str) -> UserMemoryEntity | None:
        async with self._sessions() as session:
            stmt = select(UserMemoryEntity).where(
                UserMemoryEntity.id == memory_id,
                UserMemoryEntity.user_id == user_id,
            )
            return (await session.execute(stmt)).scalar_one_or_none()

    async def update_entity(self, entity: UserMemoryEntity) -> None:
        async with self._sessions() as session:
            async with session.begin():
                await session.merge(entity)

    async def soft_delete(self, user_id: str, memory_id: str, deleted_at: datetime) -> bool:
        del deleted_at
        async with self._sessions() as session:
            async with session.begin():
                res = await session.execute(
                    delete(UserMemoryEntity).where(
                        UserMemoryEntity.id == memory_id,
                        UserMemoryEntity.user_id == user_id,
                    )
                )
                return (res.rowcount or 0) > 0
