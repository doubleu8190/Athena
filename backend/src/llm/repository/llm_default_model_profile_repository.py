"""默认模型配置指针异步 Repository（对应 LlmDefaultModelProfileRepository.java）。"""

from __future__ import annotations

from sqlalchemy.ext.asyncio import AsyncSession, async_sessionmaker

from llm.entity.llm_default_model_profile_entity import LlmDefaultModelProfileEntity


class LlmDefaultModelProfileRepository:
    def __init__(self, sessions: async_sessionmaker[AsyncSession]) -> None:
        self._sessions = sessions

    async def get_default(self) -> LlmDefaultModelProfileEntity | None:
        async with self._sessions() as session:
            # singleton_id 在数据库中为 INTEGER 且约束恒等于 1
            return await session.get(LlmDefaultModelProfileEntity, 1)

    async def upsert(self, entity: LlmDefaultModelProfileEntity) -> None:
        async with self._sessions() as session:
            async with session.begin():
                await session.merge(entity)
