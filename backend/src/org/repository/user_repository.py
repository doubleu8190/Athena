"""用户表异步 Repository（对应 UserRepository.java）。"""

from __future__ import annotations

from sqlalchemy import func, select
from sqlalchemy.ext.asyncio import AsyncSession, async_sessionmaker

from org.entity.user_entity import UserEntity


class UserRepository:
    def __init__(self, sessions: async_sessionmaker[AsyncSession]) -> None:
        self._sessions = sessions

    async def select_by_id(self, user_id: str) -> UserEntity | None:
        async with self._sessions() as session:
            return await session.get(UserEntity, user_id)

    async def select_by_email(self, email: str) -> UserEntity | None:
        async with self._sessions() as session:
            stmt = select(UserEntity).where(
                func.lower(UserEntity.email) == email.strip().lower(),
                UserEntity.deleted_time.is_(None),
            )
            return (await session.execute(stmt)).scalar_one_or_none()

    async def select_by_external_id(self, external_id: str) -> UserEntity | None:
        async with self._sessions() as session:
            stmt = select(UserEntity).where(
                UserEntity.external_id == external_id,
                UserEntity.deleted_time.is_(None),
            )
            return (await session.execute(stmt)).scalar_one_or_none()

    async def list_users(
        self,
        *,
        keyword: str | None = None,
        status: str | None = None,
        role: str | None = None,
        offset: int = 0,
        limit: int = 50,
    ) -> list[UserEntity]:
        async with self._sessions() as session:
            stmt = select(UserEntity).where(UserEntity.deleted_time.is_(None))
            if status:
                stmt = stmt.where(UserEntity.status == status)
            if role:
                stmt = stmt.where(UserEntity.role == role)
            if keyword and keyword.strip():
                like = f"%{keyword.strip()}%"
                stmt = stmt.where(
                    UserEntity.display_name.ilike(like) | UserEntity.email.ilike(like)
                )
            stmt = stmt.order_by(UserEntity.created_at.desc()).offset(offset).limit(limit)
            return list((await session.execute(stmt)).scalars().all())

    async def upsert(self, entity: UserEntity) -> None:
        async with self._sessions() as session:
            async with session.begin():
                await session.merge(entity)
