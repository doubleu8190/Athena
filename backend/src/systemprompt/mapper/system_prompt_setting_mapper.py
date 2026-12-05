"""系统提示词指针异步 Mapper（对应 SystemPromptSettingMapper.java）。"""

from __future__ import annotations

from sqlalchemy.ext.asyncio import AsyncSession, async_sessionmaker

from systemprompt.entity.system_prompt_setting_entity import SystemPromptSettingEntity


class SystemPromptSettingMapper:
    def __init__(self, sessions: async_sessionmaker[AsyncSession]) -> None:
        self._sessions = sessions

    async def select_by_kind(self, kind: str) -> SystemPromptSettingEntity | None:
        async with self._sessions() as session:
            return await session.get(SystemPromptSettingEntity, kind)

    async def upsert(self, entity: SystemPromptSettingEntity) -> None:
        async with self._sessions() as session:
            async with session.begin():
                await session.merge(entity)
