"""用户部门归属异步 Repository（对应 UserDepartmentRepository.java）。"""

from __future__ import annotations

from collections.abc import Sequence

from sqlalchemy import delete, select
from sqlalchemy.ext.asyncio import AsyncSession, async_sessionmaker

from org.entity.user_department_entity import UserDepartmentEntity


class UserDepartmentRepository:
    def __init__(self, sessions: async_sessionmaker[AsyncSession]) -> None:
        self._sessions = sessions

    async def list_by_user_id(self, user_id: str) -> list[UserDepartmentEntity]:
        async with self._sessions() as session:
            stmt = select(UserDepartmentEntity).where(UserDepartmentEntity.user_id == user_id)
            return list((await session.execute(stmt)).scalars().all())

    async def replace_for_user(self, user_id: str, items: Sequence[UserDepartmentEntity]) -> None:
        async with self._sessions() as session:
            async with session.begin():
                await session.execute(
                    delete(UserDepartmentEntity).where(UserDepartmentEntity.user_id == user_id)
                )
                for item in items:
                    session.add(item)
