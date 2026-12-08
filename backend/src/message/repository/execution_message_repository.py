"""执行轨消息异步 Repository（对应 ExecutionMessageRepository.java）。"""

from __future__ import annotations

from sqlalchemy import func, select
from sqlalchemy.ext.asyncio import AsyncSession, async_sessionmaker

from message.entity.execution_message_entity import ExecutionMessageEntity


class ExecutionMessageRepository:
    def __init__(self, sessions: async_sessionmaker[AsyncSession]) -> None:
        self._sessions = sessions

    async def insert(self, entity: ExecutionMessageEntity) -> None:
        async with self._sessions() as session:
            async with session.begin():
                session.add(entity)

    async def list_by_run(self, run_id: str) -> list[ExecutionMessageEntity]:
        async with self._sessions() as session:
            stmt = (
                select(ExecutionMessageEntity)
                .where(ExecutionMessageEntity.run_id == run_id)
                .order_by(ExecutionMessageEntity.sequence.asc())
            )
            return list((await session.execute(stmt)).scalars().all())

    async def next_sequence(self, session_id: str) -> int:
        """按 session_id 查询最大序号，与唯一约束 uq_execution_messages_session_sequence 对齐。"""
        async with self._sessions() as session:
            stmt = select(func.coalesce(func.max(ExecutionMessageEntity.sequence), 0)).where(
                ExecutionMessageEntity.session_id == session_id
            )
            val = (await session.execute(stmt)).scalar_one()
            return int(val) + 1
