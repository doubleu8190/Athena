"""部门表异步 Repository（对应 DepartmentRepository.java）。"""

from __future__ import annotations

from sqlalchemy import select
from sqlalchemy.ext.asyncio import AsyncSession, async_sessionmaker

from org.entity.department_entity import DepartmentEntity


class DepartmentRepository:
    def __init__(self, sessions: async_sessionmaker[AsyncSession]) -> None:
        self._sessions = sessions

    async def select_by_id(self, dept_id: str) -> DepartmentEntity | None:
        async with self._sessions() as session:
            return await session.get(DepartmentEntity, dept_id)

    async def list_active(self) -> list[DepartmentEntity]:
        async with self._sessions() as session:
            stmt = (
                select(DepartmentEntity)
                .where(DepartmentEntity.status == "active")
                .order_by(DepartmentEntity.order_index.asc(), DepartmentEntity.name.asc())
            )
            return list((await session.execute(stmt)).scalars().all())

    async def upsert(self, entity: DepartmentEntity) -> None:
        async with self._sessions() as session:
            async with session.begin():
                await session.merge(entity)
