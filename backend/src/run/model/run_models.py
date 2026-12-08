"""Run 请求、响应与推理轮次 DTO 模型（对应 RunModels.java）。"""

from __future__ import annotations

from datetime import datetime
from typing import Any, Literal

from pydantic import BaseModel, Field


class RunSubmitRequest(BaseModel):
    request_id: str = Field(min_length=1, max_length=128)
    text: str = Field(min_length=1, max_length=32000)
    skill_ids: list[str] = Field(default_factory=list, max_length=100)
    input_file_ids: list[str] = Field(default_factory=list, max_length=100)
    knowledge_base_ids: list[str] | None = Field(default=None, max_length=20)
    model_profile_id: str | None = None


class RunToolApprovalRequest(BaseModel):
    request_id: str = Field(min_length=1, max_length=128)
    decision: Literal["approve", "reject"]
    expected_script_sha256: str | None = None


class RunAnswerRequest(BaseModel):
    request_id: str = Field(min_length=1, max_length=128)
    text: str = Field(min_length=1, max_length=32000)
    input_file_ids: list[str] = Field(default_factory=list, max_length=100)


class RunRetryRequest(BaseModel):
    request_id: str = Field(min_length=1, max_length=128)


class RunModelSnapshotResponse(BaseModel):
    """Run 创建时固化的安全模型元数据只读投影（与前端 schema.d.ts 对齐）。"""

    id: str = ""
    model: str = "unconfigured"
    name: str = "未配置模型"
    scenario_label: str | None = None
    supports_vision: bool = False
    version: int = 1


class RunUsageResponse(BaseModel):
    """Run Token 用量统计投影。"""

    answer_tokens: int | None = None
    attempts: list[dict[str, Any]] = Field(default_factory=list)
    complete: bool = False
    compression_tokens: int | None = None
    input_tokens: int | None = None
    output_tokens: int | None = None
    total_tokens: int | None = None


class RunResponse(BaseModel):
    id: str
    session_id: str
    status: str
    trigger_message_id: str | None = None
    assistant_message_id: str | None = None
    report_message_id: str | None = None
    retry_of_run_id: str | None = None
    retry_warning: str | None = None
    root_run_id: str | None = None
    parent_run_id: str | None = None
    parent_tool_call_id: str | None = None
    model_config_version_id: str = ""
    model_snapshot: RunModelSnapshotResponse = Field(default_factory=RunModelSnapshotResponse)
    context_cutoff_sequence: int = 0
    execution_epoch: int = 1
    event_sequence: int = 0
    depth: int = 0
    replayed: bool = False
    safe_error_code: str | None = None
    has_reasoning: bool = False
    input_file_ids: list[str] = Field(default_factory=list)
    knowledge_base_ids: list[str] | None = None
    skill_snapshot: dict[str, Any] | None = None
    subagent_name: str | None = None
    subagent_profile_id: str | None = None
    subagent_slug: str | None = None
    subagent_tasks: list[dict[str, Any]] = Field(default_factory=list)
    pending_approvals: list[dict[str, Any]] = Field(default_factory=list)
    pending_input: dict[str, Any] | None = None
    pending_subagent_approvals: list[dict[str, Any]] = Field(default_factory=list)
    pending_subagent_inputs: list[dict[str, Any]] = Field(default_factory=list)
    input_interactions: list[dict[str, Any]] = Field(default_factory=list)
    usage: RunUsageResponse = Field(default_factory=RunUsageResponse)
    cancel_requested_at: datetime | None = None
    queued_at: datetime
    first_started_at: datetime | None = None
    finished_at: datetime | None = None
    created_at: datetime
    updated_at: datetime


class RunListResponse(BaseModel):
    items: list[RunResponse] = Field(default_factory=list)
    next_cursor: str | None = None


class RunEventResponse(BaseModel):
    id: str
    run_id: str
    sequence: int
    type: str
    payload: dict[str, Any] = Field(default_factory=dict)
    created_at: datetime


class RunEventListResponse(BaseModel):
    items: list[RunEventResponse] = Field(default_factory=list)
    next_after_sequence: int | None = None


class ReasoningRoundResponse(BaseModel):
    round_no: int
    text: str


class ReasoningPageResponse(BaseModel):
    items: list[ReasoningRoundResponse] = Field(default_factory=list)
    next_after_round: int | None = None


class RunToolCallDetailResponse(BaseModel):
    id: str
    run_id: str
    session_id: str
    tool_call_id: str
    ordinal: int
    round_no: int = 0
    tool_id: str | None = None
    tool_kind: str | None = None
    model_name: str
    display_name: str | None = None
    business_summary: str | None = None
    formatted_arguments: list[dict[str, Any]] = Field(default_factory=list)
    hidden_argument_count: int = 0
    artifacts: list[dict[str, Any]] = Field(default_factory=list)
    execution_epoch: int = 1
    status: str
    requires_approval: bool = False
    approval_decision: str | None = None
    approval_decided_at: datetime | None = None
    outcome: dict[str, Any] | None = None
    safe_sandbox_projection: dict[str, Any] | None = None
    safe_skill_projection: dict[str, Any] | None = None
    safe_error_code: str | None = None
    duration_ms: int | None = None
    truncated: bool = False
    round: int = 0
    started_at: datetime | None = None
    finished_at: datetime | None = None


class RunToolCallListResponse(BaseModel):
    items: list[RunToolCallDetailResponse] = Field(default_factory=list)
    next_after_ordinal: int | None = None
