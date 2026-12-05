"""MCP Server 异步 Repository（对应 McpServerRepository.java）。"""

from __future__ import annotations

from datetime import datetime

from sqlalchemy import select, update
from sqlalchemy.ext.asyncio import AsyncSession, async_sessionmaker

from mcp.entity.mcp_server_entity import McpServerEntity


class McpServerRepository:
    def __init__(self, sessions: async_sessionmaker[AsyncSession]) -> None:
        self._sessions = sessions

    async def insert(self, entity: McpServerEntity) -> None:
        async with self._sessions() as session:
            async with session.begin():
                session.add(entity)

    async def select_by_id(self, server_id: str) -> McpServerEntity | None:
        async with self._sessions() as session:
            return await session.get(McpServerEntity, server_id)

    async def list_active(self, *, enabled_only: bool = False) -> list[McpServerEntity]:
        async with self._sessions() as session:
            stmt = select(McpServerEntity).where(McpServerEntity.deleted_time.is_(None))
            if enabled_only:
                stmt = stmt.where(McpServerEntity.enabled.is_(True))
            stmt = stmt.order_by(McpServerEntity.updated_at.desc())
            return list((await session.execute(stmt)).scalars().all())

    async def update_entity(self, entity: McpServerEntity) -> None:
        async with self._sessions() as session:
            async with session.begin():
                await session.merge(entity)

    async def soft_delete(self, server_id: str, deleted_at: datetime) -> bool:
        async with self._sessions() as session:
            async with session.begin():
                res = await session.execute(
                    update(McpServerEntity)
                    .where(McpServerEntity.id == server_id, McpServerEntity.deleted_time.is_(None))
                    .values(deleted_time=deleted_at, updated_at=deleted_at)
                )
                return (res.rowcount or 0) > 0
