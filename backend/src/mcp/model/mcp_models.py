"""MCP 请求/响应 DTO 模型（对应 McpModels.java）。"""

from __future__ import annotations

from datetime import datetime
from typing import Any

from pydantic import BaseModel, ConfigDict, Field


class CreateMcpServerRequest(BaseModel):
    model_config = ConfigDict(extra="forbid")

    name: str = Field(min_length=1, max_length=120)
    description: str | None = Field(default=None, max_length=500)
    transport: str = Field(pattern="^(http|streamable_http|stdio)$")
    endpoint_url: str | None = None
    url: str | None = None
    command: str | None = None
    args: list[str] = Field(default_factory=list)
    secrets: dict[str, str] = Field(default_factory=dict)
    enabled: bool = True
    visibility_scope: str = "company"
    owner_department_id: str | None = None


class UpdateMcpServerRequest(BaseModel):
    """管理员全量更新 MCP Server 请求（PUT，支持乐观锁）。"""

    model_config = ConfigDict(extra="forbid")

    expected_config_version: int | None = Field(default=None, ge=1)
    name: str = Field(min_length=1, max_length=120)
    description: str | None = Field(default=None, max_length=500)
    transport: str = Field(pattern="^(http|streamable_http|stdio)$")
    endpoint_url: str | None = None
    url: str | None = None
    command: str | None = None
    args: list[str] = Field(default_factory=list)
    secrets: dict[str, str] | None = None
    enabled: bool = True
    visibility_scope: str = "company"
    owner_department_id: str | None = None


class PatchMcpServerRequest(BaseModel):
    """管理员局部更新 MCP Server 请求（PATCH，支持秘密增量合并与重发现）。"""

    model_config = ConfigDict(extra="forbid")

    expected_config_version: int | None = Field(default=None, ge=1)
    name: str | None = Field(default=None, min_length=1, max_length=120)
    description: str | None = Field(default=None, max_length=500)
    transport: str | None = Field(default=None, pattern="^(http|streamable_http|stdio)$")
    endpoint_url: str | None = None
    url: str | None = None
    command: str | None = None
    args: list[str] | None = None
    secrets_upsert: dict[str, str] | None = None
    secrets_remove: list[str] | None = None
    enabled: bool | None = None
    visibility_scope: str | None = None
    owner_department_id: str | None = None
    rediscover: bool = False


class McpServerEnabledRequest(BaseModel):
    model_config = ConfigDict(extra="forbid")

    enabled: bool
    expected_config_version: int | None = Field(default=None, ge=1)


class McpToolResponse(BaseModel):
    id: str
    server_id: str
    remote_name: str
    display_name: str | None = None
    description: str | None = None
    input_schema: dict[str, Any] = Field(default_factory=dict)
    result_labels_json: dict[str, str] = Field(default_factory=dict)
    requires_approval: bool = True
    enabled: bool = True


class McpServerToolItemResponse(BaseModel):
    """MCP Server 下属工具目录条目（与 AdminToolResponse 字段对齐）。"""

    tool_id: str
    model_name: str
    description: str = ""
    input_schema: dict[str, Any] = Field(default_factory=dict)
    server_id: str
    remote_name: str
    requires_approval: bool = True
    display_name: str | None = None
    enabled: bool = True
    result_labels: dict[str, str] = Field(default_factory=dict)


class McpServerToolListResponse(BaseModel):
    items: list[McpServerToolItemResponse]
    total: int
    page: int
    page_size: int


class McpSecretMetadataResponse(BaseModel):
    name: str
    has_value: bool = True


class McpServerResponse(BaseModel):
    id: str
    name: str
    description: str | None = None
    transport: str
    config: dict[str, Any] = Field(default_factory=dict)
    secrets: list[McpSecretMetadataResponse] = Field(default_factory=list)
    endpoint_url: str | None = None
    command: str | None = None
    args: list[str] = Field(default_factory=list)
    config_version: int = 1
    enabled: bool = True
    visibility_scope: str = "company"
    owner_department_id: str | None = None
    visibility_grants: list[dict[str, Any]] = Field(default_factory=list)
    created_by: str | None = None
    tools: list[McpToolResponse] = Field(default_factory=list)
    created_at: datetime
    updated_at: datetime
    tools_discovered_at: datetime | None = None


class McpServerListResponse(BaseModel):
    items: list[McpServerResponse]
    total: int = 0
    page: int = 1
    page_size: int = 20
