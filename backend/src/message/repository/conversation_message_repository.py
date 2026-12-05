"""正式对话消息异步 Repository（对应 ConversationMessageRepository.java）。"""

from __future__ import annotations

from sqlalchemy import select
from sqlalchemy.ext.asyncio import AsyncSession, async_sessionmaker

from message.entity.conversation_message_entity import ConversationMessageEntity


class ConversationMessageRepository:
    def __init__(self, sessions: async_sessionmaker[AsyncSession]) -> None:
        self._sessions = sessions

    async def insert(self, entity: ConversationMessageEntity) -> None:
        async with self._sessions() as session:
            async with session.begin():
                session.add(entity)

    async def select_by_id(self, message_id: str) -> ConversationMessageEntity | None:
        async with self._sessions() as session:
            return await session.get(ConversationMessageEntity, message_id)

    async def list_by_session(
        self,
        session_id: str,
        *,
        after_sequence: int = 0,
        limit: int = 50,
    ) -> list[ConversationMessageEntity]:
        async with self._sessions() as session:
            stmt = (
                select(ConversationMessageEntity)
                .where(
                    ConversationMessageEntity.session_id == session_id,
                    ConversationMessageEntity.sequence > after_sequence,
                )
                .order_by(ConversationMessageEntity.sequence.asc())
                .limit(limit)
            )
            return list((await session.execute(stmt)).scalars().all())
