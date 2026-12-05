"""LLM 请求/响应 DTO 模型（对应 LlmModels.java 与前端 schema.d.ts）。"""

from __future__ import annotations

from datetime import datetime

from pydantic import BaseModel, ConfigDict, Field


class CreateModelProfileRequest(BaseModel):
    model_config = ConfigDict(extra="forbid")

    name: str = Field(min_length=1, max_length=120)
    model: str = Field(min_length=1, max_length=200)
    base_url: str = Field(min_length=8, max_length=2048)
    api_key: str = Field(min_length=1, max_length=2048)
    scenario_label: str | None = Field(default=None, max_length=64)
    scenario_description: str | None = Field(default=None, max_length=255)
    tokenizer_encoding: str = Field(default="o200k_base", pattern="^(cl100k_base|o200k_base)$")
    context_window_tokens: int = Field(default=128000, ge=1024, le=1048576)
    max_output_tokens: int = Field(default=8192, ge=1, le=1000000)
    temperature: float | None = Field(default=None, ge=0.0, le=2.0)
    request_timeout_seconds: float = Field(default=120.0, gt=0, le=3600.0)
    execution_timeout_seconds: float = Field(default=300.0, gt=0, le=3600.0)
    max_concurrency: int = Field(default=4, ge=1, le=128)
    supports_stream: bool = True
    supports_tools: bool = True
    supports_parallel_tool_calls: bool = False
    supports_vision: bool = False
    visible_to_users: bool = True
    enabled: bool = True


class UpdateModelProfileRequest(BaseModel):
    """管理员局部更新模型配置请求（支持乐观锁与密钥保留）。"""

    model_config = ConfigDict(extra="forbid")

    expected_version: int | None = Field(default=None, ge=1)
    name: str | None = Field(default=None, min_length=1, max_length=120)
    model: str | None = Field(default=None, min_length=1, max_length=200)
    base_url: str | None = Field(default=None, min_length=8, max_length=2048)
    api_key: str | None = Field(default=None, max_length=2048)
    scenario_label: str | None = Field(default=None, max_length=64)
    scenario_description: str | None = Field(default=None, max_length=255)
    tokenizer_encoding: str | None = Field(default=None, pattern="^(cl100k_base|o200k_base)$")
    context_window_tokens: int | None = Field(default=None, ge=1024, le=1048576)
    max_output_tokens: int | None = Field(default=None, ge=1, le=1000000)
    temperature: float | None = Field(default=None, ge=0.0, le=2.0)
    request_timeout_seconds: float | None = Field(default=None, gt=0, le=3600.0)
    execution_timeout_seconds: float | None = Field(default=None, gt=0, le=3600.0)
    max_concurrency: int | None = Field(default=None, ge=1, le=128)
    supports_stream: bool | None = None
    supports_tools: bool | None = None
    supports_parallel_tool_calls: bool | None = None
    supports_vision: bool | None = None
    visible_to_users: bool | None = None
    enabled: bool | None = None


class ModelProfileEnabledRequest(BaseModel):
    model_config = ConfigDict(extra="forbid")

    enabled: bool


class ModelProfileDefaultRequest(BaseModel):
    model_config = ConfigDict(extra="forbid")

    profile_id: str = Field(min_length=1, max_length=64)


class ModelProfileResponse(BaseModel):
    id: str
    profile_id: str
    version: int
    name: str
    protocol: str = "chat_completions"
    model: str
    base_url: str
    scenario_label: str | None = None
    scenario_description: str | None = None
    tokenizer_encoding: str
    context_window_tokens: int
    max_output_tokens: int
    temperature: float | None = None
    request_timeout_seconds: float
    execution_timeout_seconds: float = 300.0
    max_concurrency: int
    supports_stream: bool
    supports_tools: bool
    supports_parallel_tool_calls: bool
    supports_vision: bool
    visible_to_users: bool = True
    enabled: bool
    is_default: bool = False
    created_at: datetime
    updated_at: datetime


class ModelProfileListResponse(BaseModel):
    items: list[ModelProfileResponse]
    default_profile_id: str | None = None


class UserModelCatalogItemResponse(BaseModel):
    id: str
    name: str
    scenario_label: str | None = None
    scenario_description: str | None = None
    is_default: bool = False
    supports_vision: bool = False


class UserModelCatalogResponse(BaseModel):
    items: list[UserModelCatalogItemResponse]
    default_model_id: str | None = None


class CompressionPolicyRequest(BaseModel):
    model_config = ConfigDict(extra="forbid")

    compression_model_profile_id: str = Field(min_length=1, max_length=64)
    trigger_tokens: int = Field(default=262144, ge=1, le=2_000_000)
    recent_ratio: float = Field(default=0.2, gt=0.0, lt=1.0)
    recent_token_cap: int = Field(default=32768, ge=1, le=2_000_000)
    summary_ratio: float = Field(default=0.1, gt=0.0, lt=1.0)
    summary_token_cap: int = Field(default=8192, ge=1, le=2_000_000)


class CompressionPolicyResponse(BaseModel):
    id: str | None = None
    compression_model_profile_id: str | None = None
    trigger_tokens: int | None = None
    recent_ratio: float | None = None
    recent_token_cap: int | None = None
    summary_ratio: float | None = None
    summary_token_cap: int | None = None
    created_at: datetime | None = None
