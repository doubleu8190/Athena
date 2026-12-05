"""部门管理员范围异步 Repository（对应 DeptAdminScopeRepository.java）。"""

from __future__ import annotations

from collections.abc import Sequence

from sqlalchemy import delete, select
from sqlalchemy.ext.asyncio import AsyncSession, async_sessionmaker

from org.entity.dept_admin_scope_entity import DeptAdminScopeEntity


class DeptAdminScopeRepository:
    def __init__(self, sessions: async_sessionmaker[AsyncSession]) -> None:
        self._sessions = sessions

    async def list_by_user_id(self, user_id: str) -> list[DeptAdminScopeEntity]:
        async with self._sessions() as session:
            stmt = select(DeptAdminScopeEntity).where(DeptAdminScopeEntity.user_id == user_id)
            return list((await session.execute(stmt)).scalars().all())

    async def replace_for_user(self, user_id: str, scopes: Sequence[DeptAdminScopeEntity]) -> None:
        async with self._sessions() as session:
            async with session.begin():
                await session.execute(
                    delete(DeptAdminScopeEntity).where(DeptAdminScopeEntity.user_id == user_id)
                )
                for scope in scopes:
                    session.add(scope)
