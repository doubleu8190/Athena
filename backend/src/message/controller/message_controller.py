"""消息 HTTP 控制器（对应 MessageController.java）。"""

from __future__ import annotations

from fastapi import APIRouter, Query, Request
from security.filter.auth_precheck_filter import require_auth

from message.model.message_models import ConversationMessageListResponse
from message.service.message_service import MessageService


def build_message_router(message_service: MessageService) -> APIRouter:
    router = APIRouter(prefix="/api/v1/sessions", tags=["messages"])

    @router.get("/{session_id}/messages", response_model=ConversationMessageListResponse)
    async def list_messages(
        request: Request,
        session_id: str,
        after_sequence: int = Query(default=0, ge=0),
        limit: int = Query(default=50, ge=1, le=100),
    ) -> ConversationMessageListResponse:
        return await message_service.list_messages(
            require_auth(request).user.id,
            session_id,
            after_sequence=after_sequence,
            limit=limit,
        )

    return router
