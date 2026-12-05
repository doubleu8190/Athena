"""MCP Tool 异步 Repository（对应 McpToolRepository.java）。"""

from __future__ import annotations

from collections.abc import Sequence
from datetime import datetime

from sqlalchemy import delete, select
from sqlalchemy.ext.asyncio import AsyncSession, async_sessionmaker

from mcp.entity.mcp_server_entity import McpServerEntity
from mcp.entity.mcp_tool_entity import McpToolEntity


class McpToolRepository:
    def __init__(self, sessions: async_sessionmaker[AsyncSession]) -> None:
        self._sessions = sessions

    async def list_by_server(self, server_id: str) -> list[McpToolEntity]:
        async with self._sessions() as session:
            stmt = (
                select(McpToolEntity)
                .where(McpToolEntity.server_id == server_id)
                .order_by(McpToolEntity.remote_name.asc())
            )
            return list((await session.execute(stmt)).scalars().all())

    async def list_enabled_by_servers(self, server_ids: Sequence[str]) -> list[McpToolEntity]:
        if not server_ids:
            return []
        async with self._sessions() as session:
            stmt = (
                select(McpToolEntity)
                .join(McpServerEntity, McpServerEntity.id == McpToolEntity.server_id)
                .where(
                    McpToolEntity.server_id.in_(list(server_ids)),
                    McpServerEntity.enabled.is_(True),
                    McpServerEntity.deleted_at.is_(None),
                )
            )
            return list((await session.execute(stmt)).scalars().all())

    async def select_by_id(self, tool_id: str) -> McpToolEntity | None:
        async with self._sessions() as session:
            return await session.get(McpToolEntity, tool_id)

    async def list_all(self) -> list[McpToolEntity]:
        async with self._sessions() as session:
            stmt = select(McpToolEntity).order_by(
                McpToolEntity.server_id.asc(), McpToolEntity.remote_name.asc()
            )
            return list((await session.execute(stmt)).scalars().all())

    async def update_entity(self, tool: McpToolEntity) -> None:
        async with self._sessions() as session:
            async with session.begin():
                await session.merge(tool)

    async def batch_update_approval(
        self, tool_ids: Sequence[str], requires_approval: bool, updated_at: datetime
    ) -> list[McpToolEntity]:
        """单事务原子批量更新工具审批开关，任一工具缺失则在修改前中止并返回空列表。"""
        del updated_at
        unique_ids = list(dict.fromkeys(tool_ids))
        if not unique_ids:
            return []
        async with self._sessions() as session:
            async with session.begin():
                stmt = select(McpToolEntity).where(McpToolEntity.id.in_(unique_ids))
                rows = list((await session.execute(stmt)).scalars().all())
                by_id = {row.id: row for row in rows}
                if len(by_id) != len(unique_ids):
                    return []
                ordered: list[McpToolEntity] = []
                for tid in unique_ids:
                    entity = by_id[tid]
                    entity.requires_approval = requires_approval
                    ordered.append(entity)
                return ordered

    async def replace_server_tools(self, server_id: str, tools: Sequence[McpToolEntity]) -> None:
        async with self._sessions() as session:
            async with session.begin():
                await session.execute(
                    delete(McpToolEntity).where(McpToolEntity.server_id == server_id)
                )
                for tool in tools:
                    session.add(tool)
