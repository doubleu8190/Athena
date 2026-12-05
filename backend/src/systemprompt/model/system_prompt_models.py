"""系统提示词 DTO（对应 SystemPromptModels.java）。"""

from __future__ import annotations

from datetime import datetime

from pydantic import BaseModel, Field


class SaveSystemPromptRequest(BaseModel):
    content: str = Field(min_length=1, max_length=64000)
    expected_current_version_id: str | None = Field(default=None, max_length=64)
    note: str | None = Field(default=None, max_length=500)


class RestoreSystemPromptRequest(BaseModel):
    """兼容前端 source_version_id 与旧版 version_id 字段。"""

    source_version_id: str | None = Field(default=None, min_length=1, max_length=64)
    version_id: str | None = Field(default=None, min_length=1, max_length=64)
    expected_current_version_id: str | None = Field(default=None, max_length=64)

    def resolved_source_version_id(self) -> str:
        return (self.source_version_id or self.version_id or "").strip()


class SystemPromptVersionResponse(BaseModel):
    id: str
    kind: str
    version: int = 1
    content: str
    note: str | None = None
    restored_from_version_id: str | None = None
    created_by: str | None = None
    created_at: datetime


class SystemPromptVersionListResponse(BaseModel):
    items: list[SystemPromptVersionResponse]
    page: int = 1
    page_size: int = 20
    total: int = 0
