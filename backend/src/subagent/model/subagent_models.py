"""子智能体 DTO 模型（对应 SubagentModels.java 与前端 schema.d.ts）。"""

from __future__ import annotations

from datetime import datetime
from typing import Any

from pydantic import BaseModel, ConfigDict, Field


class CreateSubagentRequest(BaseModel):
    model_config = ConfigDict(extra="forbid")

    slug: str = Field(min_length=1, max_length=64)
    name: str = Field(min_length=1, max_length=120)
    description: str = Field(min_length=1, max_length=2000)
    system_prompt: str = Field(min_length=1, max_length=32000)
    model_profile_id: str | None = None
    allowed_tool_ids: list[str] = Field(default_factory=list)
    allowed_skill_ids: list[str] = Field(default_factory=list)
    max_rounds: int = Field(default=8, ge=1, le=50)
    max_llm_requests: int | None = Field(default=None, ge=1, le=50)
    timeout_seconds: int | None = Field(default=None, ge=10, le=1800)
    enabled: bool = True
    visibility_scope: str = "company"
    owner_department_id: str | None = None
    visibility_grants: list[dict[str, Any]] | None = None


class UpdateSubagentRequest(BaseModel):
    model_config = ConfigDict(extra="forbid")

    version: int | None = Field(default=None, ge=1)
    slug: str | None = Field(default=None, min_length=1, max_length=64)
    name: str | None = Field(default=None, min_length=1, max_length=120)
    description: str | None = Field(default=None, min_length=1, max_length=2000)
    system_prompt: str | None = Field(default=None, min_length=1, max_length=32000)
    model_profile_id: str | None = None
    allowed_tool_ids: list[str] | None = None
    allowed_skill_ids: list[str] | None = None
    max_rounds: int | None = Field(default=None, ge=1, le=50)
    max_llm_requests: int | None = Field(default=None, ge=1, le=50)
    timeout_seconds: int | None = Field(default=None, ge=10, le=1800)
    enabled: bool | None = None
    visibility_scope: str | None = None
    owner_department_id: str | None = None
    visibility_grants: list[dict[str, Any]] | None = None


class SubagentEnabledRequest(BaseModel):
    model_config = ConfigDict(extra="forbid")

    enabled: bool


class SubagentResponse(BaseModel):
    id: str
    slug: str
    name: str
    description: str
    system_prompt: str
    model_profile_id: str | None = None
    allowed_tool_ids: list[str] = Field(default_factory=list)
    allowed_skill_ids: list[str] = Field(default_factory=list)
    max_rounds: int
    max_llm_requests: int | None = None
    timeout_seconds: int | None = None
    enabled: bool
    visibility_scope: str
    owner_department_id: str | None = None
    visibility_grants: list[dict[str, Any]] = Field(default_factory=list)
    version: int = 1
    created_by: str | None = None
    created_at: datetime
    updated_at: datetime


class SubagentListResponse(BaseModel):
    items: list[SubagentResponse]
    total: int = 0
    offset: int = 0
    limit: int = 20


class AvailableToolItemResponse(BaseModel):
    tool_id: str
    name: str
    description: str = ""
    source_type: str
    requires_approval: bool = False


class AvailableToolGroupResponse(BaseModel):
    group_key: str
    label: str
    items: list[AvailableToolItemResponse] = Field(default_factory=list)


class SubagentAvailableToolsResponse(BaseModel):
    groups: list[AvailableToolGroupResponse] = Field(default_factory=list)
