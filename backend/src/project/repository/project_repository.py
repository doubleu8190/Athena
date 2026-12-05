"""项目表异步 Repository（对应 ProjectRepository.java）。"""

from __future__ import annotations

from datetime import datetime

from sqlalchemy import func, select, update
from sqlalchemy.ext.asyncio import AsyncSession, async_sessionmaker

from project.entity.project_entity import ProjectEntity


class ProjectRepository:
    def __init__(self, sessions: async_sessionmaker[AsyncSession]) -> None:
        self._sessions = sessions

    async def insert(self, entity: ProjectEntity) -> None:
        async with self._sessions() as session:
            async with session.begin():
                session.add(entity)

    async def select_by_id(self, project_id: str) -> ProjectEntity | None:
        async with self._sessions() as session:
            return await session.get(ProjectEntity, project_id)

    async def select_visible(self, owner_id: str, project_id: str) -> ProjectEntity | None:
        async with self._sessions() as session:
            stmt = select(ProjectEntity).where(
                ProjectEntity.id == project_id,
                ProjectEntity.owner_id == owner_id,
                ProjectEntity.deleted_time.is_(None),
            )
            return (await session.execute(stmt)).scalar_one_or_none()

    async def list_by_owner(self, owner_id: str, *, offset: int = 0, limit: int = 50) -> list[ProjectEntity]:
        async with self._sessions() as session:
            stmt = (
                select(ProjectEntity)
                .where(
                    ProjectEntity.owner_id == owner_id,
                    ProjectEntity.deleted_time.is_(None),
                )
                .order_by(ProjectEntity.updated_at.desc())
                .offset(offset)
                .limit(limit)
            )
            return list((await session.execute(stmt)).scalars().all())

    async def count_by_owner(self, owner_id: str) -> int:
        async with self._sessions() as session:
            stmt = select(func.count(ProjectEntity.id)).where(
                ProjectEntity.owner_id == owner_id,
                ProjectEntity.deleted_time.is_(None),
            )
            return int((await session.execute(stmt)).scalar_one())

    async def update_entity(self, entity: ProjectEntity) -> None:
        async with self._sessions() as session:
            async with session.begin():
                await session.merge(entity)

    async def soft_delete(self, owner_id: str, project_id: str, deleted_at: datetime) -> bool:
        async with self._sessions() as session:
            async with session.begin():
                res = await session.execute(
                    update(ProjectEntity)
                    .where(
                        ProjectEntity.id == project_id,
                        ProjectEntity.owner_id == owner_id,
                        ProjectEntity.deleted_time.is_(None),
                    )
                    .values(deleted_time=deleted_at, updated_at=deleted_at)
                )
                return (res.rowcount or 0) > 0
