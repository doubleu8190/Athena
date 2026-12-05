"""用户工作偏好异步 Repository（对应 UserWorkProfileRepository.java）。"""

from __future__ import annotations

from sqlalchemy.ext.asyncio import AsyncSession, async_sessionmaker

from preference.entity.user_work_profile_entity import UserWorkProfileEntity


class UserWorkProfileRepository:
    def __init__(self, sessions: async_sessionmaker[AsyncSession]) -> None:
        self._sessions = sessions

    async def select_by_user_id(self, user_id: str) -> UserWorkProfileEntity | None:
        async with self._sessions() as session:
            return await session.get(UserWorkProfileEntity, user_id)

    async def upsert(self, entity: UserWorkProfileEntity) -> None:
        async with self._sessions() as session:
            async with session.begin():
                await session.merge(entity)
