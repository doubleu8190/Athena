"""压缩策略版本异步 Repository（对应 LlmCompressionPolicyVersionRepository.java）。"""

from __future__ import annotations

from sqlalchemy import func, select
from sqlalchemy.ext.asyncio import AsyncSession, async_sessionmaker

from llm.entity.llm_compression_policy_version_entity import LlmCompressionPolicyVersionEntity


class LlmCompressionPolicyVersionRepository:
    def __init__(self, sessions: async_sessionmaker[AsyncSession]) -> None:
        self._sessions = sessions

    async def insert(self, entity: LlmCompressionPolicyVersionEntity) -> None:
        async with self._sessions() as session:
            async with session.begin():
                session.add(entity)

    async def select_by_id(self, version_id: str) -> LlmCompressionPolicyVersionEntity | None:
        async with self._sessions() as session:
            return await session.get(LlmCompressionPolicyVersionEntity, version_id)

    async def next_version(self) -> int:
        async with self._sessions() as session:
            stmt = select(func.count(LlmCompressionPolicyVersionEntity.id))
            return int((await session.execute(stmt)).scalar_one()) + 1
