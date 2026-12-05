"""会话请求与响应 DTO（对应 SessionModels.java）。"""

from __future__ import annotations

from datetime import datetime

from pydantic import BaseModel, Field


class CreateSessionRequest(BaseModel):
    title: str | None = Field(default=None, max_length=255)
    project_id: str | None = Field(default=None, max_length=64)


class UpdateSessionRequest(BaseModel):
    title: str | None = Field(default=None, min_length=1, max_length=255)
    project_id: str | None = Field(default=None, max_length=64)


class SessionResponse(BaseModel):
    id: str
    owner_id: str
    project_id: str | None = None
    title: str
    title_source: str = "default"
    created_at: datetime
    updated_at: datetime


class SessionListResponse(BaseModel):
    items: list[SessionResponse]
    page: int = 1
    page_size: int = 50
    total: int = 0
