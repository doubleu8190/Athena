"""会话消息查询服务（对应 MessageService.java）。"""

from __future__ import annotations

from typing import Any

from session.repository.session_repository import SessionRepository
from web.domain_exception import DomainException

from message.model.message_models import (
    ConversationMessageListResponse,
    ConversationMessageResponse,
)
from message.repository.conversation_message_repository import ConversationMessageRepository


class MessageService:
    def __init__(
        self,
        session_repository: SessionRepository,
        conversation_message_repository: ConversationMessageRepository,
        reasoning_repository: Any = None,
    ) -> None:
        self._session_repository = session_repository
        self._conversation_message_repository = conversation_message_repository
        self._reasoning_repository = reasoning_repository

    async def list_messages(
        self,
        owner_id: str,
        session_id: str,
        *,
        after_sequence: int = 0,
        limit: int = 50,
    ) -> ConversationMessageListResponse:
        sess = await self._session_repository.select_visible(owner_id, session_id)
        if sess is None:
            raise DomainException(404, "session_not_found")
        rows = await self._conversation_message_repository.list_by_session(
            session_id, after_sequence=after_sequence, limit=limit + 1
        )
        has_more = len(rows) > limit
        page = rows[:limit]
        run_ids_with_reasoning: set[str] = set()
        if self._reasoning_repository is not None:
            run_ids = [r.run_id for r in page if r.run_id and r.role == "assistant"]
            if run_ids:
                run_ids_with_reasoning = await self._reasoning_repository.find_run_ids_with_reasoning(
                    run_ids
                )
        items = [
            ConversationMessageResponse(
                id=r.id,
                session_id=r.session_id,
                sequence=r.sequence,
                role=r.role,
                parts=r.parts or [],
                run_id=r.run_id,
                has_reasoning=bool(r.run_id and r.run_id in run_ids_with_reasoning),
                created_at=r.created_at,
            )
            for r in page
        ]
        next_seq = page[-1].sequence if has_more and page else None
        return ConversationMessageListResponse(items=items, next_after_sequence=next_seq)
