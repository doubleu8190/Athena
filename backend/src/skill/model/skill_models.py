"""Skill 请求与响应 DTO（对应 SkillModels.java 与前端 schema.d.ts）。"""

from __future__ import annotations

from datetime import datetime
from typing import Any, Literal

from pydantic import BaseModel, ConfigDict, Field


class CreateMarkdownSkillRequest(BaseModel):
    model_config = ConfigDict(extra="forbid")

    slug: str | None = Field(default=None, min_length=1, max_length=128)
    name: str = Field(min_length=1, max_length=120)
    description: str = Field(min_length=1, max_length=2000)
    guide: str | None = Field(default=None, min_length=1, max_length=200_000)
    markdown: str | None = Field(default=None, min_length=1, max_length=200_000)
    label: str | None = Field(default=None, min_length=1, max_length=64)
    version_label: str = Field(default="v1", min_length=1, max_length=64)
    scope: str | None = None
    visibility_scope: str = "company"
    owner_department_id: str | None = None
    enabled: bool = True
    featured: bool = False
    requires_approval: bool = True
    starter_prompt: str | None = None
    visibility_grants: list[dict[str, Any]] | None = None

    def resolved_guide(self) -> str:
        return (self.guide or self.markdown or "").strip()

    def resolved_scope(self) -> str:
        return self.scope or self.visibility_scope

    def resolved_label(self) -> str:
        return (self.label or self.version_label or "v1").strip()


class SkillPersonalCreateRequest(BaseModel):
    model_config = ConfigDict(extra="forbid")

    slug: str | None = Field(default=None, min_length=1, max_length=128)
    name: str = Field(min_length=1, max_length=120)
    description: str = Field(min_length=1, max_length=2000)
    guide: str | None = Field(default=None, min_length=1, max_length=200_000)
    markdown: str | None = Field(default=None, min_length=1, max_length=200_000)
    version_label: str = Field(default="v1", min_length=1, max_length=64)

    def resolved_guide(self) -> str:
        return (self.guide or self.markdown or "").strip()


class SkillPersonalToggleRequest(BaseModel):
    model_config = ConfigDict(extra="forbid")

    enabled: bool | None = None
    expected_revision: int | None = Field(default=None, ge=1)
    name: str | None = Field(default=None, min_length=1, max_length=120)
    description: str | None = Field(default=None, min_length=1, max_length=2000)


class SkillPersonalVersionRequest(BaseModel):
    model_config = ConfigDict(extra="forbid")

    name: str | None = Field(default=None, min_length=1, max_length=120)
    description: str | None = Field(default=None, min_length=1, max_length=2000)
    expected_revision: int | None = Field(default=None, ge=1)
    guide: str | None = Field(default=None, min_length=1, max_length=200_000)
    markdown: str | None = Field(default=None, min_length=1, max_length=200_000)
    version_label: str = Field(default="v1", min_length=1, max_length=64)
    activate: bool = True

    def resolved_guide(self) -> str:
        return (self.guide or self.markdown or "").strip()


class SkillConfigurationRequest(BaseModel):
    model_config = ConfigDict(extra="forbid")

    current_version_id: str | None = None
    active_version_id: str | None = None
    expected_revision: int | None = Field(default=None, ge=1)
    name: str | None = Field(default=None, min_length=1, max_length=120)
    description: str | None = Field(default=None, min_length=1, max_length=2000)
    enabled: bool | None = None
    featured: bool | None = None
    script_requires_approval: bool | None = None
    requires_approval: bool | None = None
    starter_prompt: str | None = None
    visibility_grants: list[dict[str, Any]] | None = None
    visibility_scope: str | None = None
    owner_department_id: str | None = None


class AdminSkillMarkdownVersionRequest(BaseModel):
    model_config = ConfigDict(extra="forbid")

    name: str | None = Field(default=None, min_length=1, max_length=120)
    description: str | None = Field(default=None, min_length=1, max_length=2000)
    expected_revision: int | None = Field(default=None, ge=1)
    guide: str | None = Field(default=None, min_length=1, max_length=200_000)
    markdown: str | None = Field(default=None, min_length=1, max_length=200_000)
    label: str | None = Field(default=None, min_length=1, max_length=64)
    version_label: str = Field(default="v1", min_length=1, max_length=64)
    activate: bool = True

    def resolved_guide(self) -> str:
        return (self.guide or self.markdown or "").strip()

    def resolved_label(self) -> str:
        return (self.label or self.version_label or "v1").strip()


class SkillParseMarkdownRequest(BaseModel):
    model_config = ConfigDict(extra="forbid")

    markdown: str = Field(min_length=1, max_length=200_000)


class SkillMarkdownParseResponse(BaseModel):
    name: str = ""
    description: str = ""
    guide: str = ""


class SkillResponse(BaseModel):
    id: str
    slug: str
    name: str
    description: str
    scope: Literal["company", "department", "personal"] = "company"
    visibility_scope: str
    owner_department_id: str | None = None
    current_version_id: str | None = None
    current_version_label: str | None = None
    format: Literal["markdown", "package"] = "markdown"
    has_scripts: bool = False
    featured: bool = False
    script_requires_approval: bool = True
    requires_approval: bool = True
    enabled: bool = True
    starter_prompt: str | None = None
    revision: int = 1
    dependency_check: dict[str, Any] | None = None
    visibility_grants: list[dict[str, Any]] = Field(default_factory=list)
    created_at: datetime
    updated_at: datetime


class SkillVersionResponse(BaseModel):
    id: str
    skill_id: str
    slug: str = ""
    name: str = ""
    description: str = ""
    label: str
    guide: str
    ordinal: int = 1
    package_sha256: str = ""
    dependencies: list[str] = Field(default_factory=list)
    dependency_check: dict[str, Any] = Field(default_factory=dict)
    files: list[dict[str, Any]] = Field(default_factory=list)
    scripts: list[dict[str, Any]] = Field(default_factory=list)
    created_at: datetime


class SkillVersionListResponse(BaseModel):
    items: list[SkillVersionResponse]
    total: int = 0
    page: int = 1
    page_size: int = 20


class SkillAdminDetailsResponse(BaseModel):
    """管理端与个人 Skill 详情扁平结构（与 schema.d.ts 对齐）。"""

    id: str
    slug: str
    name: str
    description: str
    scope: Literal["company", "department", "personal"] = "company"
    owner_department_id: str | None = None
    current_version_id: str | None = None
    current_version_label: str | None = None
    format: Literal["markdown", "package"] = "markdown"
    has_scripts: bool = False
    enabled: bool = True
    featured: bool = False
    script_requires_approval: bool = True
    starter_prompt: str | None = None
    revision: int = 1
    dependency_check: dict[str, Any] | None = None
    visibility_grants: list[dict[str, Any]] = Field(default_factory=list)
    updated_at: datetime
    versions: list[SkillVersionResponse] = Field(default_factory=list)


class SkillListResponse(BaseModel):
    items: list[SkillResponse]
    total: int = 0
    page: int = 1
    page_size: int = 20


class SkillExecutionResponse(BaseModel):
    id: str
    call_id: str
    run_id: str
    session_id: str = ""
    skill_id: str
    skill_version_id: str
    script_path: str
    status: Literal["running", "succeeded", "failed", "unknown"] = "unknown"
    exit_code: int | None = None
    error_code: str | None = None
    log_available: bool = False
    log_truncated: bool = False
    log_error_code: str | None = None
    cleanup_error_code: str | None = None
    python_version: str = ""
    input_file_ids: list[str] = Field(default_factory=list)
    dependency_check: dict[str, Any] = Field(default_factory=dict)
    created_at: datetime
    finished_at: datetime | None = None
