"""项目请求与响应 DTO（对应 ProjectModels.java）。"""

from __future__ import annotations

from datetime import datetime

from pydantic import BaseModel, Field


class CreateProjectRequest(BaseModel):
    name: str = Field(min_length=1, max_length=120)
    description: str | None = Field(default=None, max_length=500)
    instructions: str | None = Field(default=None, max_length=16000)
    default_skill_ids: list[str] = Field(default_factory=list, max_length=100)


class UpdateProjectRequest(BaseModel):
    name: str | None = Field(default=None, min_length=1, max_length=120)
    description: str | None = Field(default=None, max_length=500)
    instructions: str | None = Field(default=None, max_length=16000)
    default_skill_ids: list[str] | None = Field(default=None, max_length=100)


class ProjectResponse(BaseModel):
    id: str
    owner_id: str
    name: str
    description: str | None = None
    instructions: str | None = None
    default_skill_ids: list[str] = Field(default_factory=list)
    created_at: datetime
    updated_at: datetime


class ProjectListResponse(BaseModel):
    items: list[ProjectResponse]
    page: int = 1
    page_size: int = 50
    total: int = 0
