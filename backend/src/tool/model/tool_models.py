"""工具治理与调用 DTO 模型（对应 ToolModels.java）。"""

from __future__ import annotations

from typing import Any

from pydantic import BaseModel, ConfigDict, Field


class ToolDescriptorResponse(BaseModel):
    tool_id: str
    model_name: str
    tool_kind: str
    display_name: str | None = None
    description: str = ""
    input_schema: dict[str, Any] = Field(default_factory=dict)
    requires_approval: bool = False


class ToolCatalogResponse(BaseModel):
    items: list[ToolDescriptorResponse] = Field(default_factory=list)
    total: int = 0
    page: int = 1
    page_size: int = 20


class AdminToolResponse(BaseModel):
    tool_id: str
    model_name: str
    tool_kind: str = "mcp"
    description: str = ""
    input_schema: dict[str, Any] = Field(default_factory=dict)
    server_id: str | None = None
    remote_name: str | None = None
    requires_approval: bool = True
    enabled: bool = True
    display_name: str | None = None
    approval_summary_template: str | None = None
    parameter_labels: dict[str, str] = Field(default_factory=dict)
    result_labels: dict[str, str] = Field(default_factory=dict)


class AdminToolListResponse(BaseModel):
    items: list[AdminToolResponse] = Field(default_factory=list)
    total: int = 0
    page: int = 1
    page_size: int = 20


class ToolMetadataPatchRequest(BaseModel):
    """管理员局部更新工具审批与业务展示元信息请求。"""

    model_config = ConfigDict(extra="forbid")

    requires_approval: bool | None = None
    display_name: str | None = Field(default=None, max_length=120)
    description: str | None = Field(default=None, max_length=8192)
    enabled: bool | None = None
    result_labels: dict[str, str] | None = None


class ToolBatchApprovalRequest(BaseModel):
    model_config = ConfigDict(extra="forbid")

    tool_ids: list[str] = Field(min_length=1, max_length=100)
    requires_approval: bool


class AdminToolBatchApprovalResponse(BaseModel):
    updated_count: int
    items: list[AdminToolResponse] = Field(default_factory=list)


class FormattedToolArgument(BaseModel):
    key: str
    label: str
    value: str
