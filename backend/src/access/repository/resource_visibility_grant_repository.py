"""资源可见性授权异步 Repository（对应 ResourceVisibilityGrantRepository.java）。"""

from __future__ import annotations

from collections.abc import Sequence

from sqlalchemy import delete, select
from sqlalchemy.ext.asyncio import AsyncSession, async_sessionmaker

from access.entity.resource_visibility_grant_entity import ResourceVisibilityGrantEntity


class ResourceVisibilityGrantRepository:
    """封装 resource_visibility_grants 表的异步读写操作。"""

    def __init__(self, sessions: async_sessionmaker[AsyncSession]) -> None:
        self._sessions = sessions

    async def list_by_resource(
        self, resource_type: str, resource_id: str
    ) -> list[ResourceVisibilityGrantEntity]:
        async with self._sessions() as session:
            stmt = select(ResourceVisibilityGrantEntity).where(
                ResourceVisibilityGrantEntity.resource_type == resource_type,
                ResourceVisibilityGrantEntity.resource_id == resource_id,
            )
            return list((await session.execute(stmt)).scalars().all())

    async def list_by_resources(
        self, resource_type: str, resource_ids: Sequence[str]
    ) -> list[ResourceVisibilityGrantEntity]:
        if not resource_ids:
            return []
        async with self._sessions() as session:
            stmt = select(ResourceVisibilityGrantEntity).where(
                ResourceVisibilityGrantEntity.resource_type == resource_type,
                ResourceVisibilityGrantEntity.resource_id.in_(list(resource_ids)),
            )
            return list((await session.execute(stmt)).scalars().all())

    async def replace_grants(
        self,
        resource_type: str,
        resource_id: str,
        grants: Sequence[ResourceVisibilityGrantEntity],
    ) -> None:
        async with self._sessions() as session:
            async with session.begin():
                await session.execute(
                    delete(ResourceVisibilityGrantEntity).where(
                        ResourceVisibilityGrantEntity.resource_type == resource_type,
                        ResourceVisibilityGrantEntity.resource_id == resource_id,
                    )
                )
                for grant in grants:
                    session.add(grant)
