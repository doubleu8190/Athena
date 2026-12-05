"""偏好与显式记忆 DTO（对应 PreferenceModels.java）。"""

from __future__ import annotations

from datetime import datetime

from pydantic import BaseModel, Field


class UpdateWorkProfileRequest(BaseModel):
    """更新个人工作偏好与显式记忆开关请求（与前端 schema.d.ts 对齐）。"""

    custom_instructions: str = Field(default="", max_length=4000)
    memory_enabled: bool = True


class UserWorkProfileResponse(BaseModel):
    """个人工作偏好响应；custom_instructions 始终返回非空字符串（无记录时为空串）。"""

    custom_instructions: str = ""
    memory_enabled: bool = True
    updated_at: datetime | None = None


class CreateMemoryRequest(BaseModel):
    content: str = Field(min_length=1, max_length=500)


class UpdateMemoryRequest(BaseModel):
    content: str = Field(min_length=1, max_length=500)


class UserMemoryResponse(BaseModel):
    id: str
    content: str
    source: str
    created_at: datetime
    updated_at: datetime


class UserMemoryListResponse(BaseModel):
    items: list[UserMemoryResponse]
    total: int = 0
    limit: int = 50
