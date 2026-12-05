"""当前压缩策略指针异步 Repository（对应 LlmCurrentCompressionPolicyRepository.java）。"""

from __future__ import annotations

from sqlalchemy.ext.asyncio import AsyncSession, async_sessionmaker

from llm.entity.llm_current_compression_policy_entity import LlmCurrentCompressionPolicyEntity


class LlmCurrentCompressionPolicyRepository:
    def __init__(self, sessions: async_sessionmaker[AsyncSession]) -> None:
        self._sessions = sessions

    async def get_current(self) -> LlmCurrentCompressionPolicyEntity | None:
        async with self._sessions() as session:
            # singleton_id 在数据库中为 INTEGER 且约束恒等于 1
            return await session.get(LlmCurrentCompressionPolicyEntity, 1)

    async def upsert(self, entity: LlmCurrentCompressionPolicyEntity) -> None:
        async with self._sessions() as session:
            async with session.begin():
                await session.merge(entity)
