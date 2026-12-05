"""消息 DTO 模型（对应 MessageModels.java）。"""

from __future__ import annotations

from datetime import datetime
from typing import Any

from pydantic import BaseModel, Field


class ConversationMessageResponse(BaseModel):
    id: str
    session_id: str
    sequence: int
    role: str
    parts: list[dict[str, Any]] = Field(default_factory=list)
    run_id: str | None = None
    has_reasoning: bool = False
    created_at: datetime


class ConversationMessageListResponse(BaseModel):
    items: list[ConversationMessageResponse]
    next_after_sequence: int | None = None
