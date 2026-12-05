"""系统提示词版本异步 Repository（对应 SystemPromptVersionRepository.java）。"""

from __future__ import annotations

from sqlalchemy import func, select
from sqlalchemy.ext.asyncio import AsyncSession, async_sessionmaker

from systemprompt.entity.system_prompt_version_entity import SystemPromptVersionEntity


class SystemPromptVersionRepository:
    def __init__(self, sessions: async_sessionmaker[AsyncSession]) -> None:
        self._sessions = sessions

    async def insert(self, entity: SystemPromptVersionEntity) -> None:
        async with self._sessions() as session:
            async with session.begin():
                session.add(entity)

    async def select_by_id(self, version_id: str) -> SystemPromptVersionEntity | None:
        async with self._sessions() as session:
            return await session.get(SystemPromptVersionEntity, version_id)

    async def list_by_kind(self, kind: str) -> list[SystemPromptVersionEntity]:
        async with self._sessions() as session:
            stmt = (
                select(SystemPromptVersionEntity)
                .where(SystemPromptVersionEntity.kind == kind)
                .order_by(SystemPromptVersionEntity.created_at.desc())
            )
            return list((await session.execute(stmt)).scalars().all())

    async def next_version(self, kind: str) -> int:
        async with self._sessions() as session:
            stmt = select(func.count(SystemPromptVersionEntity.id)).where(
                SystemPromptVersionEntity.kind == kind
            )
            return int((await session.execute(stmt)).scalar_one()) + 1
